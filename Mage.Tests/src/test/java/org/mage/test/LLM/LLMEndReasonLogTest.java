package org.mage.test.LLM;

import mage.collectors.DataCollector;
import mage.collectors.DataCollectorServices;
import mage.collectors.services.LLMGameLogCollector;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.server.game.GameController;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The recorded {@link GameEndReason} must be
 * visible where a reader decides what happened.
 *
 * <p>Before this pin the game log carried only "&lt;name&gt; has won/lost the
 * game" and the post-game prompt carried only {@code Result:} plus life
 * totals, so a concede / provider failure / technical award was
 * indistinguishable from a played-out result (evidence:
 * the postgame concede/forfeit analysis).
 *
 * <p>Two surfaces are pinned:
 * <ol>
 *   <li>the core game log line written at {@code GameController.endGame}
 *       ({@code Game ended: <winner> — reason: <endReason>}), and</li>
 *   <li>the LLM post-game prompt ({@code End reason: <reason>} next to
 *       {@code Result:}, plus the terminal line at the end of the
 *       {@code === COMPLETE GAME LOG ===} section).</li>
 * </ol>
 *
 * <p>No network: the post-game call is captured by a stub client. The fixture
 * follows {@code LLMPostGameEmptyAnswerRetryTest} (seed a game-end-sized log
 * because {@code generatePostGameSummary} skips instant concessions).
 */
public class LLMEndReasonLogTest extends CardTestPlayerBaseLLM {

    /** The user prompt of the LAST post-game chat call, for assertions. */
    private static final AtomicReference<String> lastPostGamePrompt = new AtomicReference<>();

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("stub-model")
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new PromptCapturingStubClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /** Records the post-game user prompt; gameplay decisions are stubbed. */
    static class PromptCapturingStubClient extends LLMClient {

        PromptCapturingStubClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return new LLMResponse("stub", "0");
        }

        @Override
        public LLMResponse chat(String systemPrompt, String userPrompt) {
            lastPostGamePrompt.set(userPrompt);
            return new LLMResponse(null, "Reflection: the end reason is now in the log.");
        }
    }

    // ------------------------------------------------------------------
    // LLM post-game prompt
    // ------------------------------------------------------------------

    @Test
    public void postGamePromptCarriesRecordedEndReason() {
        lastPostGamePrompt.set(null);
        Game game = currentGame;
        seedGameLog(game, 20);
        seedStartedGameState(game);
        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        game.getState().setEndReason(GameEndReason.LLM_FAILURE);

        llm.lostForced(game);

        Assert.assertTrue("the async reflection must complete",
                llm.awaitPostGameReflectionForTest(15000));
        String prompt = lastPostGamePrompt.get();
        Assert.assertNotNull("the post-game prompt must be sent", prompt);
        Assert.assertTrue("Result line must be followed by the end reason: " + prompt,
                prompt.contains("End reason: llm_failure"));
        Assert.assertTrue("the COMPLETE GAME LOG section must exist", prompt.contains("=== COMPLETE GAME LOG ==="));

        int logStart = prompt.indexOf("=== COMPLETE GAME LOG ===");
        int terminalLine = prompt.indexOf("Game ended: ", logStart);
        Assert.assertTrue("the terminal line must sit inside the log section: " + prompt,
                terminalLine > logStart);
        Assert.assertTrue("the terminal line must carry the recorded reason: " + prompt,
                prompt.substring(terminalLine).contains("— reason: llm_failure"));
    }

    @Test
    public void nullRecordedReasonRendersUnknownInPrompt() {
        lastPostGamePrompt.set(null);
        Game game = currentGame;
        seedGameLog(game, 20);
        seedStartedGameState(game);
        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        game.getState().setEndReason(null);

        llm.lostForced(game);

        Assert.assertTrue("the async reflection must complete",
                llm.awaitPostGameReflectionForTest(15000));
        String prompt = lastPostGamePrompt.get();
        Assert.assertNotNull("the post-game prompt must be sent", prompt);
        Assert.assertTrue("a missing reason must render as the absence default: " + prompt,
                prompt.contains("End reason: " + GameEndReason.UNKNOWN));
        Assert.assertFalse("the prompt must never print a null reason: " + prompt,
                prompt.contains("End reason: null"));
    }

    // ------------------------------------------------------------------
    // Core game log
    // ------------------------------------------------------------------

    @Test
    public void endGameHelperWritesReasonLineToGameLog() {
        boolean collectorInstalled = ensureGameLogCollectorActive();
        try {
            Game game = currentGame;
            game.getState().setGameLogEnabled(true);
            game.getState().setEndReason(GameEndReason.TECHNICAL_ERROR);

            GameController.appendGameEndReasonToLog(game, "Player PlayerA is the winner");

            List<String> log = game.getState().getGameLog();
            Assert.assertFalse("the game log must receive the terminal line", log.isEmpty());
            String last = log.get(log.size() - 1);
            Assert.assertTrue("terminal line must name the winner and the reason: " + last,
                    last.endsWith("Game ended: Player PlayerA is the winner — reason: technical_error"));
        } finally {
            releaseGameLogCollector(collectorInstalled);
        }
    }

    @Test
    public void endGameHelperUsesUnknownWhenNothingWasRecorded() {
        boolean collectorInstalled = ensureGameLogCollectorActive();
        try {
            Game game = currentGame;
            game.getState().setGameLogEnabled(true);
            game.getState().setEndReason(null);

            GameController.appendGameEndReasonToLog(game, "Player PlayerA is the winner");

            List<String> log = game.getState().getGameLog();
            Assert.assertFalse("the game log must receive the terminal line", log.isEmpty());
            String last = log.get(log.size() - 1);
            Assert.assertTrue("a null reason must be logged as unknown, never omitted: " + last,
                    last.endsWith("Game ended: Player PlayerA is the winner — reason: unknown"));
        } finally {
            releaseGameLogCollector(collectorInstalled);
        }
    }

    /**
     * Fixture, not product code: {@link DataCollectorServices#init} returns
     * immediately when the singleton already exists, and the singleton is created
     * by the first {@code getInstance()} call anywhere in the JVM. The prompt tests
     * above drive the post-game path, which touches the service before this class
     * ever calls {@code init}, so {@code activeServices} stays empty and every
     * {@code onGameLog} write is dropped. Production calls {@code init} on server
     * start, before any game exists, so the collector is always registered there.
     * <p>
     * Install the LLM collector explicitly for the duration of the core-log tests
     * and remove it again, so the assertion exercises the helper's wiring rather
     * than the collector bootstrap order, and no later test class inherits the
     * change.
     *
     * @return true when this call added the collector and it must be removed again
     */
    @SuppressWarnings("unchecked")
    private static boolean ensureGameLogCollectorActive() {
        DataCollectorServices.init(true, false);
        try {
            Field field = DataCollectorServices.class.getDeclaredField("activeServices");
            field.setAccessible(true);
            Set<DataCollector> active =
                    (Set<DataCollector>) field.get(DataCollectorServices.getInstance());
            if (active.stream().anyMatch(c -> c instanceof LLMGameLogCollector)) {
                return false;
            }
            active.add(new LLMGameLogCollector());
            return true;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "fixture: cannot inspect DataCollectorServices.activeServices", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void releaseGameLogCollector(boolean installedByUs) {
        if (!installedByUs) {
            return;
        }
        try {
            Field field = DataCollectorServices.class.getDeclaredField("activeServices");
            field.setAccessible(true);
            Set<DataCollector> active =
                    (Set<DataCollector>) field.get(DataCollectorServices.getInstance());
            active.removeIf(c -> c instanceof LLMGameLogCollector);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "fixture: cannot inspect DataCollectorServices.activeServices", e);
        }
    }

    // ------------------------------------------------------------------
    // Helpers (same fixture shape as LLMPostGameEmptyAnswerRetryTest)
    // ------------------------------------------------------------------

    /** {@code generatePostGameSummary} skips {@code turnNum <= 1 && log < 10}. */
    private static void seedGameLog(Game game, int entries) {
        game.getState().setGameLogEnabled(true);
        for (int i = 0; i < entries; i++) {
            game.getState().addGameLog("[test] seeded game event " + i);
        }
    }

    /** Mark the fixture as a STARTED game so getOpponents() works in the end cascade. */
    private static void seedStartedGameState(Game game) {
        for (mage.players.Player p : game.getPlayers().values()) {
            p.updateRange(game);
        }
    }
}
