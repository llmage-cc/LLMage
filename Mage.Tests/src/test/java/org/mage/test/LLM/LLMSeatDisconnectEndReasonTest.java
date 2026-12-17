package org.mage.test.LLM;

import mage.constants.Outcome;
import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameImpl;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.HttpStatusException;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import mage.target.TargetPlayer;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A game that ends because a
 * client-key LLM seat's browser connection was not restored within the web
 * proxy's grace period gets its OWN end reason, {@code seat_disconnected}, read
 * as "seat disconnected until the grace period expired".
 *
 * <p>In the engine the grace expiry is observable only at the seat's LLM
 * transport: the prompt was handed to the browser (or its proxy session) and no
 * answer ever came back — a client-key bridge timeout — or the transport finds
 * no browser session at all. Today both shapes forfeit through
 * {@code LLMPlayer.concedeOnTerminalFailure} and are saved as
 * {@code llm_failure}, which reads as a model/provider failure. The save must
 * distinguish the two: a dead connection is not a failed model, and it is not a
 * played-out win either.
 *
 * <p>Offline and deterministic: the provider client is a stub injected through
 * the player's protected {@code client} field; no bridge transport, no network.
 * Fixture shape mirrors {@code LLMTargetChoiceTerminalSeatTest}.
 */
public class LLMSeatDisconnectEndReasonTest {

    private static final int TIMEOUT_SECONDS = 600;

    /** The exact failure shape of {@code LLMClient.sendViaBridge} on a bridge timeout. */
    private static RuntimeException clientKeyTimeout() {
        return new RuntimeException("LLM API call failed: Browser LLM call timed out after "
                + TIMEOUT_SECONDS + "s",
                new IOException("Browser LLM call timed out after " + TIMEOUT_SECONDS
                        + "s (requestId=test-request)",
                        new TimeoutException(TIMEOUT_SECONDS + "s")));
    }

    /**
     * The exact failure shape of a dead key holder: {@code LLMBridgeRegistry.request}
     * raises {@code IllegalStateException("No browser session for LLM seat …")} when
     * the transport reports the prompt was not delivered, and
     * {@code LLMClient.sendViaBridge} wraps it as "LLM bridge unavailable: …".
     */
    private static RuntimeException noBrowserSession(String seatName) {
        String msg = "No browser session for LLM seat " + seatName + " (seatId=" + UUID.randomUUID()
                + ") — the browser that configured this seat must stay connected, or the seat"
                + " must be configured with a server-side key.";
        return new RuntimeException("LLM API call failed: LLM bridge unavailable: " + msg,
                new IOException("LLM bridge unavailable: " + msg, new IllegalStateException(msg)));
    }

    /** Provider stub that fails every call with the given shape and counts the calls. */
    private static final class FailingClient extends LLMClient {
        final AtomicInteger calls = new AtomicInteger();
        private final java.util.function.Supplier<RuntimeException> failure;

        FailingClient(LLMConfig config, java.util.function.Supplier<RuntimeException> failure) {
            super(config);
            this.failure = failure;
        }

        private RuntimeException fail() {
            calls.incrementAndGet();
            return failure.get();
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            throw fail();
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            throw fail();
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            throw fail();
        }
    }

    /** Client-key seat whose provider call always fails with the injected shape. */
    private static class TargetFailurePlayer extends LLMPlayer {
        TargetFailurePlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(TIMEOUT_SECONDS)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false)
                    .useClientKey(true);
        }

        /** No init-time network probes. */
        @Override
        protected boolean isTestHarness() {
            return true;
        }

        void injectClient(LLMClient stub) {
            this.client = stub;
        }
    }

    /**
     * Priority-path seat: drive the real retry ladder exactly as the priority
     * prompt does (the fixture game has an empty action menu, so the real
     * {@code promptAndExecute} would just pass without a provider call).
     */
    private static final class PriorityFailurePlayer extends TargetFailurePlayer {
        PriorityFailurePlayer(String name) {
            super(name);
        }

        @Override
        protected boolean promptAndExecute(Game game, boolean finalAttempt) {
            chatAndRecordWithRetry("=== PRIORITY ===\nTurn: 1 | Phase: Precombat Main",
                    "seat-disconnect probe", "priority", 1, "PRECOMBAT_MAIN");
            return true;
        }
    }

    private static Deck forestDeck(UUID playerId) {
        Deck deck = new Deck();
        for (int i = 0; i < 40; i++) {
            deck.getCards().add(new Forest(playerId,
                    new CardSetInfo("Forest", "TEST", "1", Rarity.LAND)));
        }
        return deck;
    }

    private static Game newGame() {
        Game game = new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
        GameOptions options = new GameOptions();
        options.testMode = true;
        options.skipInitShuffling = true;
        game.setGameOptions(options);
        return game;
    }

    private static void addPlayer(Game game, Player player) {
        Deck deck = forestDeck(player.getId());
        game.loadCards(deck.getCards(), player.getId());
        game.addPlayer(player, deck);
    }

    /** Reproduce {@code GameImpl.init}'s pre-game window (fills the range data). */
    private static void openPreGameWindow(Game game) {
        for (Player player : game.getPlayers().values()) {
            player.beginTurn(game);
        }
    }

    /** Drive the engine's ordinary concede unwind (what the game loop does next). */
    private static void unwindConcede(Game game) {
        ((GameImpl) game).checkConcede();
        ((GameImpl) game).checkIfGameIsOver();
    }

    /**
     * A mid-game target callback whose client-key bridge timed out: the seat
     * forfeits and the save must say {@code seat_disconnected}, not a provider
     * failure and not a technical win.
     */
    @Test
    public void clientKeyBridgeTimeoutRecordsSeatDisconnected() {
        Game game = newGame();
        TargetFailurePlayer llm = new TargetFailurePlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                LLMSeatDisconnectEndReasonTest::clientKeyTimeout);
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());

        boolean chosen;
        try {
            chosen = llm.chooseTarget(Outcome.Damage, new TargetPlayer(1, 1, false), null, game);
        } catch (RuntimeException e) {
            Assert.fail("the client-key timeout escaped chooseTarget instead of forfeiting: " + e);
            return;
        }
        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);
        Assert.assertEquals("one client-key timeout is terminal — exactly ONE provider call",
                1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a dead browser connection must be its own end reason",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertNotEquals("it must not be filed as a model/provider failure",
                GameEndReason.LLM_FAILURE, game.getState().getEndReason());
        Assert.assertNotEquals("it must not be filed as an engine technical error",
                GameEndReason.TECHNICAL_ERROR, game.getState().getEndReason());
        Assert.assertEquals("the results view must report it for this seat",
                GameEndReason.SEAT_DISCONNECTED,
                GameEndReason.resolve(false, false, false, game.getState().getEndReason()));

        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the disconnected seat loses", llm.hasLost());
        Assert.assertFalse("the disconnected seat must not be credited a win", llm.hasWon());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", opponent.hasQuit());
    }

    /**
     * The other dead-connection shape: the transport has no browser session for
     * the seat at dispatch time. Same reason, same normal loss save.
     */
    @Test
    public void missingBrowserSessionRecordsSeatDisconnected() {
        Game game = newGame();
        TargetFailurePlayer llm = new TargetFailurePlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                () -> noBrowserSession(llm.getName()));
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());

        boolean chosen;
        try {
            chosen = llm.chooseTarget(Outcome.Damage, new TargetPlayer(1, 1, false), null, game);
        } catch (RuntimeException e) {
            Assert.fail("'No browser session' escaped chooseTarget instead of forfeiting: " + e);
            return;
        }
        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);
        Assert.assertEquals("a dead seat must not be retried", 1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a missing browser session is a seat disconnect, not a model failure",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertNotEquals(GameEndReason.LLM_FAILURE, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the dead seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
    }

    /**
     * Scope guard: a real provider failure (non-retryable 401) at the same
     * callback keeps the existing {@code llm_failure} reason. Only a dead
     * connection gets the new value.
     */
    @Test
    public void providerFailureStillRecordsLlmFailure() {
        Game game = newGame();
        TargetFailurePlayer llm = new TargetFailurePlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                () -> new RuntimeException("LLM API call failed: missing authorization",
                        new HttpStatusException(401, "missing authorization", null)));
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());

        boolean chosen;
        try {
            chosen = llm.chooseTarget(Outcome.Damage, new TargetPlayer(1, 1, false), null, game);
        } catch (RuntimeException e) {
            Assert.fail("a non-retryable provider failure must forfeit, not escape: " + e);
            return;
        }
        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);

        unwindConcede(game);

        Assert.assertEquals("a provider failure stays a model failure",
                GameEndReason.LLM_FAILURE, game.getState().getEndReason());
        Assert.assertNotEquals("a provider failure is not a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the failing seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins", opponent.hasWon());
    }

    /**
     * Priority is the one path that used to pass instead of forfeiting when the
     * browser session was already gone (only a *timeout* forfeited). A seat that
     * is no longer reachable must forfeit with the same reason; otherwise the
     * dead seat auto-passes for the rest of the game and the save is an ordinary
     * win.
     */
    @Test
    public void priorityMissingBrowserSessionForfeitsWithSeatDisconnected() {
        Game game = newGame();
        PriorityFailurePlayer llm = new PriorityFailurePlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                () -> noBrowserSession(llm.getName()));
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());

        boolean handled = llm.priority(game);
        Assert.assertTrue("priority() must return a handled value after the forfeit", handled);
        Assert.assertEquals("a dead seat is not retried", 1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a priority-time dead connection is a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game ends instead of auto-passing forever", game.hasEnded());
        Assert.assertTrue("the dead seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins", opponent.hasWon());
    }
}
