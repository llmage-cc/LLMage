package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hogaak's recast from the graveyard was offered and rejected on turns 14,
 * 16, 18 and 20 of one reported game, although the same cast had worked on
 * turn 10.
 *
 * <p>Hogaak, Arisen Necropolis costs {@code {5}{B/G}{B/G}} with "You can't spend
 * mana to cast this spell" (implemented as a source filter on both mana-cost
 * slots, {@code HogaakArisenNecropolis.java:41-42}) plus convoke and delve, so
 * the only legal payments are creature taps and graveyard exiles. On turn 16
 * Stitcher's Supplier and Dryad Arbor were both untapped and the graveyard held
 * 12 cards — 2 convoke + 5 delve exactly covers the 7 mana.
 *
 * <p>The inherited no-plan tapper in {@code ComputerPlayer.payMana} ignored the
 * source filter and tapped every untapped mana source for mana ManaPool.pay
 * could never spend. It also tapped Dryad Arbor — one of the two convoke
 * bodies — for {@code {G}}; with only Stitcher's Supplier left the payment came
 * up one hybrid pip short and the engine rejected the cast
 * (13 more failure/retry lines). Turn 10 worked only because the freshly
 * fetched Dryad Arbor was summoning sick, so its mana ability was not offered
 * and both creatures survived for convoke.
 *
 * <p>The test drives the production LLM priority path
 * ({@code buildActionList} → {@code doCastSpell} → {@code PlayerImpl.playCard}
 * → {@code ManaCostsImpl.pay} → tapper) with a scripted client; no live model
 * call is made.
 */
public class LLMHogaakRecastTest extends CardTestPlayerBaseLLM {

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
            llmPlayer.injectTestClient(new HogaakClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Scripted seat: picks the "Cast from GRAVEYARD: Hogaak" priority entry,
     * taps the offered creature for convoke, and exiles five cards for delve.
     * Any other priority decision passes.
     */
    static class HogaakClient extends mage.player.llm.LLMClient {
        HogaakClient(mage.player.llm.LLMConfig config) {
            super(config);
        }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            String answer = decide(fullPrompt);
            return new mage.player.llm.LLMResponse("stub", answer);
        }

        private static String decide(String prompt) {
            // The convoke target is asked as "Select creature to tap for convoke
            // (selected 0 of N, min 1)" (multi-target form, TargetImpl.getMessage
            // adds no article), or "Select a creature to tap for convoke" when the
            // cost allows a single creature. Match the invariant part.
            if (prompt.contains("creature to tap for convoke")) {
                return "1";
            }
            if (prompt.contains("Select cards from your graveyard")) {
                return "1,2,3,4,5";
            }
            if (prompt.contains("=== AVAILABLE ACTIONS ===")) {
                Matcher m = Pattern.compile(
                                "^(\\d+)\\. Cast from GRAVEYARD: Hogaak, Arisen Necropolis.*$",
                                Pattern.MULTILINE)
                        .matcher(prompt);
                if (m.find()) {
                    return m.group(1);
                }
            }
            return "0";
        }
    }

    /**
     * The reproduced turn-16 board: five untapped mana sources including
     * Dryad Arbor, two creatures for convoke, and a 12-card graveyard with
     * Hogaak in it. The recast is legal; one 8/8 Hogaak must reach the
     * battlefield.
     */
    @Test
    public void recastsHogaakFromGraveyardWithConvokeAndDelve() {
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Bayou", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Underground Mortuary", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Swamp", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Stitcher's Supplier", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Dryad Arbor", 1);

        // Graveyard at the turn-16 prompt: 8 creatures (incl. Hogaak) + 4 others.
        addCard(Zone.GRAVEYARD, playerA, "Hogaak, Arisen Necropolis", 1);
        addCard(Zone.GRAVEYARD, playerA, "Endurance", 2);
        addCard(Zone.GRAVEYARD, playerA, "Wight of the Reliquary", 1);
        addCard(Zone.GRAVEYARD, playerA, "Grist, the Hunger Tide", 1);
        addCard(Zone.GRAVEYARD, playerA, "Moonshadow", 1);
        addCard(Zone.GRAVEYARD, playerA, "Rubblebelt Maverick", 1);
        addCard(Zone.GRAVEYARD, playerA, "Stitcher's Supplier", 1);
        addCard(Zone.GRAVEYARD, playerA, "Nihil Spellbomb", 1);
        addCard(Zone.GRAVEYARD, playerA, "Windswept Heath", 1);
        addCard(Zone.GRAVEYARD, playerA, "Wasteland", 1);
        addCard(Zone.GRAVEYARD, playerA, "Unearth", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();

        assertPermanentCount(playerA, "Hogaak, Arisen Necropolis", 1);
        // 12 cards minus Hogaak (cast) minus the five delve exiles.
        assertGraveyardCount(playerA, 6);
        // Both convoke creatures paid for the cast.
        Assert.assertTrue("Stitcher's Supplier must have been tapped for convoke",
                isTapped("Stitcher's Supplier"));
        Assert.assertTrue("Dryad Arbor must have been tapped for convoke, not for unusable mana",
                isTapped("Dryad Arbor"));
    }

    private boolean isTapped(String name) {
        return currentGame.getBattlefield().getAllActivePermanents(playerA.getId()).stream()
                .filter(p -> name.equals(p.getName()))
                .findFirst()
                .map(mage.game.permanent.Permanent::isTapped)
                .orElse(false);
    }
}
