package org.mage.test.LLM;

import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.basiclands.Forest;
import mage.cards.g.GrizzlyBears;
import mage.cards.decks.Deck;
import mage.cards.s.SilvercoatLion;
import mage.constants.MultiplayerAttackOption;
import mage.constants.Rarity;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
import mage.game.TwoPlayerDuel;
import mage.game.combat.Combat;
import mage.game.mulligan.MulliganType;
import mage.game.permanent.PermanentImpl;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.players.Player;
import mage.players.StubPlayer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * {@code Attacked with N creatures ()} must name the declared
 * attackers.
 *
 * <p><b>Defect.</b> The {@code "all"} attack branch logged the names by
 * re-filtering {@code availableAttackers} with {@code canAttack} AFTER
 * {@code declareAttacker} had tapped each attacker, so the re-filter produced an
 * empty list while {@code declared > 0}: 12 real lines in 5 game directories of
 * one 8-model run, including "36 creatures ()". The explicit-declaration
 * path already collects the names inside its declaration loop.</p>
 *
 * <p><b>Contract.</b> The {@code "all"} branch collects each declared attacker's
 * name at declaration time and logs that list, so the number of names matches
 * the declared count.</p>
 *
 * <p>Offline: a focused mid-game fixture drives the real
 * {@code selectAttackers} ("all" from a stub provider) with two distinct
 * creatures. Pre-fix the self-log line is
 * {@code Attacked with 2 creatures ()} — the names assertion is RED.</p>
 */
public class LLMAttackAllNamesLogTest {

    /** Stub provider: every decision is the "all attackers" answer. */
    private static final class AllAttackClient extends LLMClient {
        AllAttackClient(LLMConfig config) {
            super(config);
        }

        private LLMResponse answer() {
            return new LLMResponse("stub thinking", "all");
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answer();
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answer();
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answer();
        }
    }

    /** LLM seat that answers "all" to the attacker prompt. */
    private static final class AllAttackPlayer extends TestLLMPlayer {
        AllAttackPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(5)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            reconnect();
            injectTestClient(new AllAttackClient(getLLMConfig()));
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

    private static Game midGame(LLMPlayer llm, StubPlayer opponent) {
        Game game = newGame();
        addPlayer(game, llm);
        addPlayer(game, opponent);
        openPreGameWindow(game);
        game.getState().setPriorityPlayerId(llm.getId());
        return game;
    }

    @Test
    public void allAttackLogsBothDeclaredCreatureNames() throws Exception {
        AllAttackPlayer llm = new AllAttackPlayer("LLM seat");
        StubPlayer opponent = new StubPlayer("Opponent", RangeOfInfluence.ONE);
        Game game = midGame(llm, opponent);

        Card lion = new SilvercoatLion(llm.getId(),
                new CardSetInfo("Silvercoat Lion", "TEST", "1", Rarity.COMMON));
        Card bears = new GrizzlyBears(llm.getId(),
                new CardSetInfo("Grizzly Bears", "TEST", "1", Rarity.COMMON));
        putPermanent(game, llm, lion);
        putPermanent(game, llm, bears);
        // The cheat path does not run beginTurn for these permanents; make them
        // legal attackers so selectAttackers reaches the declaration loop.
        ((PermanentImpl) game.getPermanent(lion.getId())).removeSummoningSickness();
        ((PermanentImpl) game.getPermanent(bears.getId())).removeSummoningSickness();

        // Combat's defender set is filled by the combat step; the focused fixture
        // registers the defending player directly (same harness trick as
        // LLMLadderForfeitTest).
        Field defenders = Combat.class.getDeclaredField("defenders");
        defenders.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<UUID> defenderIds = (Set<UUID>) defenders.get(game.getCombat());
        defenderIds.add(opponent.getId());

        Assert.assertEquals("fixture precondition: both creatures are legal attackers",
                2, llm.getAvailableAttackers(game).size());

        llm.selectAttackers(game, llm.getId());

        Assert.assertEquals("both creatures must be declared", 2,
                game.getCombat().getAttackers().size());

        List<String> selfLog = llm.selfLogForTest();
        String attackLine = null;
        for (String line : selfLog) {
            if (line.contains("Attacked with")) {
                attackLine = line;
                break;
            }
        }
        Assert.assertNotNull("the attack must be recorded in the decision self-log; selfLog=" + selfLog,
                attackLine);
        Assert.assertTrue("the declared count is two: " + attackLine,
                attackLine.contains("Attacked with 2 creatures"));
        Assert.assertTrue("the first declared attacker's name must be logged: " + attackLine,
                attackLine.contains("Silvercoat Lion"));
        Assert.assertTrue("the second declared attacker's name must be logged: " + attackLine,
                attackLine.contains("Grizzly Bears"));
        Assert.assertFalse("the name list must not be empty after declaration tapped the attackers: "
                + attackLine, attackLine.contains("()"));
    }
}
