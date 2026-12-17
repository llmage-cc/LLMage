package org.mage.test.LLM;

import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.constants.MultiplayerAttackOption;
import mage.constants.Outcome;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Regression for the custom-label yes/no defect in {@code LLMPlayer.chooseUse}.
 *
 * <p><b>Defect.</b> When the engine passes custom option labels, the prompt prints
 * them as {@code YES: Heads} / {@code NO: Tails} (real callers: Forsaken Crossroads
 * "Untap"/"Scry 1", Domri "Red"/"Green"), but the closing instruction said "reply
 * with ONLY the word 'yes' or the word 'no'" and the validator accepted exactly
 * those two words. A model that answered with the DISPLAYED label — a legitimate
 * reading of the prompt — failed {@code YES_NO_VALIDATOR}, burned both
 * {@code YES_NO_FORMAT_NUDGES} and then forfeited the seat via
 * {@code forfeitOnYesNoFormatDisobedience} (latent, high severity: the seat loses a
 * game for answering the question the prompt asked).</p>
 *
 * <p><b>Contract.</b> The decision's validator accepts the literal words
 * {@code yes}/{@code no} AND the two displayed labels, trimmed and case-insensitive,
 * and {@code chooseUse} maps them to the matching boolean. Everything else is still
 * rejected, so the strict correction/forfeit path is unchanged for genuinely
 * malformed answers.</p>
 *
 * <p><b>Fixture.</b> The exact {@code LLMYesNoFormatForfeitTest} harness: a real duel
 * with the provider ladder stubbed by a script, so corrections are counted exactly as
 * production counts them. Pre-fix every label leg fails with 3 calls, a
 * {@code llm_format_forfeit} end reason and a lost seat.</p>
 */
public class LLMYesNoLabelAnswerTest {

    private static final String QUESTION = "Untap Forsaken Crossroads instead of scrying 1?";
    private static final String TRUE_LABEL = "Heads";
    private static final String FALSE_LABEL = "Tails";

    /** The live off-format answer shape: reasoning instead of one word. */
    private static final String PROSE = "Let me think about this. The land is already untapped, "
            + "so scrying looks better, but I would rather keep the option open.";

    /** LLM seat driven by a fixed answer script through the real retry/validator ladder. */
    private static final class ScriptedYesNoPlayer extends LLMPlayer {

        private final Deque<String> answers = new ArrayDeque<>();
        private final List<String> prompts = new ArrayList<>();
        private final List<String> promptTypes = new ArrayList<>();

        ScriptedYesNoPlayer(String name, String... script) {
            super(name, RangeOfInfluence.ONE, 0);
            for (String answer : script) {
                answers.add(answer);
            }
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(1)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
        }

        /** No init-time network probes: the script stubs the ladder below. */
        @Override
        protected boolean isTestHarness() {
            return true;
        }

        @Override
        protected LLMResponse chatAndRecordWithRetryWithEffort(String prompt, String compactSummary,
                                                               String promptType, Integer turn,
                                                               String phaseStep, String effortOverride) {
            prompts.add(prompt);
            promptTypes.add(promptType);
            String answer = answers.isEmpty() ? PROSE : answers.poll();
            return new LLMResponse("stub thinking", answer);
        }

        int calls() {
            return prompts.size();
        }

        String promptAt(int index) {
            return prompts.get(index);
        }

        String promptTypeAt(int index) {
            return promptTypes.get(index);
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

    /** Reproduce {@code GameImpl.init}'s pre-game window (fills {@code inRange}). */
    private static void openPreGameWindow(Game game) {
        for (Player player : game.getPlayers().values()) {
            player.beginTurn(game);
        }
    }

    private static boolean ask(Game game, ScriptedYesNoPlayer llm) {
        return llm.chooseUse(Outcome.Benefit, QUESTION, null,
                TRUE_LABEL, FALSE_LABEL, null, game);
    }

    /**
     * The reported defect: the model answers with the label the prompt displayed on
     * its YES line. Pre-fix: 3 model calls, {@code llm_format_forfeit}, seat lost.
     */
    @Test
    public void displayedTrueLabelIsAcceptedAsYes() {
        Game game = newGame();
        ScriptedYesNoPlayer llm = new ScriptedYesNoPlayer("LLM seat", TRUE_LABEL);
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        boolean answer = ask(game, llm);

        Assert.assertTrue("the displayed true label must mean YES", answer);
        Assert.assertEquals("a displayed label is in-format: no correction call", 1, llm.calls());
        Assert.assertNull("an accepted label records no end reason", game.getState().getEndReason());
        Assert.assertFalse("the seat must not forfeit", llm.hasLost());
        Assert.assertFalse("the game must not end on a good answer", game.hasEnded());

        String prompt = llm.promptAt(0);
        Assert.assertTrue("the prompt displays the true label:\n" + prompt,
                prompt.contains("YES: " + TRUE_LABEL));
        Assert.assertTrue("the prompt displays the false label:\n" + prompt,
                prompt.contains("NO: " + FALSE_LABEL));
        Assert.assertTrue("the closing instruction must allow the displayed label:\n" + prompt,
                prompt.contains("or the matching displayed option label"));
    }

    /** The false label maps to NO (pre-fix: forfeit, exactly like the true-label leg). */
    @Test
    public void displayedFalseLabelIsAcceptedAsNo() {
        Game game = newGame();
        ScriptedYesNoPlayer llm = new ScriptedYesNoPlayer("LLM seat", FALSE_LABEL);
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        boolean answer = ask(game, llm);

        Assert.assertFalse("the displayed false label must mean NO", answer);
        Assert.assertEquals("a displayed label is in-format: no correction call", 1, llm.calls());
        Assert.assertNull("an accepted label records no end reason", game.getState().getEndReason());
        Assert.assertFalse("the seat must not forfeit", llm.hasLost());
    }

    /** Acceptance is trimmed and case-insensitive, like the yes/no words it joins. */
    @Test
    public void labelMatchingIsCaseInsensitiveAndTrimmed() {
        Game game = newGame();
        ScriptedYesNoPlayer llm = new ScriptedYesNoPlayer("LLM seat", "  hEaDs  ");
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        boolean answer = ask(game, llm);

        Assert.assertTrue("case/whitespace must not change the answer", answer);
        Assert.assertEquals("an in-format label takes exactly one call", 1, llm.calls());
        Assert.assertNull(game.getState().getEndReason());
    }

    /** Plain yes/no stays accepted when labels are shown (no regression). */
    @Test
    public void plainYesNoStillAcceptedWhenLabelsAreShown() {
        Game game = newGame();
        ScriptedYesNoPlayer llm = new ScriptedYesNoPlayer("LLM seat", "no");
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPreGameWindow(game);

        boolean answer = ask(game, llm);

        Assert.assertFalse("the literal word 'no' still means NO", answer);
        Assert.assertEquals(1, llm.calls());
        Assert.assertNull(game.getState().getEndReason());
    }

    /**
     * Strict path intact: prose is still corrected twice and then forfeits. Accepting
     * the displayed labels must not turn the prompt into a permissive one.
     */
    @Test
    public void genuinelyMalformedAnswerStillForfeits() {
        Game game = newGame();
        ScriptedYesNoPlayer llm = new ScriptedYesNoPlayer("LLM seat", PROSE, PROSE, PROSE);
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        addPlayer(game, llm);
        addPlayer(game, opponent);
        openPreGameWindow(game);

        boolean answer = ask(game, llm);

        Assert.assertFalse("a forfeit returns the engine's benign decline", answer);
        Assert.assertEquals("one ask + exactly TWO explicit nudges, no more", 3, llm.calls());
        Assert.assertEquals("the second call is the format correction",
                "yesno-corrected", llm.promptTypeAt(1));
        Assert.assertEquals("the forfeit records its own reason",
                GameEndReason.LLM_FORMAT_FORFEIT, game.getState().getEndReason());
        Assert.assertTrue("the offending seat records a REAL loss", llm.hasLost());
        Assert.assertTrue("the opponent wins outright", opponent.hasWon());
    }
}
