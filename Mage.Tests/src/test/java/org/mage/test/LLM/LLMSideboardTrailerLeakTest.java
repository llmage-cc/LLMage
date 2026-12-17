package org.mage.test.LLM;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import mage.cards.Card;
import mage.cards.decks.Deck;
import mage.cards.repository.CardInfo;
import mage.cards.repository.CardRepository;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.match.MatchOptions;
import mage.player.llm.LLMAnswerParser;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

/**
 * Pins the sideboard trailer leak.
 *
 * <p><b>Defect.</b> {@code applySideboardChanges} takes the OUT section from
 * {@code OUT:} to the end of the answer, so a model that explains itself after
 * the card list has that explanation parsed as a card name. The recorded answer
 * has three real OUT cards followed by a blank line and a Reasoning paragraph;
 * without a trailer cut, the paragraph becomes another unresolved card token.
 *
 * <p><b>Contract.</b> A trailer line beginning (after optional markdown
 * emphasis/whitespace) with {@code Reasoning:}, {@code Explanation:},
 * {@code Note:} or {@code Notes:} ends the card-list section. The three real OUT
 * cards are parsed and applied, and no unresolved-token WARN is emitted.
 * Card names containing commas and apostrophes are untouched (the cut drops
 * whole lines only).
 *
 * <p>Deterministic: the provider is a stub (no network call); the REAL
 * {@code MatchImpl.sideboard()} → {@code LLMPlayer.sideboard()} →
 * {@code applySideboardChanges} path runs on a real 60/15 registered deck.
 * The WARN is observed on the player's own logger.
 *
 * <p>Pre-fix (cut disabled) this test is RED: the parsed OUT list has four
 * entries and the unresolved-token WARN fires.
 */
public class LLMSideboardTrailerLeakTest extends CardTestPlayerBaseLLM {

    /** A recorded answer: 3 real OUT cards, then the prose paragraph. */
    private static final String TRAILER_ANSWER =
            "IN:\n"
            + "Sickening Shoal\n"
            + "Sickening Shoal\n"
            + "Sickening Shoal\n"
            + "OUT:\n"
            + "Silversmote Ghoul\n"
            + "Silversmote Ghoul\n"
            + "Hollow One\n"
            + "\n"
            + "Reasoning: The opponent's Orcish Bowmasters is devastating against our engine — every"
            + " Bazaar of Baghdad activation feeds it discard triggers (1 damage + an Orc Army token"
            + " per card we discard) and the Psychic Frog walls off our ground attacks while clocking"
            + " us. Sickening Shoal gives us free-to-cast (pitch Stinkweed Imp or another Shoal)"
            + " removal for Bowmasters, Lavinia, and Frog on the stack, without feeding their"
            + " Bowmasters with hard casts. Silversmote Ghoul was the weakest payoff (too slow and"
            + " easily answered), and trimming one Hollow One keeps our dredge density intact while"
            + " making room. Keep Mindbreak Trap and everything else — our countermagic (including"
            + " Mental Misstep on Bowmasters) is still live against Time Walk, Ancestral Recall, and"
            + " the Frog.";

    private RecordingTestMatch match;
    private CapturingHandler logCapture;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new ScriptedSideboardClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @Before
    public void setUpSideboardMatch() {
        addCard(mage.constants.Zone.BATTLEFIELD, playerA, "Plains", 2);

        MatchOptions opts = new MatchOptions("sideboard-trailer-leak", "Two Player Duel", false);
        opts.setWinsNeeded(2);  // Bo3 so the sideboard phase runs
        match = new RecordingTestMatch(opts, playerA.getComputerPlayer().getId());
        match.attachGame(currentGame);
        match.addGame();

        Deck seatDeck = buildRegisteredDeck();
        Assert.assertEquals("[TEST] fixture maindeck must be 60 cards", 60, seatDeck.getCards().size());
        Assert.assertEquals("[TEST] fixture sideboard must be 15 cards", 15, seatDeck.getSideboard().size());

        match.addPlayer(playerA.getComputerPlayer(), seatDeck);
        match.addPlayer(playerB.getComputerPlayer(), new Deck());
        match.startMatch();

        Assert.assertFalse("match must not have ended before sideboarding", match.hasEnded());
    }

    @Test
    public void reasoningTrailerAfterOutListIsNotACardName() {
        ScriptedSideboardClient client = (ScriptedSideboardClient)
                ((TestLLMPlayer) playerA.getComputerPlayer()).clientForTest();
        client.sideboardAnswers.add(TRAILER_ANSWER);

        // 1. Parsed side: the caller's exact slicing + the trailer cut yields the
        //    three real cards and nothing else.
        String upper = TRAILER_ANSWER.toUpperCase();
        int inIdx = upper.indexOf("IN:");
        int outIdx = upper.indexOf("OUT:", inIdx >= 0 ? inIdx : 0);
        Assert.assertTrue("the answer must carry IN:/OUT:", inIdx >= 0 && outIdx >= 0);
        List<String> parsedIn = LLMAnswerParser.parseCardList(
                LLMAnswerParser.cutAtTrailer(TRAILER_ANSWER.substring(inIdx + 3, outIdx)).trim());
        List<String> parsedOut = LLMAnswerParser.parseCardList(
                LLMAnswerParser.cutAtTrailer(TRAILER_ANSWER.substring(outIdx + 4)).trim());
        Assert.assertEquals("IN must be exactly the three Sickening Shoal",
                Arrays.asList("Sickening Shoal", "Sickening Shoal", "Sickening Shoal"), parsedIn);
        Assert.assertEquals("the trailer paragraph must not become a card name",
                Arrays.asList("Silversmote Ghoul", "Silversmote Ghoul", "Hollow One"), parsedOut);

        // 2. Applied side: drive the real sideboard phase on the measured deck and
        //    watch the player's own logger for the unresolved-token WARN.
        logCapture = new CapturingHandler();
        Logger playerLog = Logger.getLogger(LLMPlayer.class);
        playerLog.addAppender(logCapture);
        try {
            match.sideboard();
        } finally {
            playerLog.removeAppender(logCapture);
        }

        Assert.assertEquals("a legal 3-for-3 answer must be accepted on the first call",
                1, client.sideboardChats);
        Assert.assertFalse("the match must continue after a legal sideboard", match.hasEnded());
        Assert.assertEquals("exactly one deck may be submitted", 1, match.submitted.size());
        Deck submitted = match.submitted.get(0);
        Assert.assertEquals("maindeck size", 60, submitted.getCards().size());
        Assert.assertEquals("sideboard size", 15, submitted.getSideboard().size());

        Assert.assertEquals("both Silversmote Ghoul OUT copies must be applied",
                2, countMain(submitted, "Silversmote Ghoul"));
        Assert.assertEquals("the Hollow One OUT copy must be applied",
                3, countMain(submitted, "Hollow One"));
        Assert.assertEquals("all three Sickening Shoal must be in the maindeck",
                3, countMain(submitted, "Sickening Shoal"));
        Assert.assertEquals("the removed Ghouls must be in the sideboard",
                2, countSide(submitted, "Silversmote Ghoul"));
        Assert.assertEquals("the removed Hollow One must be in the sideboard",
                1, countSide(submitted, "Hollow One"));
        Assert.assertEquals("no Sickening Shoal may remain in the sideboard",
                0, countSide(submitted, "Sickening Shoal"));
        Assert.assertEquals("untouched cards must stay in the maindeck",
                4, countMain(submitted, "Bazaar of Baghdad"));

        List<String> unresolvedWarnings = new ArrayList<>();
        for (String message : logCapture.messages) {
            if (message != null && message.startsWith("applySideboardChanges:")) {
                unresolvedWarnings.add(message);
            }
        }
        Assert.assertTrue("the trailer must not be reported as an unresolved sideboard token, got: "
                        + unresolvedWarnings,
                unresolvedWarnings.isEmpty());
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static int countMain(Deck deck, String name) {
        int count = 0;
        for (Card card : deck.getCards()) {
            if (card.getName().equals(name)) count++;
        }
        return count;
    }

    private static int countSide(Deck deck, String name) {
        int count = 0;
        for (Card card : deck.getSideboard()) {
            if (card.getName().equals(name)) count++;
        }
        return count;
    }

    /**
     * Registered Vintage deck (60 main / 15 side), matching the recorded answer.
     */
    private static Deck buildRegisteredDeck() {
        Deck deck = new Deck();
        addMain(deck, "Bazaar of Baghdad", 4);
        addMain(deck, "Chalice of the Void", 1);
        addMain(deck, "Creeping Chill", 4);
        addMain(deck, "Force of Negation", 4);
        addMain(deck, "Force of Will", 4);
        addMain(deck, "Golgari Grave-Troll", 1);
        addMain(deck, "Golgari Thug", 4);
        addMain(deck, "Grief", 4);
        addMain(deck, "Hollow One", 4);
        addMain(deck, "Ichorid", 4);
        addMain(deck, "Mental Misstep", 1);
        addMain(deck, "Mindbreak Trap", 1);
        addMain(deck, "Narcomoeba", 4);
        addMain(deck, "Prized Amalgam", 4);
        addMain(deck, "Serum Powder", 4);
        addMain(deck, "Shambling Shell", 4);
        addMain(deck, "Silversmote Ghoul", 4);
        addMain(deck, "Stinkweed Imp", 4);

        addSide(deck, "Force of Vigor", 4);
        addSide(deck, "Leyline of the Void", 4);
        addSide(deck, "Noxious Revival", 4);
        addSide(deck, "Sickening Shoal", 3);
        return deck;
    }

    private static void addMain(Deck deck, String name, int count) {
        for (Card card : cards(name, count)) {
            deck.getCards().add(card);
        }
    }

    private static void addSide(Deck deck, String name, int count) {
        for (Card card : cards(name, count)) {
            deck.getSideboard().add(card);
        }
    }

    private static List<Card> cards(String name, int count) {
        CardInfo info = CardRepository.instance.findCard(name, true);
        Assert.assertNotNull("[TEST] card must exist in the repository: " + name, info);
        List<Card> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(info.createCard());
        }
        return list;
    }

    /** Collects the player's log messages so the unresolved-token WARN is observable. */
    private static final class CapturingHandler extends AppenderSkeleton {
        final List<String> messages = new ArrayList<>();

        @Override
        protected void append(LoggingEvent event) {
            if (event != null) messages.add(String.valueOf(event.getMessage()));
        }

        @Override
        public void close() {
        }

        @Override
        public boolean requiresLayout() {
            return false;
        }
    }

    /**
     * Deterministic sideboard stub: the nth {@code === SIDEBOARDING ===} prompt
     * gets the nth scripted answer (the last answer repeats); any other chat
     * (the revised-strategy call) is answered harmlessly and counted.
     */
    static class ScriptedSideboardClient extends LLMClient {
        final List<String> sideboardAnswers = new ArrayList<>();
        int sideboardChats;
        int revisedStrategyChats;

        ScriptedSideboardClient(LLMConfig config) {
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
            if (userPrompt.contains("=== SIDEBOARDING ===")) {
                int index = sideboardChats++;
                String answer = sideboardAnswers.get(
                        Math.min(index, sideboardAnswers.size() - 1));
                return new LLMResponse("stub thinking", answer);
            }
            revisedStrategyChats++;
            return new LLMResponse("stub thinking", "Stub revised plan.");
        }
    }

    /** Records only the LLM seat's deck submissions so every one can be checked. */
    private static final class RecordingTestMatch extends mage.game.match.MatchImpl {
        private final UUID watchedPlayer;
        final List<Deck> submitted = new ArrayList<>();

        RecordingTestMatch(MatchOptions options, UUID watchedPlayer) {
            super(options);
            this.watchedPlayer = watchedPlayer;
        }

        void attachGame(Game game) {
            this.games.add(game);
        }

        @Override
        public void submitDeck(UUID playerId, Deck deck) {
            if (watchedPlayer.equals(playerId)) {
                submitted.add(deck.copy());
            }
            super.submitDeck(playerId, deck);
        }

        @Override
        public mage.game.GameInfo createGameInfo(Game game) {
            return null;
        }

        @Override
        public List<mage.game.GameInfo> getGamesInfo() {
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
}
