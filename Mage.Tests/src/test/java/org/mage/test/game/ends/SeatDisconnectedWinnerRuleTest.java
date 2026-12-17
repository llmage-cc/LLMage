package org.mage.test.game.ends;

import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.FreeForAll;
import mage.game.Game;
import mage.game.GameImpl;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.interfaces.LLMBridgeRegistry;
import mage.interfaces.LLMPromptPayload;
import mage.interfaces.LLMSeatDisconnectedException;
import mage.player.llm.HttpStatusException;
import mage.players.Player;
import mage.players.StubPlayer;
import mage.server.game.GameController;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.ObjectStreamClass;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * When a game ends in ERROR because a seat lost its
 * connection, the OPPONENT of that seat is recorded as the winner. The seat
 * that lost its connection never wins such a game.
 *
 * <p>Before the fix {@code GameImpl.endWithTechnicalWinner} ranked every seat
 * still in game by life, then priority time left, then random — so a game
 * stopped by a dead client-key browser could award the win to the dead seat
 * itself (the review's finding 3), and the {@code seat_disconnected} reason
 * stamped afterwards then read as "that seat won, but its connection was
 * gone".
 *
 * <p>The rule, pinned by the brief:
 * <ul>
 *   <li>two seats: the winner is the other player, whatever the life totals;</li>
 *   <li>more seats: the disconnected seat is left out of the technical choice
 *       (life, then priority time, then random) among the remaining seats;</li>
 *   <li>nothing else changes: the reason stays {@code seat_disconnected}, and a
 *       game that ends for any other error keeps the old rule.</li>
 * </ul>
 *
 * <p>Offline and deterministic: real duel/four-seat game objects, no game loop,
 * no provider, no bridge network. The only registry use installs a stub
 * transport that refuses delivery, the shape a dead browser produces.
 */
public class SeatDisconnectedWinnerRuleTest {

    private static Deck forestDeck(UUID playerId) {
        Deck deck = new Deck();
        for (int i = 0; i < 40; i++) {
            deck.getCards().add(new Forest(playerId,
                    new CardSetInfo("Forest", "TEST", "1", Rarity.LAND)));
        }
        return deck;
    }

    private static Game newDuel() {
        Game game = new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
        GameOptions options = new GameOptions();
        options.testMode = true;
        options.skipInitShuffling = true;
        game.setGameOptions(options);
        return game;
    }

    private static Game newFourPlayerGame() {
        Game game = new FreeForAll(MultiplayerAttackOption.MULTIPLE, RangeOfInfluence.ALL,
                MulliganType.GAME_DEFAULT.getMulligan(0), 40, 7);
        GameOptions options = new GameOptions();
        options.testMode = true;
        options.skipInitShuffling = true;
        game.setGameOptions(options);
        return game;
    }

    private static void addPlayer(Game game, Player player, int life) {
        Deck deck = forestDeck(player.getId());
        game.loadCards(deck.getCards(), player.getId());
        game.addPlayer(player, deck);
        player.initLife(life);
    }

    private static String reason() {
        return "game thread error: java.util.concurrent.TimeoutException";
    }

    /**
     * Two seats, the dead seat far ahead on life: the connected opponent wins.
     * Without the exclusion the technical choice awards the win by life — to
     * the seat that lost its connection.
     */
    @Test
    public void twoPlayerGameAwardsTheConnectedOpponent() {
        Game game = newDuel();
        StubPlayer deadSeat = new StubPlayer("Dead seat", RangeOfInfluence.ONE);
        StubPlayer connected = new StubPlayer("Connected", RangeOfInfluence.ONE);
        addPlayer(game, deadSeat, 40);
        addPlayer(game, connected, 3);

        game.endWithTechnicalWinner(reason(), deadSeat.getId());

        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the connected opponent is the winner", connected.hasWon());
        Assert.assertFalse("the seat that lost its connection must never win",
                deadSeat.hasWon());
        Assert.assertTrue("the dead seat is the loser", deadSeat.hasLost());
        Assert.assertEquals("the engine's winner string names the opponent",
                "Player Connected is the winner", game.getWinner());
    }

    /**
     * Same rule when the dead seat is level on life: with two seats the
     * exclusion leaves exactly one candidate, so the result does not depend on
     * the random tie-break.
     */
    @Test
    public void twoPlayerGameAwardsTheConnectedOpponentAtEqualLife() {
        Game game = newDuel();
        StubPlayer deadSeat = new StubPlayer("Dead seat", RangeOfInfluence.ONE);
        StubPlayer connected = new StubPlayer("Connected", RangeOfInfluence.ONE);
        addPlayer(game, deadSeat, 20);
        addPlayer(game, connected, 20);

        game.endWithTechnicalWinner(reason(), deadSeat.getId());

        Assert.assertTrue("the connected opponent wins the tie", connected.hasWon());
        Assert.assertFalse("the dead seat is not the random fallback", deadSeat.hasWon());
    }

    /**
     * Four seats: the dead seat has the highest life and would win the old life
     * choice; it is left out, so the best of the REMAINING seats wins.
     */
    @Test
    public void fourPlayerGameLeavesTheDisconnectedSeatOutOfTheLifeChoice() {
        Game game = newFourPlayerGame();
        StubPlayer deadSeat = new StubPlayer("Dead seat", RangeOfInfluence.ALL);
        StubPlayer first = new StubPlayer("First", RangeOfInfluence.ALL);
        StubPlayer second = new StubPlayer("Second", RangeOfInfluence.ALL);
        StubPlayer third = new StubPlayer("Third", RangeOfInfluence.ALL);
        addPlayer(game, deadSeat, 40);
        addPlayer(game, first, 20);
        addPlayer(game, second, 10);
        addPlayer(game, third, 5);

        game.endWithTechnicalWinner(reason(), deadSeat.getId());

        Assert.assertTrue("the highest-life remaining seat wins", first.hasWon());
        Assert.assertFalse("the highest-life disconnected seat must not win",
                deadSeat.hasWon());
        Assert.assertTrue("every other remaining seat lost", second.hasLost());
        Assert.assertTrue("every other remaining seat lost", third.hasLost());
        Assert.assertEquals("the winner string names the remaining seat",
                "Player First is the winner", game.getWinner());
    }

    /**
     * Four seats, the dead seat TIED with the top remaining seat: the choice
     * must not fall back onto the dead seat through the random tie-break, so it
     * is still left out and the other seat at that life wins.
     */
    @Test
    public void fourPlayerGameLeavesTheDisconnectedSeatOutWhenItTiesTheTopLife() {
        Game game = newFourPlayerGame();
        StubPlayer deadSeat = new StubPlayer("Dead seat", RangeOfInfluence.ALL);
        StubPlayer first = new StubPlayer("First", RangeOfInfluence.ALL);
        StubPlayer second = new StubPlayer("Second", RangeOfInfluence.ALL);
        StubPlayer third = new StubPlayer("Third", RangeOfInfluence.ALL);
        addPlayer(game, deadSeat, 20);
        addPlayer(game, first, 11);
        addPlayer(game, second, 11);
        addPlayer(game, third, 5);

        game.endWithTechnicalWinner(reason(), deadSeat.getId());

        Assert.assertFalse("the dead seat is not in the tie-break",
                deadSeat.hasWon());
        Assert.assertTrue("a remaining seat wins", first.hasWon() ^ second.hasWon());
    }

    /**
     * Scope guard: when the error names no seat (any other critical error), the
     * technical choice keeps today's rule — life first, then priority time,
     * then random. Here the leading seat must still win.
     */
    @Test
    public void errorWithoutASeatKeepsTheOldTechnicalChoice() {
        Game game = newDuel();
        StubPlayer leader = new StubPlayer("Leader", RangeOfInfluence.ONE);
        StubPlayer other = new StubPlayer("Other", RangeOfInfluence.ONE);
        addPlayer(game, leader, 40);
        addPlayer(game, other, 3);

        game.endWithTechnicalWinner("game thread error: card bug");

        Assert.assertTrue("the life leader still wins an ordinary technical error",
                leader.hasWon());
        Assert.assertFalse("the other seat lost", other.hasWon());
    }

    /**
     * The production shapes: the bridge's timeout wraps the seat id, and the
     * "no browser session" delivery failure IS the seat failure. Both must name
     * the seat and classify as a connection loss.
     */
    @Test
    public void bothTransportShapesNameTheSeat() {
        UUID timeoutSeat = UUID.randomUUID();
        String message = "Browser LLM call timed out after 600s (requestId=test-request)";
        Throwable timeout = new RuntimeException("LLM API call failed: " + message,
                new IOException(message,
                        new LLMSeatDisconnectedException(timeoutSeat, message,
                                new TimeoutException("600s"))));

        Assert.assertEquals("a bridge timeout names the dead seat",
                timeoutSeat, GameController.disconnectedSeatOf(timeout));
        Assert.assertTrue("a bridge timeout is still a seat connection loss",
                GameController.isClientKeySeatConnectionLoss(timeout));

        UUID missingSeat = UUID.randomUUID();
        String missing = "No browser session for LLM seat LLM seat (seatId=" + missingSeat
                + ") — the browser that configured this seat must stay connected.";
        Throwable missingSession = new RuntimeException(
                "LLM API call failed: LLM bridge unavailable: " + missing,
                new IOException("LLM bridge unavailable: " + missing,
                        new LLMSeatDisconnectedException(missingSeat, missing)));

        Assert.assertEquals("a missing browser session names the dead seat",
                missingSeat, GameController.disconnectedSeatOf(missingSession));
        Assert.assertTrue("a missing browser session is still a seat connection loss",
                GameController.isClientKeySeatConnectionLoss(missingSession));
    }

    /**
     * A critical error that is not a lost connection names no seat, so the old
     * technical rule applies. A legacy timeout-only chain (no typed seat) still
     * classifies as a seat disconnect for the end REASON, but cannot name a
     * winner: production producers always carry the seat now.
     */
    @Test
    public void nonSeatErrorsNameNoSeat() {
        Throwable provider = new RuntimeException("LLM API call failed: missing authorization",
                new HttpStatusException(401, "missing authorization", null));
        Assert.assertNull("a provider failure names no seat",
                GameController.disconnectedSeatOf(provider));
        Assert.assertNull("an ordinary engine error names no seat",
                GameController.disconnectedSeatOf(
                        new IllegalStateException("card bug in resolution")));
        Assert.assertNull("a null error names no seat",
                GameController.disconnectedSeatOf(null));

        Throwable legacy = new RuntimeException("LLM API call failed: Browser LLM call timed out",
                new IOException("Browser LLM call timed out after 600s",
                        new TimeoutException("600s")));
        Assert.assertNull("a chain without the seat cannot name one",
                GameController.disconnectedSeatOf(legacy));
        Assert.assertTrue("but it still records the seat_disconnected REASON",
                GameController.isClientKeySeatConnectionLoss(legacy));
    }

    /**
     * Real registry code, stub transport: a delivery with no browser session
     * must raise the typed seat failure with the payload's seat — that is what
     * lets the critical-error path name the opponent. The operator-facing
     * message is unchanged.
     */
    @Test
    public void registryNamesTheSeatWhenDeliveryHasNoBrowserSession() throws Exception {
        UUID seatId = UUID.randomUUID();
        LLMBridgeRegistry.setTransport(payload -> false);
        LLMPromptPayload payload = new LLMPromptPayload(UUID.randomUUID(), seatId,
                UUID.randomUUID(), "LLM seat", "{}",
                "https://x.example/v1/chat/completions", false, 5, "k-1");
        try {
            LLMBridgeRegistry.request(payload);
            Assert.fail("a delivery with no browser session must not return a decision");
        } catch (IllegalStateException e) {
            Assert.assertTrue("the transport failure must carry the seat",
                    e instanceof LLMSeatDisconnectedException);
            Assert.assertEquals("the seat is the payload's seat", seatId,
                    ((LLMSeatDisconnectedException) e).getSeatId());
            Assert.assertTrue("the operator message is unchanged: " + e.getMessage(),
                    e.getMessage().contains("No browser session for LLM seat LLM seat (seatId="
                            + seatId + ")"));
            Assert.assertEquals("the critical-error path names the same seat",
                    seatId, GameController.disconnectedSeatOf(e));
            Assert.assertTrue("and classifies as a seat connection loss",
                    GameController.isClientKeySeatConnectionLoss(e));
        }
    }

    @After
    public void clearTransport() {
        LLMBridgeRegistry.clearTransport();
    }

    /**
     * No change to the shape of a class that Java serialises: the winner rule
     * is a method addition, and GameImpl keeps its pinned serialVersionUID so
     * existing .game saves still deserialize.
     */
    @Test
    public void gameImplSerializedShapeIsUnchanged() {
        Assert.assertEquals("GameImpl must keep its pinned serialVersionUID",
                1099330870954029593L,
                ObjectStreamClass.lookup(GameImpl.class).getSerialVersionUID());
    }
}
