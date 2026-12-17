package mage.player.llm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

/**
 * Pins the empty-answer diagnostic for endpoints that bill a reasoning
 * completion without reporting {@code reasoning_tokens}.
 *
 * <p><b>Defect.</b> The empty-answer rejection printed
 * {@code "(no reasoning reported either)"} whenever no thinking text and no
 * {@code reasoning_tokens} count were present. ollama.com never reports
 * {@code reasoning_tokens} (measured 2026-11-17: 2,793 completion tokens with
 * {@code reasoning=None}) while the model had clearly reasoned, so the message
 * asserted the opposite of what happened and hid the only evidence of work —
 * the billed completion tokens.
 *
 * <p><b>Contract.</b> When there is no reasoning text and no reasoning-token
 * count but {@code usage.completionTokens > 0}, the rejection reports
 * {@code "(N completion tokens billed, reasoning text not returned)"}. The other
 * two branches (thinking text, reasoning tokens) are unchanged, and a response
 * with no usage object keeps the old wording.
 *
 * <p>Deterministic: a stub client scripts the responses; the real retry ladder
 * and its per-attempt error log are exercised through
 * {@code chatAndRecordForTest}. The assertion is on the player's own log record,
 * which is exactly what a run's server log showed.
 */
public class LLMEmptyAnswerBillingTest {

    @BeforeClass
    public static void checkLlmHarnessEnabled() {
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    // ------------------------------------------------------------------
    // Format: the three branches of the diagnostic
    // ------------------------------------------------------------------

    /** Billed completion tokens, no reasoning tokens: the measured ollama.com shape. */
    @Test
    public void billedCompletionTokensAreReportedWhenReasoningIsHidden() {
        LLMResponse resp = new LLMResponse("", "",
                new LLMResponse.Usage(100, 2793, 2893, null), null, "stop");

        Assert.assertEquals(" (2793 completion tokens billed, reasoning text not returned)",
                LLMPlayer.emptyAnswerBillingInfo(resp));
    }

    /** No usage object at all: no billing evidence, so the old wording stays. */
    @Test
    public void noUsageKeepsTheOldWording() {
        LLMResponse resp = new LLMResponse("", "", null, null, "stop");

        Assert.assertEquals(" (no reasoning reported either)",
                LLMPlayer.emptyAnswerBillingInfo(resp));
    }

    /** A zero completion count carries no evidence either. */
    @Test
    public void zeroCompletionTokensKeepTheOldWording() {
        LLMResponse resp = new LLMResponse("", "",
                new LLMResponse.Usage(12, 0, 12, null), null, "stop");

        Assert.assertEquals(" (no reasoning reported either)",
                LLMPlayer.emptyAnswerBillingInfo(resp));
    }

    // ------------------------------------------------------------------
    // Call site: the real ladder must log the new message
    // ------------------------------------------------------------------

    /**
     * The measured shape reaches the retry ladder's error line: one empty answer
     * billed 2,793 completion tokens with no reasoning-token count must be logged
     * with the billed count, not "no reasoning reported either". The second call
     * answers, so the decision succeeds and the test costs one retry delay.
     */
    @Test
    public void emptyAnswerLadderLogsTheBilledCompletionTokens() {
        TestLLMPlayer player = new TestLLMPlayer("BillingBot", RangeOfInfluence.ONE, 0);
        player.getLLMConfig()
                .model("stub-model")
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .timeoutSeconds(5)
                .deckAssessmentEnabled(false)
                .verboseLogging(false);
        player.reconnect();
        player.injectTestClient(new BillingStubClient(player.getLLMConfig()));

        CapturingHandler capture = new CapturingHandler();
        Logger playerLog = Logger.getLogger(LLMPlayer.class);
        playerLog.addAppender(capture);
        LLMResponse resp;
        try {
            resp = player.chatAndRecordForTest(newGame(), priorityPrompt(),
                    "priority decision", "priority", menu());
        } finally {
            playerLog.removeAppender(capture);
        }

        Assert.assertEquals("the retry must answer, so the decision succeeds", "0", resp.answer);

        List<String> empties = new ArrayList<>();
        for (String message : capture.messages) {
            if (message != null && message.contains("LLM returned empty answer")) {
                empties.add(message);
            }
        }
        Assert.assertEquals("exactly one empty-answer rejection must be logged: " + empties,
                1, empties.size());
        String line = empties.get(0);
        Assert.assertTrue("the rejection must report the billed completion tokens, got: " + line,
                line.contains("(2793 completion tokens billed, reasoning text not returned)"));
        Assert.assertFalse("the rejection must not claim nothing was reported, got: " + line,
                line.contains("no reasoning reported either"));
    }

    // ------------------------------------------------------------------
    // Stub provider and fixtures
    // ------------------------------------------------------------------

    private static Predicate<String> menu() {
        return LLMPlayer.actionMenuForTest(
                Arrays.asList("Play land: Plains", "Cast: Silvercoat Lion"), true);
    }

    private static Game newGame() {
        return new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
    }

    private static String priorityPrompt() {
        return "=== NEW GAME EVENTS ===\n(No new events since your last action)\n"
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

    /**
     * First call: the measured ollama.com empty-answer shape — no thinking text,
     * no reasoning-token count, 2,793 completion tokens billed. Later calls answer
     * validly so the ladder does not sleep through all five attempts.
     */
    private static final class BillingStubClient extends LLMClient {
        private int calls;

        BillingStubClient(LLMConfig config) {
            super(config);
        }

        private LLMResponse next() {
            calls++;
            if (calls == 1) {
                return new LLMResponse("", "",
                        new LLMResponse.Usage(100, 2793, 2893, null), null, "stop");
            }
            return new LLMResponse("decided", "0");
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return next();
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return next();
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return next();
        }
    }

    private static final class CapturingHandler extends AppenderSkeleton {
        final List<String> messages = new ArrayList<>();

        @Override
        protected void append(LoggingEvent event) {
            if (event != null) messages.add(String.valueOf(event.getMessage()));
        }

        @Override
        public void close() {
        }

        @Override
        public boolean requiresLayout() {
            return false;
        }
    }
}
