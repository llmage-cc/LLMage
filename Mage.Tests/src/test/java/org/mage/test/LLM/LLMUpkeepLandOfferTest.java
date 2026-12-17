package org.mage.test.LLM;

import mage.abilities.ActivatedAbility;
import mage.abilities.PlayLandAbility;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.player.llm.LLMPlayer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.List;

/**
 * "Play land" offered during the upkeep and then rejected by the engine.
 *
 * <p>Observed on turn 4 upkeep: the prompt header read
 * {@code Turn: 4 | Phase: Beginning | Step: Upkeep} and the menu held
 * {@code 1. Play land: Boseiju, Who Endures} next to
 * {@code 2. Activate: Boseiju, Who Endures — Channel}. The seat picked 1 and the
 * engine rejected it.
 *
 * <p>Rule 305.6 / 116.2a: a land can be played only during a main phase of its
 * controller's turn while the stack is empty — {@code PlayLandAbility.canActivate}
 * enforces exactly that ({@code Mage/src/main/java/mage/abilities/PlayLandAbility.java:47-51}).
 * The engine was right to say no. The defect is in the seat's menu: the hand
 * land-play entry is gated on {@code canPlayLand()} (land-drop budget only) and
 * on {@code playables.getPlayableAmount(cardId) > 0} — which is the card's
 * aggregate playability, not the land play's. Boseiju's Channel is a hand
 * activated ability and legal in an upkeep, so the card reads "playable" and the
 * land drop is advertised with it.
 *
 * <p>No live model calls: the stub answers "0" (pass priority).
 */
public class LLMUpkeepLandOfferTest extends CardTestPlayerBaseLLM {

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
            // Stub after reconnect (reconnect replaces the client wholesale).
            llmPlayer.injectTestClient(new PassLLMClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /** Answers "0" (pass priority) to everything — no network. */
    static class PassLLMClient extends mage.player.llm.LLMClient {
        PassLLMClient(mage.player.llm.LLMConfig config) { super(config); }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            return new mage.player.llm.LLMResponse("stub", "0");
        }
    }

    private static LLMPlayer llm(TestPlayer p) {
        return (LLMPlayer) p.getComputerPlayer();
    }

    private static boolean offersLandPlay(List<String> actions) {
        return actions.stream().anyMatch(a -> a.equals("Play land: Boseiju, Who Endures"));
    }

    private static boolean offersChannel(List<String> actions) {
        return actions.stream().anyMatch(a -> a.startsWith("Activate:")
                && a.contains("Boseiju, Who Endures") && a.contains("Channel"));
    }

    /** Engine + seat diagnosis printed with a failure: what the engine says is playable. */
    private static String diagnosis(TestPlayer p, mage.game.Game game) {
        StringBuilder diag = new StringBuilder();
        for (Card c : p.getHand().getCards(game)) {
            if (!c.isLand(game)) {
                continue;
            }
            diag.append(" [hand land ").append(c.getName())
                    .append(": aggregatePlayableAmount=")
                    .append(p.getPlayableObjects(game, Zone.ALL).getPlayableAmount(c.getId()));
            boolean engineAllowsLandPlay = false;
            for (ActivatedAbility ability : llm(p).getPlayable(game, true, Zone.HAND, false)) {
                if (ability instanceof PlayLandAbility
                        && (c.getId().equals(ability.getSourceId())
                            || c.getMainCard().getId().equals(ability.getSourceId()))) {
                    engineAllowsLandPlay = true;
                }
            }
            diag.append(" engineOffersLandPlay=").append(engineAllowsLandPlay).append("]");
        }
        return diag.toString();
    }

    /**
     * THE BUG: Boseiju, Who Endures is in hand and its Channel ability is legal
     * (so the card is "playable" as an object), but it is the controller's
     * upkeep — the land drop itself is not legal (rule 305.6). The entry must
     * not be offered.
     */
    @Test
    public void landPlayNotOfferedDuringUpkeep() {
        addCard(Zone.HAND, playerA, "Boseiju, Who Endures", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 2);
        // A legal Channel target: the engine only surfaces an activated ability
        // when a target can actually be chosen.
        addCard(Zone.BATTLEFIELD, playerB, "Hallowed Fountain", 1);

        runCode("snapshot the upkeep action list", 1, PhaseStep.UPKEEP, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("fixture: Boseiju's Channel is legal in an upkeep with {1}{G} up"
                                    + " and a nonbasic land to destroy — it must be on the menu, got: "
                                    + actions,
                            offersChannel(actions));
                    Assert.assertFalse("a land can be played only in a main phase of its controller's"
                                    + " turn with an empty stack (rule 305.6); PlayLandAbility.canActivate"
                                    + " says so. The upkeep menu must not offer \"Play land: Boseiju, Who"
                                    + " Endures\" — the engine will reject it exactly as it did in"
                                    + " the reproduced game." + diagnosis(playerA, game) + " Offered: "
                                    + actions,
                            offersLandPlay(actions));
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();
    }

    /**
     * POSITIVE CONTROL: in the precombat main of the same turn the same land
     * drop IS legal, so the entry must be offered. This keeps the negative
     * assertion above non-vacuous (it proves the enumeration path reaches the
     * hand land play at all).
     */
    @Test
    public void landPlayStillOfferedInPrecombatMain() {
        addCard(Zone.HAND, playerA, "Boseiju, Who Endures", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 2);
        addCard(Zone.BATTLEFIELD, playerB, "Hallowed Fountain", 1);

        runCode("snapshot the main-phase action list", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("in the precombat main the hand land drop is legal and must stay"
                                    + " offered" + diagnosis(playerA, game) + " Offered: " + actions,
                            offersLandPlay(actions));
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }
}
