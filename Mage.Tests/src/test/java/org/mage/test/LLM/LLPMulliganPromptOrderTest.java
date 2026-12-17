package org.mage.test.LLM;

import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The mulligan prompt must describe the order the engine actually uses.
 * <p>
 * London mulligan (CR 103.4, renumbered 103.5a): to take a mulligan a player
 * shuffles their hand into their library, draws a new hand of their starting
 * hand size, then puts a number of those cards on the bottom of their library
 * equal to the number of mulligans they have taken. The bottom choice is
 * therefore part of the mulligan and is asked <em>before</em> the next
 * keep/mulligan declaration — that is what {@code LondonMulligan.mulligan()}
 * implements and what the reproduced transcript shows (Mulligan #1 →
 * "Select a card (1 more) to put on the bottom" → Mulligan #2 hand size 6).
 * <p>
 * The prompt used to say "after you keep, you must put one card on the bottom",
 * i.e. the common table shortcut / MTG Arena order. That is not what this
 * engine does, and the seat noticed the contradiction and called the prompt
 * sequence an interface bug (reproduced transcript, exchange #3 reasoning).
 * A prompt must describe the sequence the seat will actually be asked for.
 * <p>
 * Offline and deterministic: the stub client is injected through the player's
 * protected {@code client} field; fixture mirrors
 * {@code LLMClientKeyTimeoutPolicyTest}.
 */
public class LLPMulliganPromptOrderTest {

    static class CapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();

        CapturingClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answerFor(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answerFor(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answerFor(fullPrompt);
        }

        private LLMResponse answerFor(String fullPrompt) {
            prompts.add(fullPrompt);
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", "0");
        }

        String lastPromptContaining(String marker) {
            for (int i = prompts.size() - 1; i >= 0; i--) {
                String prompt = prompts.get(i);
                if (prompt != null && prompt.contains(marker)) return prompt;
            }
            return null;
        }
    }

    /** Pre-game seat with the real mulligan bootstrap. */
    static class PromptPlayer extends LLMPlayer {
        PromptPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(600)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
        }

        /** No init-time network probes. */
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

    @Test
    public void mulliganPromptDescribesTheLondonOrderTheEngineUses() {
        Game game = newGame();
        PromptPlayer llm = new PromptPlayer("LLM seat");
        llm.reconnect();
        CapturingClient capture = new CapturingClient(llm.getLLMConfig());
        llm.injectClient(capture);
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        boolean keep = llm.chooseMulligan(game);
        Assert.assertFalse("the scripted answer must be read as KEEP", keep);

        String prompt = capture.lastPromptContaining("=== MULLIGAN DECISION ===");
        Assert.assertNotNull("the seat must be asked the mulligan question:\n" + capture.prompts,
                prompt);
        // The bottom choice follows the mulligan answer and precedes the next
        // keep/mulligan declaration (LondonMulligan.mulligan(), CR 103.4/103.5a).
        Assert.assertTrue("the prompt must say the bottom choice comes before the"
                        + " next keep/mulligan decision:\n" + prompt,
                prompt.contains("before the next keep/mulligan decision"));
        Assert.assertFalse("the prompt must not claim the bottom happens after the keep"
                        + " (the engine asks it before):\n" + prompt,
                prompt.contains("after you keep"));
        // The net hand sizes stay stated, and the seven-card redraw stays stated.
        Assert.assertTrue("the prompt must keep the net-size explanation:\n" + prompt,
                prompt.contains("keeping after 1 mulligan = 6 cards"));
        Assert.assertTrue("the prompt must keep the seven-card redraw:\n" + prompt,
                prompt.contains("always draw 7 cards after a mulligan"));
    }
}
