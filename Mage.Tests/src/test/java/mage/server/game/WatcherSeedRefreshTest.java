package mage.server.game;

import mage.cards.decks.Deck;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.GameException;
import mage.game.match.MatchPlayer;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMPlayer;
import mage.players.LLMPlayerConfig;
import mage.view.GameView;
import mage.view.PermanentView;
import mage.view.PlayerView;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

import java.io.FileNotFoundException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Regression: a spectator joining mid-game must see the current board, not a
 * stale turn-0 view.
 * <p>
 * {@code GameController.watch()} seeds a new watcher from
 * {@code defaultGameViews[WATCHER_SESSION_FAKE_PLAYER_ID]}. That entry used to be filled once in
 * {@code startGame()} with a pre-game view (empty battlefield), so a mid-game spectator got a
 * stale {@code GAME_INIT} and painted nothing until the next state change.
 * {@code GameController.updateGame()} now refreshes the seed on the game thread before the
 * watcher fan-out. A live server stack (UserManager, sessions, WS clients) is required to drive
 * {@code watch()} itself, so this test drives the same refresh entry point on a real game; the
 * watch-GAME_INIT leg stays a live-server check.
 */
public class WatcherSeedRefreshTest extends CardTestPlayerBase {

    /** What GameController.startGame seeds: the shared watcher view taken before the game runs. */
    private GameView startOfGameSeed;

    @Override
    protected Game createNewGameAndPlayers() throws GameException, FileNotFoundException {
        Game game = super.createNewGameAndPlayers();
        this.startOfGameSeed = GameSessionWatcher.generateDefaultGameViewForWatcher(
                game, currentMatch.getOptions().isLlmChatPublic());
        return game;
    }

    @Test
    public void test_watcherSeedRefreshedToLiveState() throws Exception {
        addCard(Zone.HAND, playerA, "Forest", 1);
        playLand(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Forest");

        setStrictChooseMode(true);
        setStopAt(3, PhaseStep.END_TURN);
        execute();

        Assert.assertNotNull(startOfGameSeed);
        Assert.assertEquals("the startGame seed is the pre-game snapshot", 1, startOfGameSeed.getTurn());
        Assert.assertTrue("the startGame seed has an empty battlefield, was " + battlefieldNames(startOfGameSeed),
                battlefieldNames(startOfGameSeed).isEmpty());

        ConcurrentMap<UUID, GameView> defaultGameViews = new ConcurrentHashMap<>();
        defaultGameViews.put(GameController.WATCHER_SESSION_FAKE_PLAYER_ID, startOfGameSeed);

        Assert.assertTrue("a game-thread call must refresh the watcher seed",
                GameController.refreshWatcherDefaultGameView(defaultGameViews, currentGame,
                        currentMatch.getOptions().isLlmChatPublic()));

        GameView seed = defaultGameViews.get(GameController.WATCHER_SESSION_FAKE_PLAYER_ID);
        Assert.assertNotNull(seed);
        Assert.assertEquals("the seed must be the live state, not the cached start-of-game view",
                currentGame.getState().getTurnNum(), seed.getTurn());
        Assert.assertTrue("the refreshed seed must be mid-game, was turn " + seed.getTurn(),
                seed.getTurn() > startOfGameSeed.getTurn());
        Assert.assertTrue("the refreshed seed must contain the land played on turn 1, battlefield was "
                        + battlefieldNames(seed),
                battlefieldNames(seed).contains("Forest"));

        // mirror watch(): the new session is seeded with this view and its first GAME_INIT view is
        // built by a non-game thread, which must return the seed instead of rebuilding
        GameSessionWatcher watcher = new GameSessionWatcher(null, UUID.randomUUID(), currentGame, false);
        watcher.startWithGameView(seed);
        final GameView[] firstView = new GameView[1];
        Thread watchThread = new Thread(() -> firstView[0] = watcher.getGameView(), "watcher-seed-test-watch-thread");
        watchThread.start();
        watchThread.join();

        Assert.assertNotNull("a seeded watcher must get a first view off the game thread", firstView[0]);
        Assert.assertEquals("a mid-game watcher's first view must not be the start-of-game state",
                seed.getTurn(), firstView[0].getTurn());
        Assert.assertTrue("a mid-game watcher's first view must contain the live battlefield, was "
                        + battlefieldNames(firstView[0]),
                battlefieldNames(firstView[0]).contains("Forest"));
    }

    /**
     * The first view a spectator receives is the shared watcher seed, built by
     * {@link GameSessionWatcher#generateDefaultGameViewForWatcher(Game, boolean)} and refreshed by
     * {@link GameController#refreshWatcherDefaultGameView(java.util.concurrent.ConcurrentMap, Game, boolean)}.
     * Before the fix that seed carried neither the match's public-chat flag nor the LLM
     * transcript data, so a new spectator's transcript tab stayed missing until the first
     * real GAME_UPDATE rebuilt the view on the game thread.
     */
    @Test
    public void test_watcherSeedCarriesPublicChatFlagAndTranscript() throws Exception {
        addCard(Zone.HAND, playerA, "Forest", 1);
        playLand(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Forest");

        setStrictChooseMode(true);
        setStopAt(2, PhaseStep.END_TURN);
        execute();

        // A real LLM seat: the watcher's reflection check matches the runtime class
        // mage.player.llm.LLMPlayer exactly, so a TestLLMPlayer would not be seen. Client-key
        // construction mode keeps LLMPlayer.init() off the network (no thinking probe, no
        // context-window fetch), and the seeded failure message stands in for the turn a real
        // priority prompt would have recorded in the conversation history.
        LLMPlayerConfig pending = new LLMPlayerConfig();
        pending.setModel("watcher-seed-test-model");
        pending.setApiEndpoint("http://127.0.0.1:9/v1/chat/completions");
        pending.setUseClientKey(true);
        pending.setClientKeyTag("watcher-seed-test");
        pending.setModelContextWindow(8192);
        LLMPlayerConfig.setPendingPlayerConfig(pending);
        LLMPlayer llmSeat = new LLMPlayer("LLMSeat", RangeOfInfluence.ONE, 0);

        Deck deck = new Deck();
        currentGame.addPlayer(llmSeat, deck);   // useDeck() resets the conversation
        llmSeat.setMatchPlayer(new MatchPlayer(llmSeat, deck, currentMatch));

        // Seed the conversation AFTER useDeck (which calls client.resetConversation): one
        // recorded prompt turn, the same way the post-game tests seed a live history.
        java.lang.reflect.Field clientField = LLMPlayer.class.getDeclaredField("client");
        clientField.setAccessible(true);
        ((LLMClient) clientField.get(llmSeat))
                .addFailureMessage("seeded priority prompt: the LLM seat has answered once");
        Assert.assertNotNull("fixture: the LLM seat must expose transcript data",
                llmSeat.getLLMDebugData());

        ConcurrentMap<UUID, GameView> defaultGameViews = new ConcurrentHashMap<>();
        Assert.assertTrue("a game-thread call must refresh the watcher seed",
                GameController.refreshWatcherDefaultGameView(defaultGameViews, currentGame, true));

        GameView seed = defaultGameViews.get(GameController.WATCHER_SESSION_FAKE_PLAYER_ID);
        Assert.assertNotNull(seed);
        Assert.assertTrue("the watcher seed must carry the match's public-chat flag",
                seed.isLlmChatPublic());
        Assert.assertNotNull("the watcher seed must carry the LLM transcript data",
                seed.getLLMDebug());
        Assert.assertEquals("one LLM seat must contribute one transcript view",
                1, seed.getLLMDebug().size());
        Assert.assertEquals("the transcript view must belong to the LLM seat",
                "LLMSeat", seed.getLLMDebug().get(0).playerName);

        // The first view a new spectator receives: GAME_INIT returns the seeded view from
        // the network thread without rebuilding it (mirrors watch()).
        GameSessionWatcher watcher = new GameSessionWatcher(null, UUID.randomUUID(), currentGame, false, true);
        watcher.startWithGameView(seed);
        final GameView[] firstView = new GameView[1];
        Thread watchThread = new Thread(() -> firstView[0] = watcher.getGameView(),
                "watcher-seed-test-first-view");
        watchThread.start();
        watchThread.join();

        Assert.assertNotNull("a seeded watcher must get a first view off the game thread",
                firstView[0]);
        Assert.assertTrue("the first spectator view must carry the public-chat flag",
                firstView[0].isLlmChatPublic());
        Assert.assertNotNull("the first spectator view must carry the LLM transcript data",
                firstView[0].getLLMDebug());
    }

    @Test
    public void test_watcherSeedRefreshSkippedOffGameThread() throws Exception {
        // currentGame exists from @Before; no game loop needed for the guard check
        ConcurrentMap<UUID, GameView> defaultGameViews = new ConcurrentHashMap<>();
        final boolean[] refreshed = new boolean[1];
        Thread notGameThread = new Thread(
                () -> refreshed[0] = GameController.refreshWatcherDefaultGameView(
                        defaultGameViews, currentGame, false),
                "watcher-seed-test-non-game-thread");
        notGameThread.start();
        notGameThread.join();

        Assert.assertFalse("an off-game-thread call must not build a GameView", refreshed[0]);
        Assert.assertTrue("an off-game-thread call must leave the seed untouched", defaultGameViews.isEmpty());
    }

    private static Set<String> battlefieldNames(GameView view) {
        Set<String> names = new HashSet<>();
        for (PlayerView player : view.getPlayers()) {
            for (PermanentView permanent : player.getBattlefield().values()) {
                names.add(permanent.getName());
            }
        }
        return names;
    }
}
