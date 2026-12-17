package org.mage.test.LLM;

import mage.player.llm.HttpStatusException;
import mage.server.game.GameController;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

/**
 * The critical-error leg of the end-reason contract: when a game is stopped
 * by a client-key LLM seat's dead browser connection, the save must record
 * {@code seat_disconnected}, not {@code technical_error} (and not
 * {@code llm_failure}). The classifier is what {@code GameController.endGameWithError}
 * consults after {@code endWithTechnicalWinner} has awarded the technical result.
 *
 * <p>Pure function, no game fixture: the two dead-connection shapes are exactly
 * the ones the bridge raises — a {@link TimeoutException} (the browser wait) or
 * the {@code "No browser session for LLM seat"} delivery failure. A provider
 * failure (HTTP status, empty answer) must NOT match.
 */
public class LLMSeatDisconnectClassificationTest {

    private static Throwable timeoutChain() {
        return new RuntimeException("LLM API call failed: Browser LLM call timed out after 600s",
                new IOException("Browser LLM call timed out after 600s (requestId=test-request)",
                        new TimeoutException("600s")));
    }

    private static Throwable noBrowserSessionChain() {
        String msg = "No browser session for LLM seat LLM seat (seatId=" + java.util.UUID.randomUUID()
                + ") — the browser that configured this seat must stay connected.";
        return new RuntimeException("LLM API call failed: LLM bridge unavailable: " + msg,
                new IOException("LLM bridge unavailable: " + msg,
                        new IllegalStateException(msg)));
    }

    @Test
    public void clientKeyBridgeTimeoutIsSeatConnectionLoss() {
        Assert.assertTrue("a bridge timeout is the grace-expiry shape",
                GameController.isClientKeySeatConnectionLoss(timeoutChain()));
    }

    @Test
    public void missingBrowserSessionIsSeatConnectionLoss() {
        Assert.assertTrue("no delivery target is the same dead-seat shape",
                GameController.isClientKeySeatConnectionLoss(noBrowserSessionChain()));
    }

    @Test
    public void providerFailureIsNotSeatConnectionLoss() {
        Throwable provider = new RuntimeException("LLM API call failed: missing authorization",
                new HttpStatusException(401, "missing authorization", null));
        Assert.assertFalse("a model/provider failure is not a seat disconnect",
                GameController.isClientKeySeatConnectionLoss(provider));
    }

    @Test
    public void plainGameErrorIsNotSeatConnectionLoss() {
        Assert.assertFalse("an ordinary engine error keeps technical_error",
                GameController.isClientKeySeatConnectionLoss(
                        new IllegalStateException("card bug in resolution")));
        Assert.assertFalse("a null cause is not a seat disconnect",
                GameController.isClientKeySeatConnectionLoss(null));
    }
}
