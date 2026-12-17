package org.mage.test.LLM;

import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.HttpStatusException;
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
 * Confirmed: the reasoning-channel promotion must be
 * VALIDATOR-AWARE.
 *
 * <p>Live defect: a provider that returns an empty {@code content} channel with a
 * non-blank reasoning channel had its reasoning text promoted into the answer
 * UNCONDITIONALLY ({@code LLMPlayer.chatAndRecordWithRetryWithEffort}). For a
 * numeric/menu decision that prose then went to the same number parser: one model's
 * promoted "Turn 19, opponent's turn …" dispatched action index 19, a second model's
 * literal "thought" became the answer, and the format correction quoted whole
 * CoT paragraphs back at the model (13-14 games / 8 models).
 *
 * <p>Pinned here, all offline (the provider call is stubbed):
 * <ol>
 *   <li>a numeric/menu validator never receives prose — the promotion yields no
 *       answer and the call descends the EMPTY-answer ladder (the retry re-sends
 *       the same decision prompt, not a blind format correction);</li>
 *   <li>a mulligan completion of the exact provider shape ("Keep — Two lands, …")
 *       is coerced to the unambiguous leading decision word, so the recovery the
 *       promotion was written for still works;</li>
 *   <li>a yes/no completion is coerced the same way;</li>
 *   <li>free-text decisions (validator null) keep promoting the reasoning text
 *       unchanged.</li>
 * </ol>
 */
public class LLMReasoningPromotionGateTest {

    private static final String PROSE_REASONING =
            "Turn 19, opponent's turn (active player: Beam). I have 7 cards in hand"
            + " and the board is stable, so the best play is to pass and hold up mana.";

    private static final String MULLIGAN_BLEED =
            "Keep — Two lands, one producing {C}, no fast ramp but reasonable spells";

    /** A priority menu standing in for the printed list. */
    private static Predicate<String> menu() {
        return LLMPlayer.actionMenuForTest(
                Arrays.asList("Play land: Plains", "Cast: Silvercoat Lion"), true);
    }

    private static Predicate<String> keepMulligan() {
        return LLMPlayer.validatorByName("keep-mulligan");
    }

    private static Predicate<String> yesNo() {
        return LLMPlayer.validatorByName("yes-no");
    }

    // ── The gate itself (no provider call) ────────────────────────────────

    /**
     * The observed shape: reasoning prose must NOT become a numeric answer.
     * Pre-fix the promotion returned the blob and the number parser mined it.
     */
    @Test
    public void proseReasoningIsNotPromotedForANumericMenu() {
        Assert.assertNull("promoted CoT must never reach a numeric/menu validator",
                LLMPlayer.promotedReasoningAnswer(menu(), PROSE_REASONING));
        Assert.assertNull("the literal word that became the model's answer",
                LLMPlayer.promotedReasoningAnswer(menu(), "thought"));
        Assert.assertNull("prose on the first line of a range decision",
                LLMPlayer.promotedReasoningAnswer(LLMPlayer.numberInRange(0, 6),
                        "I would like to cast the creature, please."));
        Assert.assertNull("a turn number mined from prose is not a decision",
                LLMPlayer.promotedReasoningAnswer(LLMPlayer.numberInRange(0, 6),
                        "Turn 7 — seven cards in hand, so I pass."));
    }

    /** A reasoning channel that IS the decision (first line is the answer) promotes. */
    @Test
    public void decisionShapedReasoningStillPromotes() {
        Assert.assertEquals("the first line is the answer; the trailing reason is not dispatched",
                "2", LLMPlayer.promotedReasoningAnswer(menu(), "2\nREASON: casting the lion wins the race"));
        Assert.assertEquals("a bare number promotes unchanged",
                "0", LLMPlayer.promotedReasoningAnswer(menu(), "0"));
        Assert.assertEquals("a prefixed decision line is stripped, not rejected",
                "1", LLMPlayer.promotedReasoningAnswer(menu(), "Decision: 1\nREASON: play the land first"));
    }

    /**
     * The whole-completion recovery the promotion exists for: the provider routes
     * "Keep — Two lands, …" into the reasoning field. Coerced, not discarded.
     */
    @Test
    public void unambiguousLeadingDecisionWordIsCoerced() {
        Assert.assertEquals("mulligan bleed",
                "keep", LLMPlayer.promotedReasoningAnswer(keepMulligan(), MULLIGAN_BLEED));
        Assert.assertEquals("mulligan verdict",
                "mulligan", LLMPlayer.promotedReasoningAnswer(keepMulligan(),
                        "Mulligan. Six cards with no action is worse than a fresh seven."));
        Assert.assertNull("an ambiguous leading word is NOT coerced",
                LLMPlayer.promotedReasoningAnswer(keepMulligan(), "Not sure — maybe keep this one"));
        Assert.assertNull("a non-decision word is not coerced",
                LLMPlayer.promotedReasoningAnswer(keepMulligan(), "Two lands and no action"));

        Assert.assertEquals("yes/no bleed, affirmative",
                "yes", LLMPlayer.promotedReasoningAnswer(yesNo(), "Yes — pay the {1} and keep the spell."));
        Assert.assertEquals("yes/no bleed, negative",
                "no", LLMPlayer.promotedReasoningAnswer(yesNo(), "No, the cost is too high."));
        Assert.assertNull("prose that never states the decision",
                LLMPlayer.promotedReasoningAnswer(yesNo(), "Probably fine, sure"));
        Assert.assertNull("numeric validators get no word-coercion either",
                LLMPlayer.promotedReasoningAnswer(LLMPlayer.numberInRange(0, 6), "Keep it up"));
    }

    /** Free-text decisions (validator null) keep the historical promotion. */
    @Test
    public void freeTextPromotionIsUnchanged() {
        Assert.assertEquals(PROSE_REASONING,
                LLMPlayer.promotedReasoningAnswer(null, PROSE_REASONING));
        Assert.assertNull("an empty reasoning channel promotes nothing",
                LLMPlayer.promotedReasoningAnswer(null, "   "));
        Assert.assertNull(LLMPlayer.promotedReasoningAnswer(null, null));
    }

    // ── End-to-end through the REAL ladder ───────────────────────────────

    /**
     * The decisive end-to-end assertion. Attempt 1 returns the rejected-reasoning shape
     * (empty content, prose reasoning). The call must be treated as an EMPTY
     * answer: the ladder retries the SAME decision prompt and only the second
     * provider call aborts it (with a non-retryable status, so the test does not
     * wait out the full 30 s descent).
     *
     * <p>RED pre-fix twice over: the prose was promoted, so the second call was
     * the standalone format correction (a different prompt), and the non-retryable
     * abort surfaced as "attempt 1" of that correction's own ladder.
     */
    @Test
    public void proseReasoningDescendsTheEmptyAnswerLadder() {
        List<String> prompts = new ArrayList<>();
        TestLLMPlayer player = stubPlayer(prompts, call -> {
            if (call == 1) {
                return new LLMResponse(PROSE_REASONING, "");
            }
            // Abort the ladder after ONE retry: a non-retryable status is found in
            // the cause chain by isRetryable(), so no 2/4/8/16 s sleeps run.
            throw new RuntimeException(new HttpStatusException(400, "stop after the first retry", null));
        });

        String decisionPrompt = priorityPrompt();
        try {
            player.chatAndRecordForTest(newGame(), decisionPrompt, "summary", "priority", menu());
            Assert.fail("prose-only reasoning for a numeric decision must NOT be dispatched as an answer");
        } catch (RuntimeException e) {
            Assert.assertTrue("expected the ladder to abort on attempt 2 (i.e. attempt 1 descended as EMPTY), got: "
                            + e.getMessage(),
                    e.getMessage() != null && e.getMessage().contains("non-retryable error on attempt 2"));
        }
        Assert.assertEquals("attempt 1 was an empty answer, so the ladder made a second provider call", 2, prompts.size());
        Assert.assertEquals("the retry is the empty-answer retry of the SAME decision prompt,"
                        + " not a blind format correction",
                prompts.get(0), prompts.get(1));
        Assert.assertFalse("no correction prompt may have been sent for prose",
                prompts.get(1).contains("Your previous answer was"));
    }

    /**
     * The recovery the promotion was written for still works end to end: the
     * reasoning-only mulligan completion is coerced to "keep" and accepted on the
     * FIRST attempt (no ladder, no correction).
     */
    @Test
    public void mulliganBleedIsCoercedAndAcceptedInOneCall() {
        List<String> prompts = new ArrayList<>();
        TestLLMPlayer player = stubPlayer(prompts,
                call -> new LLMResponse(MULLIGAN_BLEED, ""));

        LLMResponse resp = player.chatAndRecordForTest(newGame(), "=== MULLIGAN DECISION ===\n"
                + "Your opening hand: Plains, Tundra, Ponder, Daze, Wasteland, Stifle, Force of Will\n"
                + "Reply with ONLY \"keep\" or \"mulligan\".", "mulligan hand", "mulligan", keepMulligan());

        Assert.assertEquals("the coerced leading word is the answer", "keep", resp.answer);
        Assert.assertEquals("a coerced decision needs no retry or correction", 1, prompts.size());
    }

    /** Free text still promotes end to end (validator null path). */
    @Test
    public void freeTextPromotionStillRecoversEndToEnd() {
        List<String> prompts = new ArrayList<>();
        TestLLMPlayer player = stubPlayer(prompts,
                call -> new LLMResponse(PROSE_REASONING, ""));

        LLMResponse resp = player.chatAndRecordForTest(newGame(), "=== NAME A CARD ===\n"
                + "Name a card for Cabal Therapy.", "name a card", "name-card", null);

        Assert.assertEquals("free text keeps the whole reasoning completion", PROSE_REASONING, resp.answer);
        Assert.assertEquals("free text needs no retry", 1, prompts.size());
    }

    // ── Harness ──────────────────────────────────────────────────────────

    /** A realistic priority prompt (the correction must be able to quote it). */
    private static String priorityPrompt() {
        return "=== NEW GAME EVENTS ===\n"
                + "(No new events since your last action)\n"
                + "(Total game events: 42)\n"
                + "\n=== CURRENT BOARD STATE ===\n"
                + "Turn: 7 | Phase: Precombat Main\n"
                + "Active player: LadderProbeBot\n"
                + "\n--- Your Battlefield ---\n"
                + "  2x Plains\n"
                + "\n--- LadderProbeBot's Battlefield ---\n"
                + "  (empty)\n"
                + "\n=== AVAILABLE ACTIONS ===\n"
                + "0. Pass priority (skip this priority window only)\n"
                + "1. Play land: Plains\n"
                + "2. Cast: Silvercoat Lion ({1}{W})\n"
                + "3. SKIP TO YOUR NEXT TURN\n"
                + "4. SKIP TO END STEP BEFORE YOUR TURN\n"
                + "5. SKIP UNTIL STACK RESOLVES\n"
                + "6. CANCEL ALL SKIPS\n"
                + "7. CONCEDE\n";
    }

    private static Game newGame() {
        return new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
    }

    /**
     * Offline seat whose provider behaviour is a function of the 1-based call
     * index, recording every prompt it is sent.
     */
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
