package org.mage.test.LLM;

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
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Client-key transport timeout policy.
 *
 * <p>The measured client-key shapes this pins:
 * <ul>
 *   <li>A client-key seat's in-game decision call threw
 *       {@code IOException("Browser LLM call timed out after 600s")} caused by
 *       {@link TimeoutException}. {@code LLMPlayer.isRetryable} fell through to
 *       "retryable", so the 5-attempt ladder burned 5 × 600 s + backoff
 *       (50 min 30 s measured) per decision, and the frozen seat then took the
 *       pass-priority fallback and was handed the next decision.</li>
 *   <li>The pre-game deck assessment was a single {@code client.chat} with no
 *       ladder. Its throw escaped the mulligan bootstrap into
 *       {@code endWithTechnicalWinner} (random technical winner at turn 1).</li>
 * </ul>
 *
 * <p>Policy pinned here:
 * <ol>
 *   <li>One client-key bridge timeout is TERMINAL: the ladder makes exactly one
 *       provider call, and {@code priority()} forfeits the seat through
 *       {@code concedeOnTerminalFailure} — end reason {@code seat_disconnected}
 *       (a dead browser connection is not a model failure), the opponent
 *       wins, no pass-priority continue.</li>
 *   <li>The deck assessment re-issues the SAME prompt exactly once on a
 *       client-key timeout (the retry reaches a browser that attached after
 *       dispatch); a success on attempt 2 keeps the plan and the game.</li>
 * </ol>
 *
 * <p>Offline and deterministic: both clients are stubs injected through the
 * player's protected {@code client} field; no bridge transport, no network.
 * Focused duel fixtures mirror {@code LLMYesNoFormatForfeitTest}.
 */
public class LLMClientKeyTimeoutPolicyTest {

    private static final int TIMEOUT_SECONDS = 600;

    /** The exact failure shape of {@code LLMClient.sendViaBridge}. */
    private static RuntimeException clientKeyTimeout() {
        return new RuntimeException("LLM API call failed: Browser LLM call timed out after "
                + TIMEOUT_SECONDS + "s",
                new IOException("Browser LLM call timed out after " + TIMEOUT_SECONDS
                        + "s (requestId=test-request)",
                        new TimeoutException(TIMEOUT_SECONDS + "s")));
    }

    /**
     * Client-key seat whose provider call always times out. Records every
     * provider call so the test can prove the ladder stopped after ONE attempt.
     */
    private static final class AlwaysTimingOutClient extends LLMClient {
        final AtomicInteger calls = new AtomicInteger();

        AlwaysTimingOutClient(LLMConfig config) {
            super(config);
        }

        private RuntimeException timeout() {
            calls.incrementAndGet();
            return clientKeyTimeout();
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            throw timeout();
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            throw timeout();
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            throw timeout();
        }
    }

    /** Mid-game client-key seat: priority() drives the REAL retry ladder. */
    private static final class PriorityTimeoutPlayer extends LLMPlayer {
        PriorityTimeoutPlayer(String name) {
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

        /**
         * Drive the real retry ladder exactly as the priority prompt does
         * (promptAndExecute -> chatAndRecord -> chatAndRecordWithRetry). The
         * action menu is irrelevant to this policy: the provider call throws
         * before any action is chosen.
         */
        @Override
        protected boolean promptAndExecute(Game game, boolean finalAttempt) {
            chatAndRecordWithRetry("=== PRIORITY ===\nTurn: 1 | Phase: Precombat Main",
                    "priority timeout probe", "priority", 1, "PRECOMBAT_MAIN");
            return true;
        }
    }

    /**
     * Deck-assessment client whose FIRST assessment call times out and whose
     * second returns a valid plan. The mulligan prompt (a later call through
     * the conversation channel) answers "keep".
     */
    private static final class AssessmentTimeoutOnceClient extends LLMClient {
        final AtomicInteger assessmentCalls = new AtomicInteger();
        final AtomicInteger mulliganCalls = new AtomicInteger();

        AssessmentTimeoutOnceClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chat(String systemPrompt, String userPrompt) {
            if (assessmentCalls.incrementAndGet() == 1) {
                throw clientKeyTimeout();
            }
            return new LLMResponse("assessment thinking",
                    "PLAN: hold removal for their threats; deploy lands first.");
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            mulliganCalls.incrementAndGet();
            return new LLMResponse("mulligan thinking", "keep");
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            mulliganCalls.incrementAndGet();
            return new LLMResponse("mulligan thinking", "keep");
        }
    }

    /** Pre-game client-key seat with the real mulligan bootstrap. */
    private static final class AssessmentPlayer extends LLMPlayer {
        AssessmentPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(TIMEOUT_SECONDS)
                    .deckAssessmentEnabled(true)
                    .verboseLogging(false)
                    .useClientKey(true);
        }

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

    /** Read the private pre-game assessment prompt (TestLLMPlayer's hook is test-package-local). */
    private static String cachedAssessmentPromptOf(LLMPlayer player) {
        try {
            java.lang.reflect.Field f =
                    LLMPlayer.class.getDeclaredField("cachedAssessmentPrompt");
            f.setAccessible(true);
            return (String) f.get(player);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot read cachedAssessmentPrompt", e);
        }
    }

    /**
     * Case 1: a client-key seat's priority decision times out once. The timeout
     * is terminal — one provider call, the seat forfeits, the opponent wins,
     * and the end reason is {@code seat_disconnected} (not a technical winner,
     * not the pass-priority play-on fallback, and not a model failure).
     */
    @Test
    public void clientKeyPriorityTimeoutForfeitsOnTheFirstTimeout() {
        Game game = newGame();
        PriorityTimeoutPlayer llm = new PriorityTimeoutPlayer("LLM seat");
        llm.reconnect();
        AlwaysTimingOutClient stub = new AlwaysTimingOutClient(llm.getLLMConfig());
        llm.injectClient(stub);
        addPlayer(game, llm);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, opponent);

        openPreGameWindow(game);
        // The priority loop has started: this is the in-game decision path.
        game.getState().setPriorityPlayerId(llm.getId());

        boolean handled = llm.priority(game);

        Assert.assertTrue("priority() must return a handled value after the forfeit", handled);
        Assert.assertEquals("one client-key timeout must be terminal — exactly ONE provider call",
                1, stub.calls.get());

        // The engine's ordinary concede unwind (same processing as a real game loop).
        ((GameImpl) game).checkConcede();
        ((GameImpl) game).checkIfGameIsOver();

        Assert.assertEquals("a dead browser connection must be recorded as a seat disconnect",
                GameEndReason.SEAT_DISCONNECTED, game.getState().getEndReason());
        Assert.assertNotEquals("the technical-winner path must not be taken",
                GameEndReason.TECHNICAL_ERROR, game.getState().getEndReason());
        Assert.assertTrue("the game ends", game.hasEnded());
        Assert.assertTrue("the timing-out seat loses", llm.hasLost());
        Assert.assertFalse("the opponent must not be marked lost", opponent.hasLost());
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
    }

    /**
     * Case 2: the deck assessment times out once, then returns a plan. Exactly
     * two assessment calls, the plan is kept, and the mulligan bootstrap does
     * not forfeit.
     */
    @Test
    public void deckAssessmentClientKeyTimeoutRetriesOnceAndKeepsThePlan() {
        Game game = newGame();
        AssessmentPlayer llm = new AssessmentPlayer("LLM seat");
        llm.reconnect();
        AssessmentTimeoutOnceClient stub = new AssessmentTimeoutOnceClient(llm.getLLMConfig());
        llm.injectClient(stub);
        addPlayer(game, llm);  // useDeck() builds the cached assessment prompt
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        Assert.assertNotNull("fixture precondition: the assessment prompt must be cached",
                cachedAssessmentPromptOf(llm));

        boolean mulligan = llm.chooseMulligan(game);  // runs ensureGamePlan() first

        Assert.assertFalse("the scripted keep must be honored", mulligan);
        Assert.assertEquals("a client-key assessment timeout is re-issued exactly once",
                2, stub.assessmentCalls.get());
        Assert.assertEquals("the retry must re-issue the assessment, not a different prompt",
                "PLAN: hold removal for their threats; deploy lands first.",
                llm.getGamePlan());
        Assert.assertEquals("the recovering assessment must reach exactly one mulligan call",
                1, stub.mulliganCalls.get());
        Assert.assertNull("no end reason may be recorded when the retry recovers",
                game.getState().getEndReason());
        Assert.assertFalse("the seat must not forfeit when the retry recovers", llm.hasLost());
    }
}
