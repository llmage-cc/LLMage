package org.mage.test.LLM;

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
 * Verified in the postgame energy-mana review:
 * {@code LLMPlayer.buildActionList}
 * added a normal {@code Cast: <card> (<cost>)} entry whenever the card had ANY
 * playable spell ability, even when the base cost was unpayable and only an
 * alternative cost was legal. The confirmed case is Daze: with one Island the
 * menu showed
 * <pre>
 * 1. Cast: Daze ({1}{U})
 * 2. Cast: Daze — You may return an Island you control to its owner's hand rather than pay this spell's mana cost.
 * </pre>
 * the model picked the unplayable normal mode, and the engine rejected the
 * submission ("YOUR LAST ACTION FAILED").
 *
 * <p>The refined suppression rule: "hide only if genuinely
 * unpayable and no cost-reduction/free-cast effect applies". These tests pin
 * both sides of that line:
 * <ul>
 * <li>Daze normal entry ABSENT with one Island (the alternative mode stays);</li>
 * <li>Daze normal entry PRESENT once {1}{U} is payable (no over-suppression);</li>
 * <li>a cost-reduction effect that makes the reduced cost payable keeps the
 *     normal entry ({@code Helm of Awakening}, {1}{U} -&gt; {U});</li>
 * <li>the Omniscience free-cast board of
 *     {@code LLMAltCostChoiceTest.controllerAltCostFreeCastOffered} is
 *     unchanged: the normal entry stays next to the free-cast entry.</li>
 * </ul>
 *
 * <p>No live model calls: the stub answers "0" (pass priority), and the tests
 * assert on the offered action list instead of on choices.
 */
public class LLMUnpayableCastEntryTest extends CardTestPlayerBaseLLM {

    private static final String DAZE_NORMAL_ENTRY = "Cast: Daze ({1}{U})";
    private static final String DAZE_ALT_ENTRY_PREFIX = "Cast: Daze — ";
    private static final String ACERERAK_NORMAL_ENTRY = "Cast: Acererak the Archlich ({2}{B})";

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

    private static boolean hasDazeNormalEntry(List<String> actions) {
        return actions.stream().anyMatch(a -> a.equals(DAZE_NORMAL_ENTRY));
    }

    private static boolean hasDazeAltEntry(List<String> actions) {
        return actions.stream().anyMatch(a -> a.startsWith(DAZE_ALT_ENTRY_PREFIX));
    }

    /**
     * Daze is an instant that targets a spell, so the board needs a spell on
     * the stack for the card to be in the engine's playable list at all. A
     * {0} artifact creature gives that with no mana and no choices; the
     * cast/runCode pair is the proven "snapshot in the priority window right
     * after the queued cast" pattern (LLMFaceDownStackLeakTest).
     */
    private void setUpDazeOnStack() {
        addCard(Zone.HAND, playerA, "Daze", 1);
        addCard(Zone.HAND, playerA, "Ornithopter", 1);
        setStrictChooseMode(false);
        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Ornithopter");
    }

    /**
     * THE BUG: {1}{U} cannot be paid with a single Island. The normal-cost
     * {@code Cast: Daze ({1}{U})} entry must be suppressed; the legal
     * return-an-Island alternative must remain the way to cast Daze.
     */
    @Test
    public void dazeNormalEntrySuppressedWithOnlyOneIsland() {
        addCard(Zone.BATTLEFIELD, playerA, "Island", 1);
        setUpDazeOnStack();

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Assert.assertFalse("test setup: Daze is only castable with a spell on the stack",
                            game.getStack().isEmpty());
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertFalse("Daze {1}{U} cannot be paid with one Island, so the normal-cost "
                                    + "entry must not be offered. Offered actions: " + actions,
                            hasDazeNormalEntry(actions));
                    Assert.assertTrue("the legal alternative-cost mode (return an Island) must stay on the "
                                    + "menu — it is the only way to cast Daze here. Offered actions: " + actions,
                            hasDazeAltEntry(actions));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * POSITIVE CONTROL: two Islands pay {1}{U}, so the normal entry must be
     * offered exactly as before. This is what makes the suppression above
     * non-vacuous — it proves the same board/castability path still produces
     * the normal entry when it is legal.
     */
    @Test
    public void dazeNormalEntryPresentWithEnoughMana() {
        addCard(Zone.BATTLEFIELD, playerA, "Island", 2);
        setUpDazeOnStack();

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Assert.assertFalse("test setup: Daze is only castable with a spell on the stack",
                            game.getStack().isEmpty());
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("two Islands pay Daze's {1}{U}, so the normal-cost entry must be "
                                    + "offered. Offered actions: " + actions,
                            hasDazeNormalEntry(actions));
                    Assert.assertTrue("the alternative-cost mode must stay alongside it. Offered actions: "
                                    + actions, hasDazeAltEntry(actions));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * The "no cost-reduction effect applies" clause: Helm of Awakening makes
     * the {1} generic free, so Daze's reduced cost {U} IS payable with the one
     * Island. The normal entry must stay — a reduction that makes the cost
     * payable is not "genuinely unpayable".
     */
    @Test
    public void costReductionKeepsNormalEntry() {
        addCard(Zone.BATTLEFIELD, playerA, "Helm of Awakening", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Island", 1);
        setUpDazeOnStack();

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Assert.assertFalse("test setup: Daze is only castable with a spell on the stack",
                            game.getStack().isEmpty());
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("Helm of Awakening reduces Daze to {U}, payable with the one Island — "
                                    + "the normal-cost entry must be offered. Offered actions: " + actions,
                            hasDazeNormalEntry(actions));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * The Omniscience free-cast board pinned by
     * {@code LLMAltCostChoiceTest.controllerAltCostFreeCastOffered}: 3 Islands
     * cannot pay Acererak's {2}{B}, but Omniscience offers the free cast. A
     * controller-scoped free-cast effect applies, so the normal entry must
     * remain next to the free-cast entry — this test guards that the
     * suppression does not reach into the Omniscience case (the sibling test is
     * deliberately not edited).
     */
    @Test
    public void omniscienceFreeCastKeepsNormalEntry() {
        addCard(Zone.BATTLEFIELD, playerA, "Omniscience", 1);
        addCard(Zone.HAND, playerA, "Acererak the Archlich", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Island", 3);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("Omniscience must still offer the free-cast entry. Offered actions: "
                                    + actions,
                            actions.stream().anyMatch(a -> a.startsWith(
                                    "Cast: Acererak the Archlich — ")
                                    && a.contains("without paying")));
                    Assert.assertTrue("a free-cast effect applies, so the normal-cost entry must remain "
                                    + "(LLMAltCostChoiceTest contract). Offered actions: " + actions,
                            actions.stream().anyMatch(a -> a.equals(ACERERAK_NORMAL_ENTRY)));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }
}
