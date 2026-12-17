package org.mage.test.LLM;

import mage.constants.RangeOfInfluence;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

/**
 * GATED probe for the empty-answer ladder's escape paths.
 *
 * <p>This is a diagnosis-only probe (no behaviour change): the five-rung ladder
 * throw is real, but where it lands depends on the callback. This probe pins the
 * two cheap, deterministic facts the diagnosis relies on:
 * <ol>
 *   <li>a both-channels-empty response exhausts the ladder and throws the
 *       documented {@code "LLM empty-answer loop survived the full
 *       reasoning-effort descent … 5 attempts."} message
 *       ({@code LLMPlayer.chatAndRecordWithRetryWithEffort:2019-2029});</li>
 *   <li>{@code thrownAfterFullLadder(...)} classifies exactly that throw as the
 *       one {@code priority()} converts into the legal pass fallback
 *       ({@code LLMPlayer.priority:2999-3031} + {@code passPriorityOnUnrecoverable:3065-3070}),
 *       and does NOT classify an ordinary runtime failure.</li>
 * </ol>
 *
 * <p>The remaining escape paths — {@code GameImpl.playPriority} auto-restore and
 * log truncation for a non-priority callback, and
 * {@code GameController.endGameWithError → endWithTechnicalWinner(life)} when a
 * step throws — are out of scope here; they need a
 * full-engine fixture and are deliberately NOT duplicated here.
 *
 * <p>GATED because the ladder sleeps between attempts (~8 s). Run with:
 * {@code mvn -o -pl Mage.Tests -am -Dtest=LLMLadderEscapeProbeTest -DfailIfNoTests=false
 * -Dxmage.llm.ladderProbe=true test}
 */
public class LLMLadderEscapeProbeTest {

    @BeforeClass
    public static void checkGate() {
        Assume.assumeTrue("Ladder probe is gated: set -Dxmage.llm.ladderProbe=true to run",
                Boolean.getBoolean("xmage.llm.ladderProbe"));
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    /** Exposes the protected discriminator priority() uses. */
    private static final class ProbePlayer extends TestLLMPlayer {
        ProbePlayer() {
            super("LadderProbeBot", RangeOfInfluence.ONE, 0);
        }

        boolean thrownAfterFullLadderForTest(Throwable t) {
            return thrownAfterFullLadder(t);
        }
    }

    private static ProbePlayer probePlayer() {
        ProbePlayer player = new ProbePlayer();
        player.getLLMConfig()
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .model("ladder-probe")
                .temperature(0.0)
                .maxTokens(256)
                .timeoutSeconds(5)
                .deckAssessmentEnabled(false)
                .verboseLogging(false);
        player.reconnect();
        player.injectTestClient(new LLMClient(player.getLLMConfig()) {
            @Override
            public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                String promptType, Integer turn,
                                                String phaseStep, String effortOverride) {
                return new LLMResponse("", ""); // BOTH channels empty
            }

            @Override
            public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                          String promptType, Integer turn,
                                                          String phaseStep, String effortOverride) {
                return new LLMResponse("", "");
            }
        });
        return player;
    }

    /** The ladder exhausts after 5 attempts and throws the documented message. */
    @Test
    public void ladderExhaustionThrowsTheDocumentedMessage() {
        ProbePlayer player = probePlayer();

        RuntimeException thrown = null;
        try {
            player.chatAndRecordWithRetryTest("priority probe", "summary", "priority", 1, "T1.M1");
            Assert.fail("a both-channels-empty answer must exhaust the ladder");
        } catch (RuntimeException e) {
            thrown = e;
        }

        Assert.assertNotNull(thrown);
        Assert.assertTrue("expected the descent-survived message, got: " + thrown.getMessage(),
                thrown.getMessage().contains(
                        "LLM empty-answer loop survived the full reasoning-effort descent"));
        Assert.assertTrue("the message must name the 5-attempt bound, got: " + thrown.getMessage(),
                thrown.getMessage().contains("5 attempts"));
    }

    /**
     * The priority catch is narrow: it converts exactly this ladder throw to a
     * pass, and rethrows anything else (the play-on contract).
     */
    @Test
    public void ladderThrowIsClassifiedForThePriorityPassFallback() {
        ProbePlayer player = probePlayer();
        RuntimeException thrown = null;
        try {
            player.chatAndRecordWithRetryTest("priority probe", "summary", "priority", 1, "T1.M1");
            Assert.fail("expected the empty-answer ladder to exhaust");
        } catch (RuntimeException e) {
            thrown = e;
        }

        Assert.assertTrue("priority() must recognize the ladder exhaustion and pass priority",
                player.thrownAfterFullLadderForTest(thrown));
        Assert.assertFalse("an ordinary runtime failure must still propagate (auto-restore)",
                player.thrownAfterFullLadderForTest(new RuntimeException("ordinary engine failure")));
        Assert.assertFalse("a plain provider message that does not name the ladder is not classified",
                player.thrownAfterFullLadderForTest(new RuntimeException("LLM returned null response")));
    }
}
