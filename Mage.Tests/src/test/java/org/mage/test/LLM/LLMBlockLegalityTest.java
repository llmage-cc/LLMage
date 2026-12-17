package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.cards.s.SilvercoatLion;
import mage.cards.w.WindDrake;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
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
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Block declarations must be semantically validated, not silently filtered.
 *
 * <p>Defect (seen in one live game, game 2): the model answered
 * {@code 3->4, 4->5, 1->1, 2->3} against two flying {@code Drone Token}s with
 * non-flying Ocelot Pride / Cat Token. {@code selectBlockers} parsed the answer,
 * then {@code continue}d over every pair that failed {@code isTapped()} or
 * {@code canBlock()}. Nothing was declared for those pairs, nothing was logged as
 * an error, and the transcript recorded {@code Drone Token (1/1) unblocked} — the
 * model believed it had blocked and planned around a board that did not exist.
 *
 * <p>Policy pinned here:
 * <ol>
 *   <li>A fully legal declaration is declared exactly as answered, one model call.</li>
 *   <li>A syntactically valid but illegal pair (a ground creature declared on a
 *       flyer) triggers a bounded correction prompt that names the exact illegal
 *       pair and the original prompt; the corrected answer is then honored.</li>
 *   <li>An out-of-range index is the same class of illegal pair — corrected, never
 *       dropped with a {@code continue}.</li>
 *   <li>A seat that repeats an illegal declaration forfeits loudly with
 *       {@link GameEndReason#LLM_FAILURE}; no partial block is declared, and no
 *       technical winner is produced.</li>
 * </ol>
 *
 * <p>Focused fixture: a real two-seat duel with one attacker in combat and one
 * blocker on the defending LLM's battlefield. The provider ladder is scripted
 * through the protected call seam, so every answer and every correction prompt is
 * deterministic and offline.
 */
public class LLMBlockLegalityTest {

    private static final String WIND_DRAKE = "Wind Drake";
    private static final String LION = "Silvercoat Lion";

    /** LLM seat driven by a fixed answer script; records every prompt it is asked. */
    private static final class ScriptedBlockPlayer extends LLMPlayer {

        private final Deque<String> answers = new ArrayDeque<>();
        private final List<String> prompts = new ArrayList<>();
        private final List<String> promptTypes = new ArrayList<>();

        ScriptedBlockPlayer(String name, String... script) {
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
            Assert.assertFalse("scripted model answer missing for prompt type " + promptType
                    + " — the seat was asked more times than the script allows", answers.isEmpty());
            return new LLMResponse("stub thinking", answers.poll());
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

        int unscriptedAnswersLeft() {
            return answers.size();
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

    private static void putPermanent(Game game, Player controller, Card card) {
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(new PutToBattlefieldInfo(card, false)),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
    }

    /**
     * Combat's defender set is filled by the declare-attackers step; the focused
     * fixture registers the defending player directly (same shape as
     * {@code LLMTargetChoiceTerminalSeatTest}), then joins the attack.
     */
    private static void registerDefenderAndAttack(Game game, Player defender, Card attackerCard)
            throws Exception {
        java.lang.reflect.Field defenders = mage.game.combat.Combat.class
                .getDeclaredField("defenders");
        defenders.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Set<UUID> defenderIds = (java.util.Set<UUID>) defenders.get(game.getCombat());
        defenderIds.add(defender.getId());
        Assert.assertTrue("fixture precondition: the attacker joined combat",
                game.getCombat().addAttackerToCombat(attackerCard.getId(), defender.getId(), game));
    }

    private static Card windDrake(Player owner) {
        return new WindDrake(owner.getId(),
                new CardSetInfo(WIND_DRAKE, "TEST", "1", Rarity.COMMON));
    }

    private static Card lion(Player owner) {
        return new SilvercoatLion(owner.getId(),
                new CardSetInfo(LION, "TEST", "1", Rarity.COMMON));
    }

    private static Game combatGame(ScriptedBlockPlayer llm, StubPlayer opponent,
                                   Card attackerCard, Card blockerCard) throws Exception {
        Game game = newGame();
        addPlayer(game, llm);
        addPlayer(game, opponent);
        openPreGameWindow(game);
        // The priority loop has started: this is a MID-GAME combat declaration.
        game.getState().setPriorityPlayerId(llm.getId());
        putPermanent(game, opponent, attackerCard);
        putPermanent(game, llm, blockerCard);
        registerDefenderAndAttack(game, llm, attackerCard);
        return game;
    }

    /** Case 1: a fully legal pair is declared exactly as answered, one call. */
    @Test
    public void legalBlockIsDeclaredAsAnswered() throws Exception {
        ScriptedBlockPlayer llm = new ScriptedBlockPlayer("LLM seat", "1->1");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Card attacker = windDrake(opponent);
        Card blocker = windDrake(llm);
        Game game = combatGame(llm, opponent, attacker, blocker);

        llm.selectBlockers(null, game, llm.getId());

        Assert.assertEquals("a legal declaration costs exactly one model call", 1, llm.calls());
        Assert.assertEquals("the first call is the ordinary blockers prompt",
                "blockers", llm.promptTypeAt(0));
        Assert.assertTrue("the flying blocker must be declared against the flyer",
                game.getCombat().findGroup(attacker.getId()).getBlockers()
                        .contains(blocker.getId()));
        Assert.assertEquals("exactly one block was declared", 1,
                game.getCombat().getBlockers().size());
        Assert.assertNull("no end reason on a legal block", game.getState().getEndReason());
        Assert.assertFalse("the seat must not forfeit", llm.hasLost());
    }

    /**
     * Case 2: a non-flyer declared on a flyer is illegal. The model is re-asked
     * with the exact pair; its corrected "none" is honored and nothing is declared.
     */
    @Test
    public void nonFlyerOnFlyerIsCorrectedNotSilentlyDropped() throws Exception {
        ScriptedBlockPlayer llm = new ScriptedBlockPlayer("LLM seat", "1->1", "none");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Card attacker = windDrake(opponent);
        Card blocker = lion(llm);
        Game game = combatGame(llm, opponent, attacker, blocker);

        llm.selectBlockers(null, game, llm.getId());

        Assert.assertEquals("the illegal pair must trigger exactly one legality correction",
                2, llm.calls());
        Assert.assertEquals("the first call is the ordinary blockers prompt",
                "blockers", llm.promptTypeAt(0));
        Assert.assertEquals("the second call is the legality correction",
                "blockers-legality", llm.promptTypeAt(1));

        String correction = llm.promptAt(1);
        Assert.assertTrue("the correction must list the exact illegal pair, got: " + correction,
                correction.contains("These declared blocks are ILLEGAL:")
                        && correction.contains("- 1->1: " + LION + " cannot block " + WIND_DRAKE));
        Assert.assertTrue("the correction must say why the pair is illegal, got: " + correction,
                correction.toLowerCase().contains("cannot block"));
        Assert.assertTrue("the correction must carry the original decision prompt, got: " + correction,
                correction.contains("=== ORIGINAL DECISION PROMPT ===")
                        && correction.contains("--- Your Available Blockers ---"));

        Assert.assertTrue("nothing may be declared from an illegal pair",
                game.getCombat().getBlockers().isEmpty());
        Assert.assertNull("a corrected legal answer records no end reason",
                game.getState().getEndReason());
        Assert.assertFalse("the seat recovered, so it must not forfeit", llm.hasLost());
        Assert.assertEquals("both scripted answers were consumed", 0,
                llm.unscriptedAnswersLeft());
    }

    /**
     * Case 3: an out-of-range attacker index is illegal too — re-asked with the
     * exact pair, then the corrected legal block is declared.
     */
    @Test
    public void outOfRangeIndexIsCorrectedNotSilentlyDropped() throws Exception {
        ScriptedBlockPlayer llm = new ScriptedBlockPlayer("LLM seat", "1->7", "1->1");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Card attacker = lion(opponent);
        Card blocker = lion(llm);
        Game game = combatGame(llm, opponent, attacker, blocker);

        llm.selectBlockers(null, game, llm.getId());

        Assert.assertEquals("an out-of-range pair must trigger exactly one legality correction",
                2, llm.calls());
        String correction = llm.promptAt(1);
        Assert.assertTrue("the correction must list the exact illegal pair and why, got: " + correction,
                correction.contains("These declared blocks are ILLEGAL:")
                        && correction.contains("- 1->7: attacker index 7 is out of range"));

        Assert.assertTrue("the corrected legal block must be declared",
                game.getCombat().findGroup(attacker.getId()).getBlockers()
                        .contains(blocker.getId()));
        Assert.assertNull("a corrected legal answer records no end reason",
                game.getState().getEndReason());
        Assert.assertFalse("the seat recovered, so it must not forfeit", llm.hasLost());
    }

    /**
     * Case 4: a seat that repeats the illegal declaration forfeits loudly. Nothing
     * is declared, the end reason is {@code llm_failure}, and the opponent wins
     * through the engine's ordinary concede unwind (no random technical winner).
     */
    @Test
    public void repeatedIllegalBlockForfeitsTheSeatWithoutDeclaringAnything() throws Exception {
        ScriptedBlockPlayer llm = new ScriptedBlockPlayer("LLM seat", "1->1", "1->1");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Card attacker = windDrake(opponent);
        Card blocker = lion(llm);
        Game game = combatGame(llm, opponent, attacker, blocker);

        llm.selectBlockers(null, game, llm.getId());

        Assert.assertEquals("one ask + exactly one bounded legality correction, no more",
                2, llm.calls());
        Assert.assertEquals("the scripted illegal answers were consumed", 0,
                llm.unscriptedAnswersLeft());
        Assert.assertTrue("no partial or phantom block may be declared",
                game.getCombat().getBlockers().isEmpty());
        Assert.assertEquals("the forfeit must be recorded as the seat's LLM failure",
                GameEndReason.LLM_FAILURE, game.getState().getEndReason());

        ((mage.game.GameImpl) game).checkConcede();
        ((mage.game.GameImpl) game).checkIfGameIsOver();

        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the offending seat loses", llm.hasLost());
        Assert.assertTrue("the opponent wins — no technical winner", opponent.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
    }
}
