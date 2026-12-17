package org.mage.test.LLM;

import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Confirmed: the format-correction prompt must be
 * SELF-CONTAINED.
 *
 * <p>Live defect: {@code formatCorrectionPrompt} sent only
 * {@code Your previous answer was: … / The expected format is: a single number
 * between 0 and N (… 1-N = the listed actions …)} as the WHOLE current prompt,
 * and the prompt that printed the list was never stored in conversation history
 * ({@code LLMClient.chatConversation} stores the compact summary; an empty
 * exchange stores nothing). The model therefore answered blind — verbatim:
 * "I don't have the actual available actions list shown" — which is the upstream
 * cause of the guessed numbers and the v1 concede/forfeit family.
 *
 * <p>Pinned here:
 * <ol>
 *   <li>a priority correction carries the numbered {@code === AVAILABLE ACTIONS ===}
 *       list of the decision it is correcting;</li>
 *   <li>the original decision prompt is re-attached VERBATIM under
 *       {@code === ORIGINAL DECISION PROMPT ===}, ahead of the correction
 *       instruction and never truncated;</li>
 *   <li>a yes/no correction carries the question/source/rules (the nudge
 *       half, same mechanism);</li>
 *   <li>the format hint itself is still present (the fix adds context, it does
 *       not replace the old contract).</li>
 * </ol>
 */
public class LLMCorrectionPromptContextTest {

    /** The exact priority prompt the seat receives (numbered list included). */
    private static final String PRIORITY_PROMPT =
            "=== NEW GAME EVENTS ===\n"
            + "(No new events since your last action)\n"
            + "(Total game events: 57)\n"
            + "\n=== CURRENT BOARD STATE ===\n"
            + "Turn: 5 | Phase: Precombat Main\n"
            + "Active player: LadderProbeBot\n"
            + "\n--- Players ---\n"
            + "  LadderProbeBot (YOU) | Life: 20 | Hand: 3 | Library: 50\n"
            + "\n--- Your Hand ---\n"
            + "  Silvercoat Lion | {1}{W} | Creature — Cat | 2/2\n"
            + "\n--- Your Battlefield ---\n"
            + "  2x Plains\n"
            + "\n=== AVAILABLE ACTIONS ===\n"
            + "0. Pass priority (skip this priority window only)\n"
            + "1. Play land: Plains\n"
            + "2. Cast: Silvercoat Lion ({1}{W})\n"
            + "3. SKIP TO YOUR NEXT TURN\n"
            + "4. SKIP TO END STEP BEFORE YOUR TURN\n"
            + "5. SKIP UNTIL STACK RESOLVES\n"
            + "6. CANCEL ALL SKIPS\n"
            + "7. CONCEDE\n";

    private static final String YES_NO_PROMPT =
            "=== YES/NO DECISION ===\n"
            + "Question: Discard your hand and draw five?\n"
            + "Source: Will of the Jeskai\n"
            + "Rules: Discard your hand, then draw five cards.\n"
            + "Turn: 6 | Phase: Precombat Main\n"
            + "\nReply YES to accept, or NO to decline.\n"
            + "\nReply with ONLY the word 'yes' or the word 'no' — nothing else.";

    // ── Priority correction: the list rides with it ────────────────────────

    @Test
    public void priorityCorrectionCarriesTheNumberedActionList() {
        List<String> prompts = new ArrayList<>();
        TestLLMPlayer player = stubPlayer(prompts, call -> call == 1
                ? new LLMResponse("stub thinking", "I would rather hold up mana and pass this window.")
                : new LLMResponse("stub thinking", "0"));

        Predicate<String> menu = LLMPlayer.actionMenuForTest(
                Arrays.asList("Play land: Plains", "Cast: Silvercoat Lion"), true);
        LLMResponse resp = player.chatAndRecordForTest(newGame(), PRIORITY_PROMPT, "priority summary",
                "priority", menu);

        Assert.assertEquals("the clean correction answer is accepted", "0", resp.answer);
        Assert.assertEquals("one failed answer + one correction call", 2, prompts.size());

        String correction = prompts.get(1);
        Assert.assertTrue("the correction must carry the original decision prompt, got:\n" + correction,
                correction.contains("=== ORIGINAL DECISION PROMPT ==="));
        Assert.assertTrue("the original prompt rides VERBATIM (no truncation), got:\n" + correction,
                correction.contains(PRIORITY_PROMPT));
        Assert.assertTrue("a priority correction must contain the numbered action list",
                correction.contains("=== AVAILABLE ACTIONS ==="));
        Assert.assertTrue("…including the cast entry it is asking about",
                correction.contains("2. Cast: Silvercoat Lion ({1}{W})"));
        Assert.assertTrue("the previous answer is still quoted",
                correction.contains("Your previous answer was: \"I would rather hold up mana and pass this window.\""));
        Assert.assertTrue("context comes BEFORE the correction instruction",
                correction.indexOf("=== ORIGINAL DECISION PROMPT ===")
                        < correction.indexOf("Your previous answer was:"));
    }

    /** No truncation: a large decision prompt is re-attached in full. */
    @Test
    public void correctionCarriesTheWholeOriginalPromptWithoutTruncation() {
        StringBuilder big = new StringBuilder("=== CURRENT BOARD STATE ===\n=== AVAILABLE ACTIONS ===\n");
        for (int i = 1; i <= 400; i++) {
            big.append(i).append(". Cast: Filler Spell Number ").append(i)
                    .append(" ({1}{W}) — a long list entry used only to grow the prompt\n");
        }
        big.append("401. CONCEDE\n");
        String originalPrompt = big.toString();
        Assert.assertTrue("fixture must be large enough to expose truncation", originalPrompt.length() > 20_000);

        String correction = LLMPlayer.correctionPromptForTest(
                LLMPlayer.numberInRange(0, 401), "I pass", 1, 1, originalPrompt);
        Assert.assertTrue("the entire original prompt must be present",
                correction.contains(originalPrompt));
        Assert.assertTrue("including its last line", correction.contains("401. CONCEDE\n"));
    }

    // ── Yes/no correction: the question rides with it ──────────────────────

    @Test
    public void yesNoCorrectionCarriesTheQuestionSourceAndRules() {
        String correction = LLMPlayer.correctionPromptForTest(
                LLMPlayer.validatorByName("yes-no"), "Probably not, no.", 1, 2, YES_NO_PROMPT);

        Assert.assertTrue("the original decision prompt header", correction.contains("=== ORIGINAL DECISION PROMPT ==="));
        Assert.assertTrue("the QUESTION the model must answer with one word",
                correction.contains("Question: Discard your hand and draw five?"));
        Assert.assertTrue("the source card", correction.contains("Source: Will of the Jeskai"));
        Assert.assertTrue("the rules text", correction.contains("Rules: Discard your hand, then draw five cards."));
        Assert.assertTrue("and the strict one-word contract is still stated",
                correction.contains("reply with exactly the single word \"yes\""));
        Assert.assertTrue("the correction round counter survives",
                correction.contains("This is correction 1 of 2."));
    }

    // ── The old contract is preserved ──────────────────────────────────────

    @Test
    public void correctionStillNamesTheExpectedRange() {
        String correction = LLMPlayer.correctionPromptForTest(
                LLMPlayer.numberInRange(1, 3), "17", 1, 1, "=== AVAILABLE ACTIONS ===\n0. Pass\n1. A\n2. B\n3. C\n");
        Assert.assertTrue("range hint must still be there, got:\n" + correction,
                correction.contains("The expected format is: a single number between 1 and 3"));
        Assert.assertTrue("and the reply contract", correction.contains("Reply with ONLY the answer in that format"));
    }

    /** A null/blank original prompt must not print an empty context block. */
    @Test
    public void missingOriginalPromptDoesNotPrintAnEmptyHeader() {
        String correction = LLMPlayer.correctionPromptForTest(
                LLMPlayer.numberInRange(0, 2), "pass", 1, 1, null);
        Assert.assertFalse(correction.contains("=== ORIGINAL DECISION PROMPT ==="));
        Assert.assertTrue(correction.startsWith("Your previous answer was: \"pass\""));
    }

    // ── Harness ──────────────────────────────────────────────────────────

    private static Game newGame() {
        return new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
    }

    private static TestLLMPlayer stubPlayer(List<String> promptsSeen,
                                            Function<Integer, LLMResponse> behaviour) {
        TestLLMPlayer player = new TestLLMPlayer("LadderProbeBot", RangeOfInfluence.ONE, 0);
        player.getLLMConfig()
                .model("stub-model")
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .timeoutSeconds(5);
        player.reconnect();
        player.injectTestClient(new StubClient(player.getLLMConfig(), promptsSeen, behaviour));
        return player;
    }

    private static final class StubClient extends LLMClient {
        private final List<String> promptsSeen;
        private final Function<Integer, LLMResponse> behaviour;

        StubClient(LLMConfig config, List<String> promptsSeen, Function<Integer, LLMResponse> behaviour) {
            super(config);
            this.promptsSeen = promptsSeen;
            this.behaviour = behaviour;
        }

        private LLMResponse answer(String fullPrompt) {
            promptsSeen.add(fullPrompt);
            return behaviour.apply(promptsSeen.size());
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answer(fullPrompt);
        }
    }
}
