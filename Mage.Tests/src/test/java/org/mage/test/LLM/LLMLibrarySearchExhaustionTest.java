package org.mage.test.LLM;

import mage.abilities.ActivatedAbility;
import mage.abilities.common.FetchLandActivatedAbility;
import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.decks.Deck;
import mage.cards.t.Taiga;
import mage.cards.w.WoodedFoothills;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.Rarity;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.GameEndReason;
import mage.game.GameImpl;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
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
 * Pins the fetch/search exhaustion policy (observed in one benchmark run, exchanges 6–11):
 * a library search must never resolve EMPTY after the
 * model exhausted its bounded card-name corrections.
 *
 * <p><b>Defect.</b> {@code LLMPlayer.presentLargeCardTargetChoice} (used for a
 * library of more than 50 cards, which is exactly a fetchland's deck) retried
 * an unrecognized card name twice, then returned
 * {@code target.isChosen(game) && !target.getTargets().isEmpty()} → false. The
 * engine took that as "the searcher found nothing", sacrificed Wooded
 * Foothills, shuffled, and placed no land: T2 ended at zero lands. The
 * retry prompt also said "Choose from the available cards listed above" while
 * sending only the error text — the exact available list was never in front of
 * the model.
 *
 * <p><b>Policy pinned here.</b>
 * <ol>
 *   <li>A valid exact name still completes the search with no retry (unchanged).</li>
 *   <li>One unrecognized name is corrected through the bounded re-prompt, and
 *       every re-prompt carries the exact available card list.</li>
 *   <li>Three unrecognized answers forfeit the seat through the engine's own
 *       concede unwind with {@link GameEndReason#LLM_FORMAT_FORFEIT}: a real
 *       loss for the searching seat, the opponent is the ordinary winner, and
 *       no technical winner is picked. The search does not resolve empty while
 *       the game continues.</li>
 * </ol>
 *
 * <p><b>Fixture.</b> A real {@code TwoPlayerDuel} whose LLM seat owns a
 * {@link WoodedFoothills} on the battlefield and a 53-card library of
 * {@link Taiga} (so the free-text, large-search prompt is used). The fetch
 * ability is activated (costs paid) and its real
 * {@code SearchLibraryPutInPlayEffect} is resolved; a stub client scripts
 * the card names. No network, no game loop.
 */
public class LLMLibrarySearchExhaustionTest {

    private static final int LIBRARY_SIZE = 53;
    private static final String ABSENT_NAME = "Forest";       // not in the library
    private static final String AVAILABLE_NAME = "Taiga"; // Mountain+Forest, no enters-the-battlefield choice

    /** Records every prompt and answers the fetch search from a script. */
    private static final class SearchStubClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        private final Deque<String> answers = new ArrayDeque<>();

        SearchStubClient(LLMConfig config, String... script) {
            super(config);
            Collections.addAll(answers, script);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            prompts.add(fullPrompt);
            // Keep the last scripted answer once the queue is drained.
            String answer = answers.size() > 1 ? answers.poll() : answers.peek();
            return new LLMResponse("stub thinking", answer);
        }
    }

    /** LLM seat with a stub client and no init-time network probes. */
    private static final class SearchPlayer extends LLMPlayer {
        SearchPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("stub-model")
                    .temperature(0.0)
                    .timeoutSeconds(1)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
        }

        @Override
        protected boolean isTestHarness() {
            return true;
        }

        void injectClient(LLMClient stub) {
            this.client = stub;
        }
    }

    private static Deck landDeck(UUID playerId) {
        Deck deck = new Deck();
        for (int i = 0; i < LIBRARY_SIZE; i++) {
            deck.getCards().add(new Taiga(playerId,
                    new CardSetInfo("Taiga", "TEST", "1", Rarity.RARE)));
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
        Deck deck = landDeck(player.getId());
        game.loadCards(deck.getCards(), player.getId());
        game.addPlayer(player, deck);
    }

    /**
     * Reproduce the started-priority window without running the game loop.
     * beginTurn fills each player's range set (hasPlayerInRange throws when it
     * is empty, and the concede unwind reads every seat through getOpponents).
     */
    private static void openPriorityWindow(Game game, Player player) {
        for (Player seat : game.getPlayers().values()) {
            seat.beginTurn(game);
        }
        game.getState().setPriorityPlayerId(player.getId());
    }

    /** Put one permanent onto the battlefield (the harness's own cheat path). */
    private static void putPermanent(Game game, Player controller, Card card) {
        game.cheat(controller.getId(), Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(new PutToBattlefieldInfo(card, false)),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
    }

    private static ActivatedAbility fetchAbility(Game game, UUID playerId) {
        Permanent fetchland = game.getBattlefield().getAllActivePermanents(playerId).stream()
                .filter(p -> p.getName().equals("Wooded Foothills"))
                .findFirst().orElse(null);
        Assert.assertNotNull("setup: the fetchland must be on the battlefield", fetchland);
        ActivatedAbility ability = (ActivatedAbility) fetchland.getAbilities(game).stream()
                .filter(a -> a instanceof FetchLandActivatedAbility)
                .findFirst().orElse(null);
        Assert.assertNotNull("setup: the fetchland must expose its search ability", ability);
        return ability;
    }

    /** Drive the engine's ordinary concede unwind (what the priority loop does next). */
    private static void unwindConcede(Game game) {
        ((GameImpl) game).checkConcede();
        ((GameImpl) game).checkIfGameIsOver();
    }

    private static long battlefieldLands(Game game, UUID playerId, String name) {
        return game.getBattlefield().getAllActivePermanents(playerId).stream()
                .filter(p -> p.getName().equals(name))
                .count();
    }

    /** Build the fixture, activate + resolve the fetch, and return the stub. */
    private static SearchStubClient runFetchSearch(Game game, SearchPlayer llm,
                                                   String... script) {
        llm.reconnect();
        SearchStubClient stub = new SearchStubClient(llm.getLLMConfig(), script);
        llm.injectClient(stub);
        addPlayer(game, llm);
        addPlayer(game, new StubPlayer("Opponent", RangeOfInfluence.ONE));
        openPriorityWindow(game, llm);

        Assert.assertEquals("setup: the library must exceed the 50-card free-text threshold",
                LIBRARY_SIZE, game.getPlayer(llm.getId()).getLibrary().size());

        Card fetchland = new WoodedFoothills(llm.getId(),
                new CardSetInfo("Wooded Foothills", "TEST", "1", Rarity.RARE));
        putPermanent(game, llm, fetchland);

        // Activate the real fetch ability (pays tap/life/sacrifice) and resolve
        // its search effect. PlayerImpl.activateAbility's sorcery-timing gate is
        // bypassed: this fixture has no turn loop, but the ability object, its
        // costs and its SearchLibraryPutInPlayEffect are the live ones.
        ActivatedAbility fetch = fetchAbility(game, llm.getId());
        fetch.setControllerId(llm.getId());
        // No game.start() in this fixture, so give the seats a real life total
        // (PlayerImpl's default is 0 until GameImpl.start sets it) — the fetch's
        // pay-1-life cost must be payable.
        llm.setLife(20, game, null);
        Assert.assertTrue("setup: the fetchland costs must be payable", fetch.activate(game, false));
        Assert.assertEquals("setup: the fetchland is sacrificed as a cost",
                Zone.GRAVEYARD, game.getState().getZone(fetchland.getId()));

        // Resolve the real search effect: the LLM is asked for the card name.
        // Re-assert the priority seat: the fixture has no priority loop, and
        // concede() reads state.getPriorityPlayerId() to decide whether it can
        // queue the loss (null would take the "game not started" path).
        game.getState().setPriorityPlayerId(llm.getId());
        Assert.assertTrue("setup: the fetch search must resolve", fetch.resolve(game));
        return stub;
    }

    @Test
    public void validFetchNameStillFindsTheLand() {
        Game game = newGame();
        SearchPlayer llm = new SearchPlayer("LLM seat");
        SearchStubClient stub = runFetchSearch(game, llm, AVAILABLE_NAME);

        Assert.assertEquals("a valid name must complete the search without a retry",
                1, stub.prompts.size());
        Assert.assertEquals("the named land must be on the battlefield",
                1, battlefieldLands(game, llm.getId(), AVAILABLE_NAME));
        Assert.assertNull("a valid search must not record an end reason",
                game.getState().getEndReason());
        Assert.assertFalse("a valid search must not end the game", game.hasEnded());
        Assert.assertFalse("a valid search must not lose the seat", llm.hasLost());
    }

    @Test
    public void oneCorrectionAfterAnAbsentNameFindsTheLand() {
        Game game = newGame();
        SearchPlayer llm = new SearchPlayer("LLM seat");
        SearchStubClient stub = runFetchSearch(game, llm, ABSENT_NAME, AVAILABLE_NAME);

        Assert.assertEquals("one initial prompt plus exactly one correction",
                2, stub.prompts.size());
        String retry = stub.prompts.get(1);
        Assert.assertTrue("the correction prompt must name the rejected card:\n" + retry,
                retry.contains(ABSENT_NAME));
        Assert.assertTrue("the correction prompt must carry the exact available list:\n" + retry,
                retry.contains("AVAILABLE CARDS") && retry.contains(AVAILABLE_NAME));

        Assert.assertEquals("the corrected land must be on the battlefield",
                1, battlefieldLands(game, llm.getId(), AVAILABLE_NAME));
        Assert.assertNull("a corrected search must not record an end reason",
                game.getState().getEndReason());
        Assert.assertFalse("a corrected search must not lose the seat", llm.hasLost());
    }

    @Test
    public void exhaustedInvalidNamesForfeitInsteadOfResolvingAnEmptySearch() {
        Game game = newGame();
        SearchPlayer llm = new SearchPlayer("LLM seat");
        SearchStubClient stub = runFetchSearch(game, llm, ABSENT_NAME);

        // THE PIN (checked first: this is the defect the test must fail on):
        // the engine must not continue with an empty search. The seat forfeits
        // with llm_format_forfeit; the opponent is the ordinary winner.
        Assert.assertEquals("an exhausted library search must forfeit the seat",
                GameEndReason.LLM_FORMAT_FORFEIT, game.getState().getEndReason());
        Assert.assertTrue("the forfeiting seat must be marked lost",
                llm.hasLost());
        Assert.assertEquals("no land may be put onto the battlefield by an empty search",
                0, battlefieldLands(game, llm.getId(), AVAILABLE_NAME));

        // The stub named an absent card on every attempt: exactly three prompts
        // (initial + two bounded corrections), each carrying the available list.
        Assert.assertEquals("the search must be re-prompted exactly three times",
                3, stub.prompts.size());
        for (int i = 0; i < stub.prompts.size(); i++) {
            Assert.assertTrue("prompt " + i + " must carry the exact available list:\n"
                            + stub.prompts.get(i),
                    stub.prompts.get(i).contains("AVAILABLE CARDS")
                            && stub.prompts.get(i).contains(AVAILABLE_NAME));
        }
        Assert.assertTrue("the correction prompts must name the rejected card:\n"
                        + stub.prompts.get(1),
                stub.prompts.get(1).contains(ABSENT_NAME)
                        && stub.prompts.get(2).contains(ABSENT_NAME));

        unwindConcede(game);

        Assert.assertTrue("the game must have ended", game.hasEnded());
        Assert.assertTrue("the forfeiting seat loses", llm.hasLost());
        Assert.assertFalse("the forfeiting seat must not be credited a win", llm.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", llm.hasQuit());
        Player opponent = game.getPlayers().values().stream()
                .filter(p -> p.getName().equals("Opponent"))
                .findFirst().orElse(null);
        Assert.assertNotNull("the opponent seat must still be in the game", opponent);
        Assert.assertTrue("the opponent wins — no random technical winner", opponent.hasWon());
        Assert.assertFalse("a forfeit is not a quit (save shape: quit:false)", opponent.hasQuit());
    }
}
