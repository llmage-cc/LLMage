package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.decks.Deck;
import mage.choices.Choice;
import mage.choices.ChoiceImpl;
import mage.cards.s.SilvercoatLion;
import mage.constants.MultiplayerAttackOption;
import mage.constants.Outcome;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameImpl;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.game.permanent.PermanentImpl;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;

/**
 * Every non-priority mid-game callback forfeits the seat when
 * the five-rung empty-answer ladder is exhausted.
 *
 * <p>The forfeit policy: "Forfeit the seat: LLM_FAILURE, normal loss save,
 * endReason recorded". Before this unit the ladder throw escaped the callback:
 * inside the priority loop {@code GameImpl.playPriority} auto-restored the state
 * (rollback + log truncation + re-dispatch of the same unanswerable decision),
 * and from a step outside the loop (attack declaration, cleanup discard, a
 * resolution yes/no) it reached {@code GameController.endGameWithError →
 * endWithTechnicalWinner}, which picked the winner by life. The seat must
 * instead record a REAL loss: {@link GameEndReason#LLM_FAILURE}, the opponent as
 * the ordinary winner, both seats {@code quit:false}.
 *
 * <p>Pinned callbacks:
 * <ol>
 *   <li>{@code choose(Outcome, Choice, Game)} (the cleanup-discard family) — the
 *       choose was added at this level, so {@code chooseSmallSet} /
 *       {@code chooseLargeSet} both funnel through it;</li>
 *   <li>{@code chooseUse(...)} mid-game (the pre-game path already forfeited);</li>
 *   <li>{@code selectAttackers} — combat declaration, where the escaping throw
 *       used to end the game as a technical winner by life.</li>
 * </ol>
 *
 * <p>Offline and deterministic: the retry ladder is overridden to raise the
 * exact throw {@code chatAndRecordWithRetryWithEffort} produces after five
 * empty answers, so the tests exercise the CALL-SITE guard without the ladder's
 * sleeps. The ladder's own message/backoff behavior is pinned separately by
 * {@code LLMLadderEscapeProbeTest}; the gate's narrowness (an ordinary
 * local failure still propagates) is pinned here as well.
 */
public class LLMLadderForfeitTest {

    /** Exact throw shape of the exhausted empty-answer ladder (LLMPlayer ~2202). */
    private static final String LADDER_MESSAGE =
            "LLM empty-answer loop survived the full reasoning-effort descent down to 'low'"
                    + " and the thinking-disabled final attempt, 5 attempts.";

    /**
     * LLM seat whose retry ladder is already exhausted. Overriding the protected
     * ladder (not the provider client) keeps the test to one call and removes the
     * five rungs' inter-attempt sleeps; the throw is exactly the one priority()
     * classifies via {@code thrownAfterFullLadder}.
     */
    private static final class LadderExhaustedPlayer extends LLMPlayer {
        private final String failureMessage;

        LadderExhaustedPlayer(String name) {
            this(name, LADDER_MESSAGE);
        }

        LadderExhaustedPlayer(String name, String failureMessage) {
            super(name, RangeOfInfluence.ONE, 0);
            this.failureMessage = failureMessage;
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("ladder-forfeit")
                    .temperature(0.0)
                    .timeoutSeconds(5)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
        }

        /** No init-time network probes. */
        @Override
        protected boolean isTestHarness() {
            return true;
        }

        @Override
        protected LLMResponse chatAndRecordWithRetryWithEffort(String prompt, String compactSummary,
                                                              String promptType, Integer turn,
                                                              String phaseStep, String baseEffortOverride) {
            throw new RuntimeException(failureMessage);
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

    /** Put one permanent onto the battlefield (the harness's own cheat path). */
    private static void putPermanent(Game game, Player controller, Card card) {
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(new PutToBattlefieldInfo(card, false)),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
    }

    private static Card lion(Player owner) {
        return new SilvercoatLion(owner.getId(),
                new CardSetInfo("Silvercoat Lion", "TEST", "1", Rarity.COMMON));
    }

    /** Drive the engine's ordinary concede unwind (what the priority loop does next). */
    private static void unwindConcede(Game game) {
        ((GameImpl) game).checkConcede();
        ((GameImpl) game).checkIfGameIsOver();
    }

    /** Shared fixture: mid-game LLM seat + opponent, return both for asserts. */
    private static Game midGame(LLMPlayer llm, StubPlayer opponent) {
        Game game = newGame();
        addPlayer(game, llm);
        addPlayer(game, opponent);
        openPreGameWindow(game);
        // The priority loop has started: these are MID-GAME callbacks, not the
        // pre-game window (which has its own, older, forfeit guard).
        game.getState().setPriorityPlayerId(llm.getId());
        return game;
    }

    private static void assertForfeitRecorded(Game game, LLMPlayer llm, StubPlayer opponent) {
        unwindConcede(game);

        Assert.assertEquals("the forfeit must be recorded as the seat's LLM failure",
                GameEndReason.LLM_FAILURE, game.getState().getEndReason());
        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the failing seat loses", llm.hasLost());
        Assert.assertFalse("the forfeiting seat must not be credited a win", llm.hasWon());
        Assert.assertTrue("the opponent wins — no random/technical winner", opponent.hasWon());
        Assert.assertFalse("the opponent must not be marked lost", opponent.hasLost());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", opponent.hasQuit());
    }

    /**
     * Cleanup discard (and the rest of the choose-family): the ladder throw must
     * be converted into an LLM_FAILURE forfeit, not escape into
     * {@code GameImpl.playPriority}'s auto-restore.
     */
    @Test
    public void midGameChooseChoiceLadderExhaustionForfeitsTheSeat() {
        LadderExhaustedPlayer llm = new LadderExhaustedPlayer("LLM seat");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Game game = midGame(llm, opponent);

        Choice choice = new ChoiceImpl(true);
        choice.setMessage("Discard a card (cleanup)");
        choice.getChoices().add("Forest");
        choice.getChoices().add("Island");

        boolean chosen;
        try {
            chosen = llm.choose(Outcome.Discard, choice, game);
        } catch (RuntimeException e) {
            Assert.fail("the exhausted ladder escaped choose(Choice) instead of"
                    + " forfeiting the seat (auto-restore / technical winner): " + e);
            return;
        }

        Assert.assertFalse("no choice was made — the seat forfeited instead", chosen);
        assertForfeitRecorded(game, llm, opponent);
    }

    /**
     * Mid-game yes/no decision (resolution "may" ability, Ward, etc.): no legal
     * pass exists, so the exhausted ladder forfeits. The pre-game companion
     * question already behaved this way.
     */
    @Test
    public void midGameChooseUseLadderExhaustionForfeitsTheSeat() {
        LadderExhaustedPlayer llm = new LadderExhaustedPlayer("LLM seat");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Game game = midGame(llm, opponent);

        boolean answer;
        try {
            answer = llm.chooseUse(Outcome.Benefit, "Draw a card?", null, game);
        } catch (RuntimeException e) {
            Assert.fail("the exhausted ladder escaped mid-game chooseUse instead of"
                    + " forfeiting the seat (auto-restore / technical winner): " + e);
            return;
        }

        Assert.assertFalse("no answer was given — the seat forfeited (declined is benign)",
                answer);
        assertForfeitRecorded(game, llm, opponent);
    }

    /**
     * Attack declaration: the measured 2026-11-08 shape. An escaping throw here
     * reached {@code GameController.endGameWithError → endWithTechnicalWinner}
     * and awarded the game by life. The seat must forfeit with LLM_FAILURE.
     */
    @Test
    public void midGameSelectAttackersLadderExhaustionForfeitsTheSeat() throws Exception {
        LadderExhaustedPlayer llm = new LadderExhaustedPlayer("LLM seat");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Game game = midGame(llm, opponent);

        Card attackerCard = lion(llm);
        putPermanent(game, llm, attackerCard);
        // The cheat path does not run beginTurn for the token; make it a legal
        // attacker so selectAttackers reaches the provider call.
        ((PermanentImpl) game.getPermanent(attackerCard.getId())).removeSummoningSickness();

        // Combat's defender set is filled by the combat step; the focused fixture
        // registers the defending player directly (same harness trick as the
        // blocker terminal-seat test).
        Field defenders = mage.game.combat.Combat.class.getDeclaredField("defenders");
        defenders.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<UUID> defenderIds = (Set<UUID>) defenders.get(game.getCombat());
        defenderIds.add(opponent.getId());
        Assert.assertFalse("fixture precondition: the LLM must have a legal attacker",
                llm.getAvailableAttackers(game).isEmpty());

        try {
            llm.selectAttackers(game, llm.getId());
        } catch (RuntimeException e) {
            Assert.fail("the exhausted ladder escaped selectAttackers into"
                    + " GameController.endGameWithError / endWithTechnicalWinner instead of"
                    + " forfeiting the seat: " + e);
        }

        assertForfeitRecorded(game, llm, opponent);
    }

    /**
     * Gate pin: only ladder exhaustion / a terminal provider failure forfeits.
     * An ordinary local parse/assembly RuntimeException still fails fast — the
     * callback rethrows and the game keeps its endReason unset.
     */
    @Test
    public void ordinaryLocalFailureStillPropagates() {
        LadderExhaustedPlayer llm = new LadderExhaustedPlayer("LLM seat",
                "LLM choice: invalid index 99 (valid: 1-2). Answer: '99'");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Game game = midGame(llm, opponent);

        Choice choice = new ChoiceImpl(true);
        choice.setMessage("Discard a card (cleanup)");
        choice.getChoices().add("Forest");
        choice.getChoices().add("Island");

        try {
            llm.choose(Outcome.Discard, choice, game);
            Assert.fail("an ordinary local parse failure is not ladder exhaustion:"
                    + " it must propagate, not forfeit");
        } catch (RuntimeException e) {
            Assert.assertTrue("the propagated failure is the local parse error: " + e,
                    e.getMessage().contains("invalid index 99"));
        }

        Assert.assertNull("a local failure must not record an end reason",
                game.getState().getEndReason());
        Assert.assertFalse("the seat must not be marked lost", llm.hasLost());
        Assert.assertFalse("the game must not have ended", game.hasEnded());
    }
}
