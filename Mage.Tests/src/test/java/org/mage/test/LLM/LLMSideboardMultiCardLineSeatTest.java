package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.decks.Deck;
import mage.cards.repository.CardInfo;
import mage.cards.repository.CardRepository;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.match.MatchOptions;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Pins the seat wiring of the deck-aware multi-card sideboard split (settled
 * contract).
 *
 * <p>{@link LLMSideboardMultiCardLineTest} pins the parser contract. This class
 * drives the SEAT's own sideboard step — the real {@code LLMPlayer.sideboard()}
 * through {@code MatchImpl.sideboard()} — with an answer whose IN and OUT
 * sections each hold several cards on one line, and asserts that every card is
 * applied with its own count. Pre-fix the seat called the one-argument
 * {@code parseCardList}, so each line stayed ONE unresolvable entry
 * ({@code "Mystical Dispute 2x Vexing Bauble"}): nothing resolved, the
 * unchanged deck was submitted, and neither assertion below can hold.
 *
 * <p>It also checks the sideboard summary block, which parses the same answer
 * for display and used to render the unsplit line.
 */
public class LLMSideboardMultiCardLineSeatTest extends CardTestPlayerBaseLLM {

    /** Four cards in, four cards out — each line holds two cards with counts. */
    private static final String MULTI_CARD_LINE_ANSWER =
            "IN: 2x Mystical Dispute 2x Vexing Bauble\n"
            + "OUT: 2x Fatal Push 2x Spell Pierce";

    private RecordingTestMatch match;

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

        MatchOptions opts = new MatchOptions("sideboard-multi-card-line", "Two Player Duel", false);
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

    /**
     * Both sections hold several cards on one line. Every card must be applied
     * with its count: the seat's IN/OUT loops see one entry per (name, copy),
     * so the swap is 4-for-4 and the deck stays legal 60/15 without a
     * correction re-prompt.
     */
    @Test
    public void multiCardLinesAreAppliedCardByCardWithTheirCounts() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(MULTI_CARD_LINE_ANSWER);

        match.sideboard();

        Assert.assertEquals("a fully resolved answer must not trigger a correction re-prompt",
                1, client.sideboardChats);
        Assert.assertFalse("the match must continue", match.hasEnded());
        Assert.assertFalse("the seat must not quit", match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("the sideboarded deck must be submitted", 1, match.submitted.size());

        Deck submitted = match.submitted.get(0);
        Assert.assertEquals("maindeck size", 60, submitted.getCards().size());
        Assert.assertEquals("sideboard size", 15, submitted.getSideboard().size());

        Assert.assertEquals("both Mystical Dispute copies must be brought in",
                2, countMain(submitted, "Mystical Dispute"));
        Assert.assertEquals("both Vexing Bauble copies must be brought in",
                2, countMain(submitted, "Vexing Bauble"));
        Assert.assertEquals("both Fatal Push copies must be sideboarded out",
                2, countMain(submitted, "Fatal Push"));
        Assert.assertEquals("both Spell Pierce copies must be sideboarded out",
                0, countMain(submitted, "Spell Pierce"));

        Assert.assertEquals("the two Fatal Push copies moved to the sideboard",
                2, countSide(submitted, "Fatal Push"));
        Assert.assertEquals("the two Spell Pierce copies moved to the sideboard",
                2, countSide(submitted, "Spell Pierce"));
        Assert.assertEquals("no Mystical Dispute may be left in the sideboard",
                0, countSide(submitted, "Mystical Dispute"));
        Assert.assertEquals("no Vexing Bauble may be left in the sideboard",
                0, countSide(submitted, "Vexing Bauble"));
    }

    /**
     * The sideboard summary is parsed from the SAME answer for display; it must
     * show every card of a multi-card line, not the unsplit line as one token.
     */
    @Test
    public void summaryShowsEveryCardOfAMultiCardLine() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(MULTI_CARD_LINE_ANSWER);

        match.sideboard();

        Assert.assertEquals("exactly one summary must be written", 1, client.summaries.size());
        String summary = client.summaries.get(0);
        int applied = summary.indexOf("--- APPLIED CHANGES ---");
        Assert.assertTrue("the summary must carry the applied-changes block: " + summary, applied >= 0);
        int inLine = summary.indexOf("IN:  ", applied);
        int outLine = summary.indexOf("OUT: ", inLine);
        Assert.assertTrue("the summary must carry an IN line: " + summary, inLine >= 0);
        Assert.assertTrue("the summary must carry an OUT line after it: " + summary, outLine > inLine);
        String inText = summary.substring(inLine, outLine);
        String outText = summary.substring(outLine);
        for (String name : new String[]{"Mystical Dispute", "Vexing Bauble"}) {
            Assert.assertTrue("the summary IN line must list " + name + ": " + inText,
                    inText.contains(name));
        }
        for (String name : new String[]{"Fatal Push", "Spell Pierce"}) {
            Assert.assertTrue("the summary OUT line must list " + name + ": " + outText,
                    outText.contains(name));
        }
        Assert.assertFalse("the summary must not render the unsplit line: " + inText,
                inText.contains("2x Vexing Bauble"));
    }

    // ------------------------------------------------------------------
    // Assertions / fixtures
    // ------------------------------------------------------------------

    private UUID llmId() {
        return playerA.getComputerPlayer().getId();
    }

    private ScriptedSideboardClient client() {
        return (ScriptedSideboardClient) ((TestLLMPlayer) playerA.getComputerPlayer()).clientForTest();
    }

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
     * A legal 60/15 Modern deck (the fixed fixture used by
     * {@code LLMSideboardDeckSizeTest}); Fatal Push x4 / Spell Pierce x2 in the
     * maindeck and Mystical Dispute x2 / Vexing Bauble x2 in the sideboard are
     * the cards the multi-card lines name.
     */
    private static Deck buildRegisteredDeck() {
        Deck deck = new Deck();
        addMain(deck, "Abhorrent Oculus", 4);
        addMain(deck, "Archon of Cruelty", 4);
        addMain(deck, "Blood Crypt", 1);
        addMain(deck, "Bloodstained Mire", 4);
        addMain(deck, "Emperor of Bones", 4);
        addMain(deck, "Faithless Looting", 4);
        addMain(deck, "Fatal Push", 4);
        addMain(deck, "Island", 1);
        addMain(deck, "Otherworldly Gaze", 4);
        addMain(deck, "Persist", 4);
        addMain(deck, "Polluted Delta", 4);
        addMain(deck, "Psychic Frog", 4);
        addMain(deck, "Raucous Theater", 1);
        addMain(deck, "Scalding Tarn", 2);
        addMain(deck, "Spell Pierce", 2);
        addMain(deck, "Steam Vents", 1);
        addMain(deck, "Swamp", 2);
        addMain(deck, "Thoughtseize", 4);
        addMain(deck, "Thundering Falls", 1);
        addMain(deck, "Undercity Sewers", 1);
        addMain(deck, "Unearth", 3);
        addMain(deck, "Watery Grave", 1);

        addSide(deck, "Consign to Memory", 4);
        addSide(deck, "Force of Despair", 3);
        addSide(deck, "Meltdown", 2);
        addSide(deck, "Mystical Dispute", 2);
        addSide(deck, "Nihil Spellbomb", 2);
        addSide(deck, "Vexing Bauble", 2);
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

    /**
     * Deterministic sideboard stub: the nth {@code === SIDEBOARDING ===} prompt
     * gets the nth scripted answer (the last answer repeats); any other chat
     * (the revised-strategy call) is answered harmlessly and counted. The
     * sideboard summary is captured instead of written to disk.
     */
    static class ScriptedSideboardClient extends LLMClient {
        final List<String> chatPrompts = new ArrayList<>();
        final List<String> sideboardAnswers = new ArrayList<>();
        final List<String> summaries = new ArrayList<>();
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
            chatPrompts.add(userPrompt);
            if (userPrompt.contains("=== SIDEBOARDING ===")) {
                int index = sideboardChats++;
                String answer = sideboardAnswers.get(
                        Math.min(index, sideboardAnswers.size() - 1));
                return new LLMResponse("stub thinking", answer);
            }
            revisedStrategyChats++;
            return new LLMResponse("stub thinking", "Stub revised plan.");
        }

        @Override
        public void writeSideboardSummary(String playerName, String modelShort, String content) {
            summaries.add(content);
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
