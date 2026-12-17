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
 * Pins the post-sideboard deck-size contract.
 *
 * <p>The sideboard prompt says "You MUST maintain the SAME number of mainboard
 * cards" and constructed requires at least 60 maindeck / at most 15 sideboard.
 * {@code LLMPlayer.applySideboardChanges} used to apply whatever resolved and
 * {@code sideboard()} submitted it unconditionally, so an answer that removed
 * three cards and added two started game 2 with 59 maindeck / 16 sideboard
 * (one reported run: the prose line
 * "Fatal Push is nearly dead …" and the comma-split "Keeping Thoughtseize (4),
 * Spell Pierce (2), …" resolved as extra OUT cards), and an answer whose OUT
 * names were sideboard-only started with 62 maindeck / 13 sideboard
 * (a second reported run).
 *
 * <p>The fix validates the applied deck, re-prompts up to two times with the
 * exact counts, and on a third violation ends the match through the existing
 * terminal sideboard path — the unchanged registered deck is released to
 * {@code submitDeck} (never the illegal one) and the seat quits.
 *
 * <p>Each test drives the real {@code MatchImpl.sideboard()} loop on a real
 * two-player match; {@code chat()} is a deterministic stub (no provider call).
 *
 * <p>Pre-fix, every test here sees the first illegal answer submitted directly:
 * no correction prompt is sent, the submitted deck has the wrong size, and the
 * match keeps going.
 *
 * <p><b>Cross-effect with the sideboard trailer cut.</b> The recorded
 * answer reached 59/16 only because its reasoning bullets were parsed as extra
 * OUT cards. {@code LLMAnswerParser.cutAtTrailer} now ends the OUT section at the
 * {@code **Reasoning:**} line, so that same answer is the model's real 2-in /
 * 1-out plan → 61/14 (pinned by
 * {@link #trailerAnswerIsCountedAsItsRealTwoForOne}). The 59/16 contract
 * case therefore uses {@link #ILLEGAL_59_16_ANSWER}, whose third OUT card is a
 * real card name.
 */
public class LLMSideboardDeckSizeTest extends CardTestPlayerBaseLLM {

    /**
     * The recorded answer originally produced a 59/16 deck only because its
     * reasoning bullets were parsed as extra OUT cards. With
     * {@code LLMAnswerParser.cutAtTrailer}, the OUT section ends at
     * {@code **Reasoning:**}, so the applied plan is two cards in / one out
     * (61/14). The reasoning bullets are exactly the leak the cut removes.
     */
    private static final String TRAILER_ANSWER =
            "IN:\n"
            + "Mystical Dispute\n"
            + "Vexing Bauble\n"
            + "OUT:\n"
            + "Fatal Push\n"
            + "\n"
            + "**Reasoning:**\n"
            + "- **Fatal Push is nearly dead** against this UW Control shell — their only creature seen was\n"
            + "  Solitude (MV 5, and typically evoked as a removal spell), so Fatal Push has almost no valid targets.\n"
            + "  Boarding all four out.\n"
            + "- **Mystical Dispute (2)** is excellent here: their deck is blue-heavy (Counterspell, Teferi, Narset,\n"
            + "  Consult the Star Charts, Tune the Narrative). It costs only {1} against their blue spells.\n"
            + "- **Vexing Bauble (2)** counters spells cast with no mana spent — this stops evoke Solitude.\n"
            + "- Keeping Thoughtseize (4), Spell Pierce (2), and my reanimation package intact — those are the\n"
            + "  disruption + fast-clock plan the review called for.";

    /**
     * A real 3-for-2 plan on the same 60/15 registered deck (two Fatal Push and
     * one Spell Pierce out, Mystical Dispute and Vexing Bauble in) → 59 maindeck
     * / 16 sideboard. Every OUT line is a card name, so the contract case stays
     * honest after the trailer cut.
     */
    private static final String ILLEGAL_59_16_ANSWER =
            "IN:\n"
            + "Mystical Dispute\n"
            + "Vexing Bauble\n"
            + "OUT:\n"
            + "Fatal Push\n"
            + "Fatal Push\n"
            + "Spell Pierce";

    /**
     * The second answer shape that produced a 62/13 deck:
     * two cards in, OUT names that exist only in the sideboard so nothing is
     * removed. (Orim's Chant is not in this fixture's sideboard; the essence of
     * the defect is the unmatched OUT list, not the card's name.)
     */
    private static final String GPT_62_13_ANSWER =
            "IN:\n"
            + "Mystical Dispute\n"
            + "Vexing Bauble\n"
            + "OUT:\n"
            + "Wear // Tear\n"
            + "Wear // Tear";

    /** Legal 2-for-2 answer on the same 60/15 registered deck. */
    private static final String LEGAL_60_15_ANSWER =
            "IN:\n"
            + "Mystical Dispute\n"
            + "Vexing Bauble\n"
            + "OUT:\n"
            + "Fatal Push\n"
            + "Spell Pierce";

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

        MatchOptions opts = new MatchOptions("sideboard-deck-size", "Two Player Duel", false);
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

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    /**
     * 59/16 on the first answer must be rejected. The first correction answers
     * legally, so the match continues and only the 60/15 deck is submitted.
     */
    @Test
    public void illegal59x16IsRejectedThenCorrectedOnce() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);
        client.sideboardAnswers.add(LEGAL_60_15_ANSWER);

        match.sideboard();

        Assert.assertEquals("exactly one correction re-prompt must be issued",
                2, client.sideboardChats);
        String correction = client.chatPrompts.get(1);
        Assert.assertTrue("the re-prompt must state the illegal counts: " + correction,
                correction.contains("59 maindeck") && correction.contains("16 sideboard"));
        Assert.assertTrue("the re-prompt must state the required counts: " + correction,
                correction.contains("exactly 60 maindeck") && correction.contains("15 sideboard"));

        Assert.assertFalse("the match must continue after a successful correction", match.hasEnded());
        Assert.assertFalse("the seat must not quit after a successful correction",
                match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("only the corrected deck may be submitted", 1, match.submitted.size());
        assertLegal60x15(match.submitted.get(0));
        Assert.assertEquals("the corrected answer's swaps must be applied",
                1, countMain(match.submitted.get(0), "Mystical Dispute"));
        Assert.assertEquals("the corrected answer's swaps must be applied",
                1, countMain(match.submitted.get(0), "Vexing Bauble"));
    }

    /**
     * A first correction that stays illegal gets a SECOND correction; if that
     * one is legal, the match continues and only the corrected 60/15 deck is
     * submitted. This is the run-2 final policy: two re-prompts, then forfeit.
     */
    @Test
    public void secondCorrectionCanStillRecover() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);
        client.sideboardAnswers.add(LEGAL_60_15_ANSWER);

        match.sideboard();

        Assert.assertEquals("exactly two correction re-prompts must be issued",
                3, client.sideboardChats);
        String secondCorrection = client.chatPrompts.get(2);
        Assert.assertTrue("the second re-prompt must be numbered: " + secondCorrection,
                secondCorrection.contains("correction 2 of 2"));
        Assert.assertTrue("the second re-prompt must restate the illegal counts: " + secondCorrection,
                secondCorrection.contains("59 maindeck") && secondCorrection.contains("16 sideboard"));
        Assert.assertFalse("the match must continue after the second correction", match.hasEnded());
        Assert.assertFalse("the seat must not quit after the second correction",
                match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("only the corrected deck may be submitted", 1, match.submitted.size());
        assertLegal60x15(match.submitted.get(0));
        Assert.assertEquals("the second correction's swaps must be applied",
                1, countMain(match.submitted.get(0), "Mystical Dispute"));
    }

    /**
     * An answer that stays 59/16 through BOTH corrections is terminal: the seat
     * must quit through {@code endMatchAfterSideboardFailure}, and the only deck
     * handed to {@code submitDeck} is the unchanged registered 60/15 deck.
     */
    @Test
    public void repeatedIllegal59x16EndsMatchWithoutSubmittingIt() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);
        client.sideboardAnswers.add(ILLEGAL_59_16_ANSWER);

        match.sideboard();

        Assert.assertEquals("exactly TWO correction re-prompts, then terminal",
                3, client.sideboardChats);
        Assert.assertEquals("the revised-strategy call must not run after a terminal sideboard failure",
                0, client.revisedStrategyChats);
        Assert.assertTrue("the match must END instead of starting an illegal game", match.hasEnded());
        Assert.assertTrue("the LLM seat must be marked quit", match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("only the unchanged registered deck may be released", 1, match.submitted.size());
        assertLegal60x15(match.submitted.get(0));
    }

    /**
     * 62/13 (two sideboard cards in, nothing out) must be rejected; repeating it
     * through both corrections is terminal exactly like the 59/16 case.
     */
    @Test
    public void repeatedIllegal62x13EndsMatchWithoutSubmittingIt() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(GPT_62_13_ANSWER);
        client.sideboardAnswers.add(GPT_62_13_ANSWER);
        client.sideboardAnswers.add(GPT_62_13_ANSWER);

        match.sideboard();

        Assert.assertEquals("exactly TWO correction re-prompts, then terminal",
                3, client.sideboardChats);
        String correction = client.chatPrompts.get(1);
        Assert.assertTrue("the re-prompt must state the illegal counts: " + correction,
                correction.contains("62 maindeck") && correction.contains("13 sideboard"));
        Assert.assertTrue("the match must END instead of starting an illegal game", match.hasEnded());
        Assert.assertTrue("the LLM seat must be marked quit", match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("only the unchanged registered deck may be released", 1, match.submitted.size());
        assertLegal60x15(match.submitted.get(0));
    }

    /**
     * Legal 60/15 answer: no correction prompt, the swapped deck is submitted,
     * the match continues.
     */
    @Test
    public void legal60x15IsSubmittedWithoutReprompt() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(LEGAL_60_15_ANSWER);

        match.sideboard();

        Assert.assertEquals("a legal answer must not trigger a re-prompt",
                1, client.sideboardChats);
        Assert.assertFalse("the match must continue", match.hasEnded());
        Assert.assertFalse("the seat must not quit", match.getPlayer(llmId()).hasQuit());
        Assert.assertEquals("the legal sideboarded deck must be submitted", 1, match.submitted.size());
        Deck submitted = match.submitted.get(0);
        assertLegal60x15(submitted);
        Assert.assertEquals("Mystical Dispute must be in the maindeck",
                1, countMain(submitted, "Mystical Dispute"));
        Assert.assertEquals("Vexing Bauble must be in the maindeck",
                1, countMain(submitted, "Vexing Bauble"));
        Assert.assertEquals("one Fatal Push must be sideboarded out",
                3, countMain(submitted, "Fatal Push"));
        Assert.assertEquals("one Spell Pierce must be sideboarded out",
                1, countMain(submitted, "Spell Pierce"));
    }

    /**
     * The recorded answer's reasoning bullets are no longer counted as OUT cards:
     * the trailer cut ends the OUT section at {@code **Reasoning:**}, so the plan
     * is the model's real 2-in / 1-out swap → 61 maindeck / 14 sideboard. The size
     * contract still rejects it (a 1-card shortfall), and the re-prompt now states
     * the TRUE counts instead of the parser-inflated 59/16.
     */
    @Test
    public void trailerAnswerIsCountedAsItsRealTwoForOne() {
        ScriptedSideboardClient client = client();
        client.sideboardAnswers.add(TRAILER_ANSWER);
        client.sideboardAnswers.add(LEGAL_60_15_ANSWER);

        match.sideboard();

        Assert.assertEquals("the illegal first answer must be re-prompted once",
                2, client.sideboardChats);
        String correction = client.chatPrompts.get(1);
        Assert.assertTrue("the re-prompt must state the true applied counts: " + correction,
                correction.contains("61 maindeck") && correction.contains("14 sideboard"));
        Assert.assertFalse("the old parser-inflated count must be gone: " + correction,
                correction.contains("59 maindeck"));
        Assert.assertFalse("the match must continue after the correction", match.hasEnded());
        Assert.assertEquals("only the corrected deck may be submitted", 1, match.submitted.size());
        assertLegal60x15(match.submitted.get(0));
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

    /** A deck that is legal under the contract: exactly 60 maindeck / 15 sideboard. */
    private static void assertLegal60x15(Deck deck) {
        Assert.assertEquals("maindeck size", 60, deck.getCards().size());
        Assert.assertEquals("sideboard size", 15, deck.getSideboard().size());
    }

    private static int countMain(Deck deck, String name) {
        int count = 0;
        for (Card card : deck.getCards()) {
            if (card.getName().equals(name)) count++;
        }
        return count;
    }

    /**
     * The seat's registered Modern deck (60 main / 15 side), rebuilt
     * card-for-card from the sideboard prompt so the evidence answer above is
     * exercised against the same deck it was written for.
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
     * (the revised-strategy call) is answered harmlessly and counted.
     */
    static class ScriptedSideboardClient extends LLMClient {
        final List<String> chatPrompts = new ArrayList<>();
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
