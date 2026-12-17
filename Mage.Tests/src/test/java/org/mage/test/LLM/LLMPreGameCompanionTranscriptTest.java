package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.basiclands.Plains;
import mage.cards.decks.Deck;
import mage.cards.j.JeganthaTheWellspring;
import mage.constants.MultiplayerAttackOption;
import mage.constants.Outcome;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.match.MatchOptions;
import mage.game.mulligan.MulliganType;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Pins the transcript ordering contract of the pre-game companion question.
 *
 * <p>The companion question is asked from {@code GameImpl.init()}, i.e. before
 * the priority loop. {@code writeTranscript} fails fast while no writer is open
 * ("writeTranscript called before initTranscript"); the writer is opened by
 * {@code initTranscript}, called from {@code LLMPlayer.useDeck()} when the seat
 * is bound to the game, and is closed by the engine's game-end path.
 *
 * <p>Pre-fix failure mode (measured in a client-key Bo3 tournament, games 2+):
 * the first seat's companion question aborts terminally, its concede ends the
 * game, and the game-end path closes the transcripts of BOTH seats. The second
 * seat's companion question — still part of the same {@code GameImpl.init()}
 * loop — then writes to a closed transcript, burns the 5-attempt ladder on
 * "Failed to write transcript: writeTranscript called before initTranscript",
 * concedes in turn, and turns the game into a 1-turn draw. The match then
 * replays and draws again, so it can never progress.
 *
 * <p>Fixture: the tournament sub-table shape — each seat gets a fresh
 * {@code LLMPlayer} (fresh {@code LLMClient}, no writer) bound to the game by
 * {@code MatchImpl.initGame} (the copied-seat path), the decks carry a legal
 * companion in the sideboard, and the pre-game window is opened exactly as
 * {@code GameImpl.init} does it ({@code beginTurn} per seat). No network: the
 * seats' clients are stubs; the second seat's provider call is answered from
 * the stub so only the real transcript write can fail.
 */
public class LLMPreGameCompanionTranscriptTest {

    /** The exhausted-ladder signature the pre-game funnel classifies as terminal. */
    private static final String TERMINAL_FAILURE =
            "LLM call failed after 5 attempts. Last error: HTTP 400 unknown field 'thinking'";

    private static final String COMPANION_QUESTION = "Use Jegantha, the Wellspring as your companion?";

    /** Minimal OpenAI-compatible completion; the stub never leaves the JVM. */
    private static final String CANNED_RESPONSE =
            "{\"id\":\"stub\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"stub-model\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"yes\"},"
            + "\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";

    /** Provider stub: returns a valid yes/no answer without touching the network. */
    private static final class StubClient extends LLMClient {
        StubClient(LLMConfig config) {
            super(config);
        }

        @Override
        protected String sendRequest(String requestBody) {
            return CANNED_RESPONSE;
        }
    }

    /**
     * Seat whose provider call is dead: throws the exhausted-ladder shape the
     * pre-game guard turns into a forfeit. Overriding the ladder keeps the
     * fixture fast — the production seat spends 5 attempts (~30 s) here.
     */
    private static final class DeadSeat extends TestLLMPlayer {
        DeadSeat(String name, Path transcriptDir) {
            super(name, RangeOfInfluence.ALL, 0);
            configure(this, transcriptDir);
        }

        @Override
        protected LLMResponse chatAndRecordWithRetry(String prompt, String compactSummary,
                                                     String promptType, Integer turn,
                                                     String phaseStep) {
            throw new RuntimeException(TERMINAL_FAILURE);
        }
    }

    /** Live seat: real transcript path, provider call answered by {@link StubClient}. */
    private static final class LiveSeat extends TestLLMPlayer {
        LiveSeat(String name, Path transcriptDir) {
            super(name, RangeOfInfluence.ALL, 0);
            configure(this, transcriptDir);
        }
    }

    private static void configure(TestLLMPlayer player, Path transcriptDir) {
        player.getLLMConfig()
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .model("stub-model")
                .transcriptDir(transcriptDir.toString())
                .temperature(0.0)
                .timeoutSeconds(1)
                .streamingEnabled(false)
                .deckAssessmentEnabled(false)
                .verboseLogging(false);
        player.injectTestClient(new StubClient(player.getLLMConfig()));
    }

    /** The tournament sub-table shape: a fresh copy of the seat, bound per game. */
    private static Deck companionDeck(UUID ownerId) {
        Deck deck = new Deck();
        for (int i = 0; i < 60; i++) {
            deck.getCards().add(new Plains(ownerId,
                    new CardSetInfo("Plains", "TEST", "1", Rarity.LAND)));
        }
        Card jegantha = new JeganthaTheWellspring(ownerId,
                new CardSetInfo("Jegantha, the Wellspring", "IKO", "226", Rarity.MYTHIC));
        deck.getSideboard().add(jegantha);
        return deck;
    }

    /** Minimal concrete match: only the abstract methods this fixture never touches. */
    private static final class TestMatch extends mage.game.match.MatchImpl {
        TestMatch(MatchOptions options) {
            super(options);
        }

        /** The real per-game binding: player.init + game.addPlayer (→ useDeck). */
        void bindGame(Game game) throws mage.game.GameException {
            initGame(game);
        }

        @Override
        public mage.game.GameInfo createGameInfo(Game game) {
            return null;
        }

        @Override
        public java.util.List<mage.game.GameInfo> getGamesInfo() {
            return java.util.Collections.emptyList();
        }

        @Override
        public void startGame() {
        }

        @Override
        public mage.game.result.ResultProtos.MatchProto toProto() {
            return null;
        }
    }

    private static TwoPlayerDuel newGame() {
        TwoPlayerDuel game = new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ALL,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
        GameOptions options = new GameOptions();
        options.testMode = true;
        options.skipInitShuffling = true;
        game.setGameOptions(options);
        return game;
    }

    /**
     * GameImpl.init's pre-game window: {@code beginTurn} per seat fills the
     * range data the concede unwind reads (same fixture as
     * LLMPreGameYesNoFailureTest).
     */
    private static void openPreGameWindow(Game game) {
        for (mage.players.Player player : game.getPlayers().values()) {
            player.beginTurn(game);
        }
    }

    private static List<Path> transcriptsFor(Path dir, UUID gameId) throws IOException {
        String shortId = gameId.toString().substring(gameId.toString().length() - 8);
        Path gameDir = dir.resolve("game_" + shortId);
        if (!Files.isDirectory(gameDir)) {
            return java.util.Collections.emptyList();
        }
        try (Stream<Path> files = Files.list(gameDir)) {
            return files.collect(Collectors.toList());
        }
    }

    /**
     * Bo3 game 2+ with companions on both seats: the first seat's pre-game
     * question dies, and the second seat's question must still be answered on an
     * OPEN transcript — not turned into a second concede and a draw.
     */
    @Test
    public void companionQuestionAfterPreGameAbortKeepsAWriter() throws Exception {
        Path transcriptDir = Files.createTempDirectory("llm-companion-transcript");

        MatchOptions options = new MatchOptions("companion-game2", "Two Player Duel", false);
        options.setWinsNeeded(2);
        TestMatch match = new TestMatch(options);
        match.startMatch();

        DeadSeat seatA = new DeadSeat("LLM Seat A", transcriptDir);
        LiveSeat seatB = new LiveSeat("LLM Seat B", transcriptDir);
        match.addPlayer(seatA, companionDeck(seatA.getId()));
        match.addPlayer(seatB, companionDeck(seatB.getId()));

        TwoPlayerDuel game = newGame();
        // Game 2's binding: the sub-table hands fresh seats to the new game, and
        // useDeck opens each seat's transcript for it.
        match.bindGame(game);
        Assert.assertEquals("both seats must be bound to the game", 2, game.getPlayers().size());
        openPreGameWindow(game);

        Assert.assertTrue("fixture precondition: the companion question is pre-game",
                game.getState().getPriorityPlayerId() == null);
        Assert.assertTrue("fixture precondition: the question runs for the first seat",
                game.getPlayers().values().stream().anyMatch(p -> p.getId().equals(seatA.getId())));

        // Seat A's provider is dead: the pre-game funnel forfeits and the game ends.
        boolean seatAAnswer = seatA.chooseUse(Outcome.Benefit, COMPANION_QUESTION, null, game);
        Assert.assertFalse("a terminal pre-game failure returns the benign decline", seatAAnswer);
        Assert.assertTrue("the first seat's terminal failure must end the game", game.hasEnded());
        Assert.assertTrue("the first seat loses", seatA.hasLost());

        // The engine's game-end path has now closed both seats' transcripts. Seat B's
        // question is still asked by the same GameImpl.init loop and must not throw
        // "writeTranscript called before initTranscript".
        boolean seatBAnswer = seatB.chooseUse(Outcome.Benefit, COMPANION_QUESTION, null, game);

        Assert.assertTrue("the second seat must answer on a live transcript, not forfeit", seatBAnswer);
        Assert.assertTrue("the remaining seat wins — no second concede", seatB.hasWon());
        Assert.assertFalse("the second seat must not be dragged into the draw", seatB.hasLost());
        // Two losing seats is exactly the state GameImpl.findWinnersAndLosers() turns
        // into "Game is a draw" (winnerId null) at the end of play — the 1-turn draw
        // that made the match replay forever. Post-fix only the dead seat loses.
        long losers = game.getPlayers().values().stream()
                .filter(mage.players.Player::hasLost).count();
        Assert.assertEquals("exactly one seat may lose the pre-game abort", 1, losers);

        List<Path> transcripts = transcriptsFor(transcriptDir, game.getId());
        Assert.assertFalse("the second seat's companion answer must reach a transcript file",
                transcripts.isEmpty());
        boolean wroteExchange = transcripts.stream().anyMatch(p -> {
            try {
                String body = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                return body.contains("EXCHANGE #1") && body.contains("as your companion?");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Assert.assertTrue("the companion question must be recorded in an open transcript",
                wroteExchange);
    }
}
