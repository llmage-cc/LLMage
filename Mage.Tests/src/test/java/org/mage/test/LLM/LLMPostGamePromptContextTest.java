package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.decks.Deck;
import mage.cards.repository.CardInfo;
import mage.cards.repository.CardRepository;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.PutToBattlefieldInfo;
import mage.game.match.MatchOptions;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMGameSerializer;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Post-game / match-review prompt context:
 *
 * <p>The sideboard prompt's {@code OPPONENT'S CARDS SEEN} was built from the
 * opponent's graveyard + exile only. An opponent whose cards were all on the
 * battlefield was reported as "No opponent cards seen — game was very short",
 * which is false whenever the opponent has a permanent in play. The match-review
 * prompt was worse: it had no opponent cards at all, no 15-card sideboard, and
 * only the last 20 self-log entries instead of the game log.
 *
 * <p>These are deterministic prompt-content tests: a real two-seat game fixture
 * with an opponent permanent on the battlefield and a filled 15-card sideboard,
 * plus a stub client that records the match-review prompt. No provider call is
 * made.
 */
public class LLMPostGamePromptContextTest extends CardTestPlayerBaseLLM {

    private static final String OPPONENT_PERMANENT = "Silvercoat Lion";
    private static final String SIDEBOARD_CARD = "Grizzly Bears";

    /** Every user prompt the stub client was asked to send, in call order. */
    private static final List<String> capturedUserPrompts =
            Collections.synchronizedList(new ArrayList<String>());

    private Path transcriptDir;

    @Override
    protected org.mage.test.player.TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .maxTokens(65536)
                    .timeoutSeconds(5)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new CapturingStubClient(llmPlayer.getLLMConfig()));
            org.mage.test.player.TestPlayer testPlayer = new org.mage.test.player.TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @After
    public void tearDown() {
        capturedUserPrompts.clear();
        if (transcriptDir != null) {
            deleteRecursively(transcriptDir);
            transcriptDir = null;
        }
    }

    /** Stub provider: records each prompt and answers the two post-game calls deterministically. */
    private static final class CapturingStubClient extends LLMClient {
        CapturingStubClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return new LLMResponse("stub", "0");
        }

        @Override
        public LLMResponse chatNoThinking(String systemPrompt, String userPrompt) {
            return chat(systemPrompt, userPrompt);
        }

        @Override
        public LLMResponse chat(String systemPrompt, String userPrompt) {
            capturedUserPrompts.add(userPrompt);
            if (userPrompt != null && userPrompt.contains("MATCH REVIEW FOR SIDEBOARDING")) {
                return new LLMResponse("stub review thinking", "stub match review body");
            }
            return new LLMResponse("stub reflection thinking", "stub reflection body");
        }
    }

    /**
     * RED on base: the opponent's only card is a battlefield permanent, so the
     * graveyard/exile-only scan prints "No opponent cards seen". The sideboard
     * itself is already listed by this prompt; pin it so the later match-review
     * addition cannot regress this surface.
     */
    @Test
    public void sideboardPromptSeesOpponentBattlefieldPermanentAndListsSideboard() {
        Deck deck = deckWithFilledSideboard();
        Game game = startedFixture();
        putPermanent(game, playerB, OPPONENT_PERMANENT);
        putCardInZone(game, playerB, Zone.GRAVEYARD, "Savannah Lions");
        putCardInZone(game, playerB, Zone.EXILED, "Elite Vanguard");

        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        TestMatch match = matchWithPlayers(deck);

        String prompt = LLMGameSerializer.buildSideboardPrompt(
                game, llm.getId(), deck, match, llm.getName(), null, null);

        Assert.assertTrue("the opponent's battlefield permanent must be in OPPONENT'S CARDS SEEN:\n" + prompt,
                prompt.contains("=== OPPONENT'S CARDS SEEN ==="));
        Assert.assertTrue("the opponent permanent must be named:\n" + prompt,
                prompt.contains(OPPONENT_PERMANENT));
        Assert.assertTrue("the opponent's graveyard card must be named:\n" + prompt,
                prompt.contains("Savannah Lions"));
        Assert.assertTrue("the opponent's exiled card must be named:\n" + prompt,
                prompt.contains("Elite Vanguard"));
        Assert.assertFalse("a battlefield permanent must never be reported as 'No opponent cards seen':\n" + prompt,
                prompt.contains("No opponent cards seen"));
        Assert.assertTrue("the 15-card sideboard must be listed:\n" + prompt,
                prompt.contains("=== YOUR SIDEBOARD (15 cards) ==="));
        Assert.assertTrue("the sideboard card names must be present:\n" + prompt,
                prompt.contains("15x " + SIDEBOARD_CARD));
    }

    /**
     * RED on base: the match-review prompt says "saw few cards — short game",
     * omits the sideboard entirely, and has no game log. It must carry the
     * opponent's battlefield permanent, the 15-card sideboard, the full
     * (capped) game log and the correct result/end reason.
     */
    @Test
    public void matchReviewCarriesOpponentCardsSideboardFullLogAndResult() throws Exception {
        capturedUserPrompts.clear();
        transcriptDir = Files.createTempDirectory("llm-postgame-prompt-context");

        Deck deck = deckWithFilledSideboard();
        Game game = startedFixture();
        putPermanent(game, playerB, OPPONENT_PERMANENT);
        seedGameLog(game, 20);

        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        llm.getLLMConfig().transcriptDir(transcriptDir.toString());
        llm.setMatchPlayer(new mage.game.match.MatchPlayer(llm, deck, matchWithPlayers(deck)));

        llm.lostForced(game);
        Assert.assertTrue("the post-game reflection/review must complete",
                llm.awaitPostGameReflectionForTest(15000));

        String reviewPrompt = capturedMatchReviewPrompt();
        Assert.assertTrue("the match review must see the opponent's battlefield permanent:\n" + reviewPrompt,
                reviewPrompt.contains(OPPONENT_PERMANENT));
        Assert.assertTrue("the match review must carry OPPONENT'S CARDS SEEN:\n" + reviewPrompt,
                reviewPrompt.contains("=== OPPONENT'S CARDS SEEN ==="));
        Assert.assertFalse("the match review must not claim the opponent was unseen:\n" + reviewPrompt,
                reviewPrompt.contains("saw few cards — short game"));
        Assert.assertTrue("the match review must list the 15-card sideboard:\n" + reviewPrompt,
                reviewPrompt.contains("=== YOUR SIDEBOARD (15 cards) ==="));
        Assert.assertTrue("the match review must name the sideboard cards:\n" + reviewPrompt,
                reviewPrompt.contains("15x " + SIDEBOARD_CARD));
        Assert.assertTrue("the match review must include the full game log (first entry):\n" + reviewPrompt,
                reviewPrompt.contains("[test] seeded game event 0"));
        Assert.assertTrue("the match review must state the result:\n" + reviewPrompt,
                reviewPrompt.contains("Result: PlayerB WON") && reviewPrompt.contains("you LOST"));
        Assert.assertTrue("the match review must state the end reason:\n" + reviewPrompt,
                reviewPrompt.contains("End reason: unknown"));
    }

    /**
     * The match-review game log is bounded: over the head+tail budget it keeps
     * whole head/tail entries and inserts the existing truncation marker. A
     * prompt must never grow with the whole game.
     */
    @Test
    public void matchReviewGameLogIsCappedWithExistingMarker() throws Exception {
        capturedUserPrompts.clear();
        transcriptDir = Files.createTempDirectory("llm-postgame-prompt-cap");

        Deck deck = deckWithFilledSideboard();
        Game game = startedFixture();
        putPermanent(game, playerB, OPPONENT_PERMANENT);

        StringBuilder filler = new StringBuilder();
        for (int i = 0; i < 1000; i++) filler.append('x');
        game.getState().setGameLogEnabled(true);
        for (int i = 0; i < 60; i++) {
            game.getState().addGameLog("entry-" + i + ":" + filler);
        }

        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        llm.getLLMConfig().transcriptDir(transcriptDir.toString());
        llm.setMatchPlayer(new mage.game.match.MatchPlayer(llm, deck, matchWithPlayers(deck)));

        llm.lostForced(game);
        Assert.assertTrue("the post-game reflection/review must complete",
                llm.awaitPostGameReflectionForTest(15000));

        String reviewPrompt = capturedMatchReviewPrompt();
        Assert.assertTrue("the match review must keep the existing truncation marker:\n"
                        + reviewPrompt.substring(0, Math.min(500, reviewPrompt.length())),
                reviewPrompt.contains("... [game log truncated:"));
        Assert.assertTrue("the first game-log entry must be kept:\n"
                        + reviewPrompt.substring(0, Math.min(500, reviewPrompt.length())),
                reviewPrompt.contains("entry-0:"));
        Assert.assertTrue("the last game-log entry must be kept:\n"
                        + reviewPrompt.substring(0, Math.min(500, reviewPrompt.length())),
                reviewPrompt.contains("entry-59:"));
    }

    /**
     * A review written after an EARLIER game must be labelled as stale and must
     * never be introduced as the review of the game just played (a stale review
     * fed into the next game's sideboard prompt).
     */
    @Test
    public void staleMatchReviewIsLabelledAndNotPresentedAsCurrent() {
        Deck deck = deckWithFilledSideboard();
        Game game = startedFixture();
        putPermanent(game, playerB, OPPONENT_PERMANENT);
        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        TestMatch match = matchWithPlayers(deck);

        UUID earlierGame = UUID.randomUUID();
        String prompt = LLMGameSerializer.buildSideboardPrompt(
                game, llm.getId(), deck, match, llm.getName(),
                "I won game 1 against the other seat.", earlierGame);

        Assert.assertTrue("a carried review must be labelled stale:\n" + prompt,
                prompt.contains("STALE"));
        Assert.assertTrue("the label must name the earlier game:\n" + prompt,
                prompt.contains(earlierGame.toString()));
        Assert.assertFalse("a stale review must not be introduced as the last game's review:\n" + prompt,
                prompt.contains("You wrote this review after the last game"));
    }

    /** The same review, when written for the game just played, is labelled current. */
    @Test
    public void currentMatchReviewIsLabelledAsCurrent() {
        Deck deck = deckWithFilledSideboard();
        Game game = startedFixture();
        putPermanent(game, playerB, OPPONENT_PERMANENT);
        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        TestMatch match = matchWithPlayers(deck);

        String prompt = LLMGameSerializer.buildSideboardPrompt(
                game, llm.getId(), deck, match, llm.getName(),
                "I lost this one to a fast start.", game.getId());

        Assert.assertTrue("a review from this game must be labelled current:\n" + prompt,
                prompt.contains("written after the game you just played"));
        Assert.assertFalse("a current review must not be labelled stale:\n" + prompt,
                prompt.contains("STALE"));
    }

    // ------------------------------------------------------------------
    // Fixture helpers
    // ------------------------------------------------------------------

    /** Start the fixture's players' range data; no full game loop is run. */
    private Game startedFixture() {
        Game game = currentGame;
        for (mage.players.Player p : game.getPlayers().values()) {
            p.beginTurn(game);
        }
        game.getState().setPriorityPlayerId(playerA.getComputerPlayer().getId());
        return game;
    }

    private void putPermanent(Game game, org.mage.test.player.TestPlayer controller, String cardName) {
        CardInfo info = CardRepository.instance.findCard(cardName, true);
        Assert.assertNotNull("[TEST] card must exist: " + cardName, info);
        Card card = info.createCard();
        card.setOwnerId(controller.getId());
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(new PutToBattlefieldInfo(card, false)),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        Assert.assertNotNull("[TEST] permanent must be on the battlefield: " + cardName,
                game.getBattlefield().getAllPermanents().stream()
                        .filter(p -> p.getName().equals(cardName))
                        .findFirst().orElse(null));
    }

    private void putCardInZone(Game game, org.mage.test.player.TestPlayer controller,
                               Zone zone, String cardName) {
        CardInfo info = CardRepository.instance.findCard(cardName, true);
        Assert.assertNotNull("[TEST] card must exist: " + cardName, info);
        Card card = info.createCard();
        card.setOwnerId(controller.getId());
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(),
                zone == Zone.GRAVEYARD ? Collections.singletonList(card) : Collections.emptyList(),
                Collections.emptyList(),
                zone == Zone.EXILED ? Collections.singletonList(card) : Collections.emptyList());
    }

    private static Deck deckWithFilledSideboard() {
        Deck deck = new Deck();
        for (int i = 0; i < 15; i++) {
            CardInfo info = CardRepository.instance.findCard(SIDEBOARD_CARD, true);
            Assert.assertNotNull("[TEST] sideboard card must exist: " + SIDEBOARD_CARD, info);
            deck.getSideboard().add(info.createCard());
        }
        return deck;
    }

    private TestMatch matchWithPlayers(Deck deck) {
        MatchOptions opts = new MatchOptions("postgame-prompt", "Two Player Duel", false);
        opts.setWinsNeeded(2);
        TestMatch match = new TestMatch(opts);
        match.attachGame(currentGame);
        match.addGame();
        match.addPlayer(playerA.getComputerPlayer(), deck);
        match.addPlayer(playerB.getComputerPlayer(), new Deck());
        return match;
    }

    private static void seedGameLog(Game game, int entries) {
        game.getState().setGameLogEnabled(true);
        for (int i = 0; i < entries; i++) {
            game.getState().addGameLog("[test] seeded game event " + i);
        }
    }

    private String capturedMatchReviewPrompt() {
        synchronized (capturedUserPrompts) {
            for (String prompt : capturedUserPrompts) {
                if (prompt != null && prompt.contains("MATCH REVIEW FOR SIDEBOARDING")) {
                    return prompt;
                }
            }
        }
        Assert.fail("the stub client never received a MATCH REVIEW FOR SIDEBOARDING prompt; captured="
                + capturedUserPrompts.size());
        return null;
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best-effort cleanup only
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup only
        }
    }

    /** Minimal concrete MatchImpl: only the abstract methods this fixture never touches. */
    private static final class TestMatch extends mage.game.match.MatchImpl {
        TestMatch(MatchOptions options) {
            super(options);
        }

        void attachGame(Game game) {
            this.games.add(game);
        }

        @Override
        public mage.game.GameInfo createGameInfo(Game game) {
            return null;
        }

        @Override
        public List<mage.game.GameInfo> getGamesInfo() {
            return Collections.emptyList();
        }

        @Override
        public void startGame() {
        }

        @Override
        public mage.game.result.ResultProtos.MatchProto toProto() {
            return null;
        }
    }
}
