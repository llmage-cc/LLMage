package org.mage.test.LLM;

import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.Outcome;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * In one reviewed run (exchanges 40-41) the review read "chooses not to pay {2}" after
 * a {@code yes} as a lost yes/no retry ("the retry raced an auto-default").
 * This pins the consumption contract that reading depends on: an empty first
 * answer is re-asked by the REAL empty-answer ladder, the retry's {@code yes}
 * is the response {@code chooseUse} parses, and the decision is recorded
 * exactly once as Yes with exactly two provider calls.
 *
 * <p><b>Why the recorded evidence does not match the earlier review.</b> The same transcript's
 * self-log contains {@code Turn 8 Precombat Main: Yes — Pay {2}?} (written by
 * {@code chooseUse} immediately before returning true), so the answer WAS
 * consumed. The "chooses not to pay" line is
 * {@code CounterUnlessPaysEffect}'s combined branch: it fires both when the
 * answer was no and when the answer was yes but {@code costToPay.pay(...)}
 * failed. At that point the seat had only Mystic Gate untapped; its two-mana
 * abilities cost {@code {W/U}} and need an outside source, so {@code {2}} was
 * unpayable and the Scepter was countered for that reason — not because the
 * retry lost the answer. This test keeps the consumption contract honest; it
 * passes on the base commit precisely because there is no race to fix.
 */
public class LLMYesNoEmptyThenYesTest {

    private static final String QUESTION = "Pay {2}?";

    /** Empty content, non-blank reasoning: the attempt-1 shape in the transcript. */
    private static final String EMPTY_THINKING = "thought";

    /**
     * Scripted provider: attempt 1 is an empty answer; attempt 2 is {@code yes}.
     * Every call is counted so a duplicated callback (3 calls) or a swallowed
     * retry (1 call) is visible.
     */
    private static final class EmptyThenYesClient extends LLMClient {

        private final List<String> prompts = new ArrayList<>();

        EmptyThenYesClient(LLMConfig config) {
            super(config);
        }

        private LLMResponse answer(String fullPrompt) {
            prompts.add(fullPrompt);
            if (prompts.size() == 1) {
                return new LLMResponse(EMPTY_THINKING, "");
            }
            return new LLMResponse("Paying {2} keeps the Scepter lock. Decision: YES.", "yes");
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answer(fullPrompt);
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

    @Test
    public void emptyThenYesIsConsumedOnceAndResolvesTrue() {
        Game game = newGame();
        TestLLMPlayer llm = new TestLLMPlayer("SecondSeat", RangeOfInfluence.ONE, 0);
        llm.getLLMConfig()
                .model("stub-model")
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .timeoutSeconds(5)
                .deckAssessmentEnabled(false)
                .verboseLogging(false);
        EmptyThenYesClient client = new EmptyThenYesClient(llm.getLLMConfig());
        llm.injectTestClient(client);

        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        // Reproduce GameImpl.init's pre-game window (fills in-range data).
        for (Player player : game.getPlayers().values()) {
            player.beginTurn(game);
        }

        boolean decision = llm.chooseUse(Outcome.Benefit, QUESTION, null, game);

        Assert.assertTrue("the model's final answer is yes; the decision must resolve true", decision);
        Assert.assertEquals("one empty answer + one retry, no duplicated callback and no swallowed retry",
                2, client.prompts.size());
        Assert.assertTrue("the retry is the same yes/no question, not a format-correction prompt:\n"
                        + client.prompts.get(1),
                client.prompts.get(1).startsWith("=== YES/NO DECISION ===")
                        && !client.prompts.get(1).contains("=== ORIGINAL DECISION PROMPT ==="));

        List<String> selfLog = llm.selfLogForTest();
        long yesLines = selfLog.stream()
                .filter(line -> line.endsWith("\u2014 " + QUESTION) && line.contains(": Yes"))
                .count();
        long noLines = selfLog.stream()
                .filter(line -> line.endsWith("\u2014 " + QUESTION) && line.contains(": No"))
                .count();
        Assert.assertEquals("the decision is recorded exactly once: " + selfLog, 1, yesLines);
        Assert.assertEquals("no second, opposite decision may be recorded: " + selfLog, 0, noLines);
        Assert.assertNull("a consumed yes is not a forfeit", game.getState().getEndReason());
        Assert.assertFalse("the seat must not forfeit on the retry", llm.hasLost());
    }
}
