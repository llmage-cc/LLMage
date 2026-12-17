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
import java.util.function.Predicate;

/**
 * The empty-answer self-log must record the SUCCESSFUL retry.
 *
 * <p><b>Defect.</b> When a provider returns an empty content channel whose
 * reasoning channel holds prose the decision validator rejects, the
 * ladder writes "LLM answer was empty; the reasoning-channel text was rejected…"
 * and descends. If a later attempt answers, nothing records the recovery: the
 * postgame analysis reads the rejection line as a lost decision (565 such lines
 * in one 8-model run's transcripts, 16 explicit overstatements).</p>
 *
 * <p><b>Contract.</b> A decision accepted after one or more empty-answer
 * rejections writes exactly ONE bounded recovery line naming the accepting
 * attempt and the rejection count ("Recovered on attempt N after M empty
 * answer(s)"). A first-attempt success writes nothing, and the existing
 * per-rejection failure line is kept unchanged.</p>
 *
 * <p>Offline: the provider is a stub whose call sequence is scripted; the REAL
 * retry ladder and the REAL self-log are exercised through
 * {@code chatAndRecordForTest}. Pre-fix the recovery assertion is RED — no such
 * line exists anywhere in the log.</p>
 */
public class LLMEmptyAnswerRecoveryLogTest {

    private static final String PROSE_REASONING =
            "Turn 19, opponent's turn. I have 7 cards in hand and the board is stable,"
            + " so the best play is to pass and hold up mana.";

    /** A priority menu: 0 = pass priority, then two actions, then the skips. */
    private static Predicate<String> menu() {
        return LLMPlayer.actionMenuForTest(
                Arrays.asList("Play land: Plains", "Cast: Silvercoat Lion"), true);
    }

    /**
     * Stub provider: the first {@code emptyAnswers} calls return the rejected-reasoning
     * shape (empty content, prose reasoning the validator rejects); every later
     * call returns a valid priority answer.
     */
    private static final class ScriptedClient extends LLMClient {
        private final int emptyAnswers;
        private final List<String> prompts = new ArrayList<>();

        ScriptedClient(LLMConfig config, int emptyAnswers) {
            super(config);
            this.emptyAnswers = emptyAnswers;
        }

        private LLMResponse answer(String fullPrompt) {
            prompts.add(fullPrompt);
            if (prompts.size() <= emptyAnswers) {
                return new LLMResponse(PROSE_REASONING, "");
            }
            return new LLMResponse("stub thinking", "0");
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

    private static TestLLMPlayer player(int emptyAnswers) {
        TestLLMPlayer player = new TestLLMPlayer("LogFidelityBot", RangeOfInfluence.ONE, 0);
        player.getLLMConfig()
                .model("stub-model")
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .timeoutSeconds(5)
                .deckAssessmentEnabled(false)
                .verboseLogging(false);
        player.reconnect();
        player.injectTestClient(new ScriptedClient(player.getLLMConfig(), emptyAnswers));
        return player;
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

    private static List<String> recoveryLines(List<String> selfLog) {
        List<String> out = new ArrayList<>();
        for (String line : selfLog) {
            if (line.startsWith("Recovered on attempt ")) {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * One rejected empty answer, then a valid answer: the decision must carry
     * exactly one recovery line naming attempt 2 and the single rejection.
     */
    @Test
    public void singleRejectionThenSuccessWritesOneRecoveryLine() {
        TestLLMPlayer player = player(1);

        LLMResponse resp = player.chatAndRecordForTest(newGame(), priorityPrompt(),
                "priority decision", "priority", menu());

        Assert.assertEquals("the valid retry is the answer", "0", resp.answer);
        List<String> log = player.selfLogForTest();
        List<String> recovered = recoveryLines(log);
        Assert.assertEquals("exactly one bounded recovery line (never one per attempt); selfLog=" + log,
                1, recovered.size());
        Assert.assertTrue("the line must name the accepting attempt and the rejection count: "
                        + recovered.get(0),
                recovered.get(0).contains("Recovered on attempt 2 after 1 empty answer"));
        Assert.assertTrue("the existing per-rejection failure line must be kept; selfLog=" + log,
                log.stream().anyMatch(l -> l.contains("reasoning-channel text was rejected")));
    }

    /**
     * Two rejected empty answers, then a valid answer: still exactly ONE
     * recovery line, with the plural count and the accepting attempt.
     */
    @Test
    public void twoRejectionsThenSuccessWritesExactlyOneRecoveryLineWithCount() {
        TestLLMPlayer player = player(2);

        LLMResponse resp = player.chatAndRecordForTest(newGame(), priorityPrompt(),
                "priority decision", "priority", menu());

        Assert.assertEquals("the valid retry is the answer", "0", resp.answer);
        List<String> log = player.selfLogForTest();
        List<String> recovered = recoveryLines(log);
        Assert.assertEquals("one recovery line total, not one per rejected attempt; selfLog=" + log,
                1, recovered.size());
        Assert.assertTrue("the line must name attempt 3 and the two rejections: " + recovered.get(0),
                recovered.get(0).contains("Recovered on attempt 3 after 2 empty answers"));
    }

    /** A first-attempt success is not a recovery and must not add log noise. */
    @Test
    public void firstAttemptSuccessWritesNoRecoveryLine() {
        TestLLMPlayer player = player(0);

        LLMResponse resp = player.chatAndRecordForTest(newGame(), priorityPrompt(),
                "priority decision", "priority", menu());

        Assert.assertEquals("0", resp.answer);
        Assert.assertTrue("an ordinary decision must not carry a recovery line; selfLog="
                        + player.selfLogForTest(),
                recoveryLines(player.selfLogForTest()).isEmpty());
    }
}
