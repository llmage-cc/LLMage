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
import java.util.List;
import java.util.function.Function;

/**
 * The NUDGE half of the strict yes/no path.
 *
 * <p>Live defect: the yes/no prompt itself is well formed ({@code Question:},
 * {@code Source:}, {@code Rules:}, "Reply with ONLY the word 'yes' or the word
 * 'no'"), but the corrections that follow a prose answer did not restate the
 * question — they only said "This is a strict yes/no question". Four games were
 * forfeited on prose ("LLM did not answer the yes/no prompt with exactly yes or
 * no") because the retry asked for a one-word answer without saying one word to
 * WHAT; the model had no copy of the question in its context (the prompt is not
 * in conversation history, only the compact summary).
 *
 * <p>Fixed by the self-contained correction: every yes/no correction now carries the original
 * yes/no prompt (question, source, rules) under
 * {@code === ORIGINAL DECISION PROMPT ===}. Pinned here at the prompt-construction
 * level and end-to-end through {@code chatAndRecord} with the real
 * {@code YES_NO_FORMAT_NUDGES} correction budget.
 */
public class LLMYesNoNudgeTest {

    private static final String YES_NO_PROMPT =
            "=== YES/NO DECISION ===\n"
            + "Question: Discard your hand and draw five?\n"
            + "Source: Will of the Jeskai\n"
            + "Rules: Discard your hand, then draw five cards.\n"
            + "Turn: 6 | Phase: Precombat Main\n"
            + "\nReply YES to accept, or NO to decline.\n"
            + "\nReply with ONLY the word 'yes' or the word 'no' — nothing else.";

    /** The exact production budget for a strict yes/no question. */
    private static final int NUDGES = 2;

    // ── The nudge text ────────────────────────────────────────────────────

    @Test
    public void yesNoCorrectionRestatesTheQuestion() {
        String nudge = LLMPlayer.correctionPromptForTest(
                LLMPlayer.validatorByName("yes-no"), "I think I would rather keep my hand.", 1, NUDGES,
                YES_NO_PROMPT);

        Assert.assertTrue("the nudge must carry the original decision prompt:\n" + nudge,
                nudge.contains("=== ORIGINAL DECISION PROMPT ==="));
        Assert.assertTrue("…so the QUESTION can be re-read:\n" + nudge,
                nudge.contains("Question: Discard your hand and draw five?"));
        Assert.assertTrue("…with the source that causes it:\n" + nudge,
                nudge.contains("Source: Will of the Jeskai"));
        Assert.assertTrue("…and the rules text:\n" + nudge,
                nudge.contains("Rules: Discard your hand, then draw five cards."));
        Assert.assertTrue("the strict one-word contract is still the instruction:\n" + nudge,
                nudge.contains("reply with exactly the single word \"yes\"")
                        && nudge.contains("nothing else"));
        Assert.assertTrue("the quoted previous answer is kept",
                nudge.contains("Your previous answer was: \"I think I would rather keep my hand.\""));
        Assert.assertTrue("the nudge is numbered for the 2-nudge budget",
                nudge.contains("This is correction 1 of 2."));
    }

    @Test
    public void secondNudgeIsNumberedAndStillCarriesTheQuestion() {
        String nudge = LLMPlayer.correctionPromptForTest(
                LLMPlayer.validatorByName("yes-no"), "Still thinking about it.", 2, NUDGES, YES_NO_PROMPT);
        Assert.assertTrue(nudge.contains("This is correction 2 of 2."));
        Assert.assertTrue("the question survives every nudge",
                nudge.contains("Question: Discard your hand and draw five?"));
    }

    // ── End to end through chatAndRecord ──────────────────────────────────

    /**
     * A prose answer takes the first nudge; the nudge must contain the question,
     * and the clean answer that follows is accepted.
     */
    @Test
    public void proseAnswerGetsAQuestionBearingNudgeEndToEnd() {
        List<String> prompts = new ArrayList<>();
        TestLLMPlayer player = stubPlayer(prompts, call -> call == 1
                ? new LLMResponse("stub thinking", "Probably not — I want to keep this hand.")
                : new LLMResponse("stub thinking", "no"));

        LLMResponse resp = player.chatAndRecordForTest(newGame(), YES_NO_PROMPT, "yes/no: draw five",
                "choose-use", LLMPlayer.validatorByName("yes-no"), NUDGES);

        Assert.assertEquals("the one-word answer is accepted", "no", resp.answer);
        Assert.assertEquals("one prose answer + one nudge with the real budget", 2, prompts.size());

        String nudge = prompts.get(1);
        Assert.assertTrue("the nudge the model actually receives must restate the question:\n" + nudge,
                nudge.contains("Question: Discard your hand and draw five?"));
        Assert.assertTrue("…and carry the original prompt block:\n" + nudge,
                nudge.contains("=== ORIGINAL DECISION PROMPT ==="));
        Assert.assertTrue("…and keep the strict format instruction:\n" + nudge,
                nudge.contains("reply with exactly the single word \"yes\""));
    }

    /**
     * The pre-fix forfeit shape: prose twice. The nudge(s) still carry the
     * question, and when the budget is exhausted the ORIGINAL answer is returned
     * so the caller's forfeit message quotes what the model actually said.
     */
    @Test
    public void twoProseAnswersExhaustTheBudgetWithQuestionBearingNudges() {
        List<String> prompts = new ArrayList<>();
        String prose = "I would rather keep my hand and not discard it.";
        TestLLMPlayer player = stubPlayer(prompts, call -> new LLMResponse("stub thinking", prose));

        LLMResponse resp = player.chatAndRecordForTest(newGame(), YES_NO_PROMPT, "yes/no: draw five",
                "choose-use", LLMPlayer.validatorByName("yes-no"), NUDGES);

        Assert.assertEquals("after the budget the original answer is returned for the caller's forfeit",
                prose, resp.answer);
        Assert.assertEquals("one prose answer + two nudges", 3, prompts.size());
        for (int i = 1; i < prompts.size(); i++) {
            Assert.assertTrue("nudge " + i + " must carry the question:\n" + prompts.get(i),
                    prompts.get(i).contains("Question: Discard your hand and draw five?"));
            Assert.assertTrue("nudge " + i + " must carry the original prompt block",
                    prompts.get(i).contains("=== ORIGINAL DECISION PROMPT ==="));
        }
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
