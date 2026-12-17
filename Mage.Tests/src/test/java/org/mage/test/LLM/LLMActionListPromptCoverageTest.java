package org.mage.test.LLM;

import mage.abilities.SpellAbility;
import mage.cards.Card;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.target.Target;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Action-list and target-prompt coverage, one focused test per symptom:
 *
 * <ol>
 *   <li><b>Boseiju Channel offered from hand:</b> Boseiju, Who Endures is a
 *   LAND, and buildActionList used to skip every land before it reached the
 *   hand-activated-ability block, so "Channel — {1}{G}, Discard this card: …"
 *   never appeared (only "Play land: Boseiju, Who Endures").</li>
 *   <li><b>Priority before Obsidian Charmaw resolves:</b> with UU open, the
 *   counter window is offered with "Cast: Counterspell" on the menu.</li>
 *   <li><b>Modal Siege Smash names its modes:</b> a bare
 *   "Cast: Siege Smash ({1}{R})" does not tell the model that the spell is
 *   modal or what its modes do.</li>
 *   <li><b>Duplicate planeswalker targets carry controller labels:</b> the
 *   target's declared zone is ALL for "any target" effects, not BATTLEFIELD,
 *   but same-name battlefield permanents still need owner tags.</li>
 * </ol>
 *
 * <p>No live model calls: the injected client records every prompt and answers
 * "0" (pass) or "1" (target), so the assertions are on prompt text.
 */
public class LLMActionListPromptCoverageTest extends CardTestPlayerBaseLLM {

    /** Prompt captured from the most recently constructed LLM seat. */
    private static RecordingClient recording;

    @BeforeClass
    public static void checkLLMAvailable() {
        org.junit.Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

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
            // Stub AFTER reconnect (reconnect replaces the client wholesale).
            recording = new RecordingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(recording);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Records every prompt; answers a valid target number for target prompts
     * and "0" (pass priority) everywhere else. No network.
     */
    static class RecordingClient extends mage.player.llm.LLMClient {
        final List<String> prompts = Collections.synchronizedList(new ArrayList<String>());

        RecordingClient(LLMConfig config) { super(config); }

        private mage.player.llm.LLMResponse answer(String fullPrompt) {
            prompts.add(fullPrompt);
            if (fullPrompt.contains("Available targets")) {
                return new mage.player.llm.LLMResponse("stub", "1");
            }
            return new mage.player.llm.LLMResponse("stub", "0");
        }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            return answer(fullPrompt);
        }

        @Override
        public mage.player.llm.LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                                     String promptType, Integer turn, String phaseStep,
                                                                     String effortOverride, String stopSequence) {
            return answer(fullPrompt);
        }
    }

    private static LLMPlayer llm(TestPlayer p) {
        return (LLMPlayer) p.getComputerPlayer();
    }

    private static List<String> actions(TestPlayer p, mage.game.Game game) {
        return llm(p).actionDescriptionsForTest(game);
    }

    /** All recorded prompts joined, for a readable assertion message. */
    private static String allPrompts() {
        StringBuilder sb = new StringBuilder();
        for (String p : recording.prompts) {
            sb.append("\n─────\n").append(p);
        }
        return sb.toString();
    }

    // ── Boseiju Channel from hand ──────────────────────────────────────────

    /**
     * Boseiju in hand with {1}{G} available must offer the Channel ability.
     * RED on the pre-fix tree: the land card was skipped by the
     * `card.isLand(game)` guard before the hand-abilities loop.
     */
    @Test
    public void boseijuChannelOfferedFromHand() {
        addCard(Zone.HAND, playerA, "Boseiju, Who Endures", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 2);
        // A legal Channel target: the engine's playable list only surfaces an
        // activated ability when its target can actually be chosen.
        addCard(Zone.BATTLEFIELD, playerB, "Hallowed Fountain", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = actions(playerA, game);
                    Assert.assertTrue("Boseiju in hand with {1}{G} up must offer its Channel ability,"
                                    + " got: " + actions,
                            actions.stream().anyMatch(a -> a.startsWith("Activate:")
                                    && a.contains("Boseiju, Who Endures")
                                    && a.contains("Channel")));
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * Negative control: Channel costs {1}{G}; with a single Forest it is NOT
     * payable and must not be advertised (the fix must not over-offer).
     */
    @Test
    public void boseijuChannelNotOfferedWhenUnpayable() {
        addCard(Zone.HAND, playerA, "Boseiju, Who Endures", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 1);
        // Target is legal — the ONLY thing missing is mana for {1}{G}.
        addCard(Zone.BATTLEFIELD, playerB, "Hallowed Fountain", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = actions(playerA, game);
                    Assert.assertFalse("Channel is unpayable with one Forest — must not be offered,"
                                    + " got: " + actions,
                            actions.stream().anyMatch(a -> a.contains("Channel")
                                    && a.contains("Boseiju")));
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    // ── Modal spell: the menu names the modes ──────────────────────────────

    /**
     * Siege Smash is modal ("Choose one — Destroy target artifact / Target
     * creature gets +3/+2 and gains trample"). The action list must say so:
     * a bare "Cast: Siege Smash ({1}{R})" hides that the spell is modal and
     * what it can do.
     */
    @Test
    public void modalSpellCastEntryNamesItsModes() {
        addCard(Zone.HAND, playerA, "Siege Smash", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        // A legal target for the creature mode: the engine only puts a modal
        // spell in the playable list when at least one mode can be chosen.
        addCard(Zone.BATTLEFIELD, playerA, "Grizzly Bears", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> all = actions(playerA, game);
                    List<String> casts = new ArrayList<>();
                    for (String a : all) {
                        if (a.startsWith("Cast: Siege Smash")) casts.add(a);
                    }
                    Assert.assertEquals("exactly one Siege Smash cast entry expected, got casts=" + casts
                                    + " all=" + all,
                            1, casts.size());
                    String entry = casts.get(0);
                    Assert.assertTrue("the modal cast entry must name mode 1 (destroy artifact), got: " + entry,
                            entry.toLowerCase().contains("destroy target artifact"));
                    Assert.assertTrue("the modal cast entry must name mode 2 (+3/+2 and trample), got: " + entry,
                            entry.contains("+3/+2") && entry.contains("modal"));
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    // ── Duplicate planeswalker target labels ───────────────────────────────

    /**
     * Two same-name planeswalkers under different controllers, targeted by an
     * "any target" spell (Lightning Bolt → target zone ALL). The target list
     * must label each copy with its controller so the model can distinguish them.
     */
    @Test
    public void duplicatePlaneswalkerTargetsCarryControllerLabels() {
        addCard(Zone.BATTLEFIELD, playerA, "Teferi, Time Raveler", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Teferi, Time Raveler", 1);
        addCard(Zone.HAND, playerA, "Lightning Bolt", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);

        runCode("snapshot the target list", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Card bolt = null;
                    for (Card c : playerA.getHand().getCards(game)) {
                        if ("Lightning Bolt".equals(c.getName())) bolt = c;
                    }
                    Assert.assertNotNull("fixture: Lightning Bolt should be in hand", bolt);
                    SpellAbility sa = bolt.getSpellAbility();
                    Target target = sa.getTargets().get(0);
                    llm(playerA).chooseTarget(Outcome.Damage, target, sa, game);
                });

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();

        String targetPrompt = null;
        for (String p : recording.prompts) {
            if (p.contains("Available targets") && p.contains("Teferi, Time Raveler")) {
                targetPrompt = p;
                break;
            }
        }
        Assert.assertNotNull("a target prompt listing the two Teferis was expected, got:\n" + allPrompts(),
                targetPrompt);
        int teferiLines = 0;
        int labelledLines = 0;
        for (String line : targetPrompt.split("\n")) {
            if (line.contains("Teferi, Time Raveler")) {
                teferiLines++;
                if (line.contains("[PlayerA's]") || line.contains("[PlayerB's]")) labelledLines++;
            }
        }
        Assert.assertEquals("both Teferi copies must be offered, got: " + targetPrompt, 2, teferiLines);
        Assert.assertEquals("every duplicate target must carry its controller label — otherwise the"
                        + " model cannot tell its own planeswalker from the opponent's, got: " + targetPrompt,
                2, labelledLines);
    }

    // ── Charmaw: the counter window exists when a reply exists ─────────────

    /**
     * Positive control for the "no priority window before lethal Obsidian
     * Charmaw" symptom: with UU open the engine must offer the Counterspell
     * window, and the LLM menu in that window must contain the counter.
     */
    @Test
    public void counterWindowIsOfferedAgainstCharmaw() {
        addCard(Zone.HAND, playerA, "Counterspell", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Island", 2);
        addCard(Zone.HAND, playerB, "Obsidian Charmaw", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Mountain", 5);

        castSpell(2, PhaseStep.PRECOMBAT_MAIN, playerB, "Obsidian Charmaw");

        setStrictChooseMode(false);
        setStopAt(2, PhaseStep.BEGIN_COMBAT);
        execute();

        boolean counterWindow = false;
        for (String p : recording.prompts) {
            if (p.contains("Cast: Counterspell") && p.contains("Obsidian Charmaw")) {
                counterWindow = true;
                break;
            }
        }
        Assert.assertTrue("with UU open the LLM seat must be offered the Counterspell window while"
                + " Obsidian Charmaw is on the stack; prompts were:\n" + allPrompts(), counterWindow);
    }
}
