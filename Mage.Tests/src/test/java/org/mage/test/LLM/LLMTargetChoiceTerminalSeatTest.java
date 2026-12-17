package org.mage.test.LLM;

import mage.constants.Outcome;
import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.s.SilvercoatLion;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.filter.FilterPermanent;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameImpl;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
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
import mage.target.common.TargetPermanentAmount;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Terminal client-key failures at a TARGET-SELECTION call site.
 *
 * <p>Regression guard: the terminal client-key timeout rule used to be scoped to
 * {@code LLMPlayer.priority()}. A bridge timeout that landed in
 * {@code chooseTarget} / {@code chooseTargetAmount} still threw out of the
 * callback; mid-game the guard rethrew it, so it reached
 * {@code GameImpl.playPriority}'s inner catch: a FATAL "Game error", a rollback,
 * and a re-dispatch of the same unanswerable decision — then the dead seat
 * fast-failed {@code No browser session} through the 5-attempt ladder. No
 * {@code LLM_FAILURE} forfeit, no clean loss.
 *
 * <p>The engine cannot recover from this: target selection has no legal "pass",
 * and the seat's key holder is gone, so re-issuing the decision can only fail
 * again. The seat must forfeit — {@code endReason = seat_disconnected} (a
 * dead browser connection is not a model failure), opponent wins, both seats
 * still {@code quit:false} (a normal loss save, not a quit/tech win).
 *
 * <p>Policy pinned here:
 * <ol>
 *   <li>A client-key bridge TIMEOUT at a target-selection callback is terminal:
 *       exactly one provider call, the seat forfeits, nothing is rethrown.</li>
 *   <li>Mid-game {@code No browser session} from the bridge is the same policy
 *       (the key holder is gone), and is not retried by the ladder.</li>
 *   <li>Scope pin: an ordinary non-retryable provider status (401) at the same
 *       callback still propagates unchanged — only client-key seat failures
 *       forfeit.</li>
 * </ol>
 *
 * <p>Offline and deterministic: the provider client is a stub injected through
 * the player's protected {@code client} field; no bridge transport, no network.
 * Fixture shape mirrors {@code LLMClientKeyTimeoutPolicyTest}.
 */
public class LLMTargetChoiceTerminalSeatTest {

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

    /** Client-key seat whose provider call always fails. */
    private static final class TargetTimeoutPlayer extends LLMPlayer {
        TargetTimeoutPlayer(String name) {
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

    /** Put one permanent onto the battlefield (the harness's own cheat path). */
    private static void putPermanent(Game game, Player controller, Card card) {
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(new PutToBattlefieldInfo(card, false)),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
    }

    private static Card forest(Player owner) {
        return new Forest(owner.getId(), new CardSetInfo("Forest", "TEST", "1", Rarity.LAND));
    }

    private static Card lion(Player owner) {
        return new SilvercoatLion(owner.getId(),
                new CardSetInfo("Silvercoat Lion", "TEST", "1", Rarity.COMMON));
    }

    /** Drive the engine's ordinary concede unwind (what the priority loop does next). */
    private static void unwindConcede(Game game) {
        ((GameImpl) game).checkConcede();
        ((GameImpl) game).checkIfGameIsOver();
    }

    /**
     * Case 1: a client-key bridge timeout at {@code chooseTarget} (mid-game) must
     * forfeit the seat — not throw into {@code GameImpl.playPriority}'s auto-restore.
     */
    @Test
    public void midGameTargetTimeoutForfeitsTheSeat() {
        Game game = newGame();
        TargetTimeoutPlayer llm = new TargetTimeoutPlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                LLMTargetChoiceTerminalSeatTest::clientKeyTimeout);
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        // The priority loop has started: this is a MID-GAME callback, not the
        // pre-game window (which has its own, older, forfeit guard).
        game.getState().setPriorityPlayerId(llm.getId());

        boolean chosen;
        try {
            chosen = llm.chooseTarget(Outcome.Damage, new TargetPlayer(1, 1, false), null, game);
        } catch (RuntimeException e) {
            Assert.fail("BASE defect: the client-key timeout escaped chooseTarget, so"
                    + " GameImpl.playPriority logs a FATAL game error, rolls back and"
                    + " re-dispatches the same unanswerable decision (then the dead seat"
                    + " fast-fails 'No browser session' through the ladder) instead of"
                    + " forfeiting the seat: " + e);
            return;
        }

        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);
        Assert.assertEquals("one client-key timeout is terminal — exactly ONE provider call",
                1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a dead browser connection must be recorded as a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the timing-out seat loses", llm.hasLost());
        Assert.assertFalse("the opponent must not be marked lost", opponent.hasLost());
        // No game loop runs in this focused fixture, so GameImpl.END's winnerId is
        // never stamped (getWinner() would read "Game is a draw"); hasWon()/hasLost()
        // are what checkIfGameIsOver assigns — the seat-level win/loss shape the
        // save and the end view read.
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
        Assert.assertFalse("the forfeiting seat must not be credited a win", llm.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", opponent.hasQuit());
    }

    /**
     * Case 2: {@code chooseTargetAmount} has no catch of its own at base — the
     * timeout escapes the engine callback entirely. Same forfeit contract.
     */
    @Test
    public void midGameTargetAmountTimeoutForfeitsTheSeat() {
        Game game = newGame();
        TargetTimeoutPlayer llm = new TargetTimeoutPlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                LLMTargetChoiceTerminalSeatTest::clientKeyTimeout);
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());
        // A candidate for the "distribute N damage" prompt.
        putPermanent(game, llm, forest(llm));

        TargetPermanentAmount target =
                new TargetPermanentAmount(3, 1, 1, new FilterPermanent());
        boolean chosen;
        try {
            chosen = llm.chooseTargetAmount(Outcome.Damage, target, null, game);
        } catch (RuntimeException e) {
            Assert.fail("BASE defect: the client-key timeout escaped chooseTargetAmount"
                    + " (no catch at this call site) into the engine's auto-restore"
                    + " instead of forfeiting the seat: " + e);
            return;
        }

        Assert.assertFalse("no amount was distributed — the seat forfeited instead", chosen);
        Assert.assertEquals("one client-key timeout is terminal — exactly ONE provider call",
                1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a dead browser connection must be recorded as a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the timing-out seat loses", llm.hasLost());
        Assert.assertFalse("the forfeiting seat must not be credited a win", llm.hasWon());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", opponent.hasQuit());
    }

    /**
     * Case 3: a dead key holder ("No browser session") at a target call site is the
     * same terminal policy, and must NOT burn the 5-attempt ladder.
     */
    @Test
    public void midGameNoBrowserSessionForfeitsWithoutRetrying() {
        Game game = newGame();
        TargetTimeoutPlayer llm = new TargetTimeoutPlayer("LLM seat");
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
            Assert.fail("BASE defect: 'No browser session' escaped chooseTarget into the"
                    + " auto-restore (and the ladder retried the dead seat"
                    + " " + stub.calls.get() + " times) instead of forfeiting: " + e);
            return;
        }

        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);
        Assert.assertEquals("a client-key seat with no browser session must not be retried",
                1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a dead browser connection must be recorded as a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the dead seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
    }

    /**
     * Case 4: the same dead-seat rule on the combat-declaration callback.
     * {@code selectBlockers} had no catch either, so a bridge timeout escaped
     * into the combat step's auto-restore. The fixture puts one attacker in
     * combat and one blocker on the LLM's battlefield, then calls the callback
     * directly (no game loop).
     */
    @Test
    public void midGameBlockerTimeoutForfeitsTheSeat() throws Exception {
        Game game = newGame();
        TargetTimeoutPlayer llm = new TargetTimeoutPlayer("LLM seat");
        llm.reconnect();
        FailingClient stub = new FailingClient(llm.getLLMConfig(),
                LLMTargetChoiceTerminalSeatTest::clientKeyTimeout);
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());

        Card attackerCard = lion(opponent);
        putPermanent(game, opponent, attackerCard);
        putPermanent(game, llm, lion(llm));

        // Combat's defender set is filled by the combat step; the focused fixture
        // registers the defending player directly, then joins the attack.
        java.lang.reflect.Field defenders = mage.game.combat.Combat.class
                .getDeclaredField("defenders");
        defenders.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Set<UUID> defenderIds = (java.util.Set<UUID>) defenders.get(game.getCombat());
        defenderIds.add(llm.getId());
        Assert.assertTrue("fixture precondition: the attacker joined combat",
                game.getCombat().addAttackerToCombat(attackerCard.getId(), llm.getId(), game));

        try {
            llm.selectBlockers(null, game, llm.getId());
        } catch (RuntimeException e) {
            Assert.fail("BASE defect: the client-key timeout escaped selectBlockers into"
                    + " the combat step's auto-restore instead of forfeiting the seat: " + e);
        }

        Assert.assertEquals("one client-key timeout is terminal — exactly ONE provider call",
                1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("a dead browser connection must be recorded as a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the timing-out seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
    }

    /**
     * An ordinary non-retryable provider status
     * (401) at a mid-game target callback is a seat that cannot answer, so it
     * forfeits with {@code LLM_FAILURE} like an exhausted empty-answer ladder.
     * This replaces the older "play-on owns provider failures" scope pin; the
     * priority path keeps its pass-priority behaviour.
     */
    @Test
    public void midGameNonRetryableProviderFailureForfeitsTheSeat() {
        Game game = newGame();
        TargetTimeoutPlayer llm = new TargetTimeoutPlayer("LLM seat");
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
            Assert.fail("a non-retryable provider failure at a mid-game target"
                    + " callback must forfeit the seat, not escape into the auto-restore: " + e);
            return;
        }

        Assert.assertFalse("no target was chosen — the seat forfeited instead", chosen);
        Assert.assertEquals("a terminal provider failure is not retried", 1, stub.calls.get());

        unwindConcede(game);

        Assert.assertEquals("the forfeit must be recorded as the seat's LLM failure",
                GameEndReason.LLM_FAILURE, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the failing seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
    }
}
