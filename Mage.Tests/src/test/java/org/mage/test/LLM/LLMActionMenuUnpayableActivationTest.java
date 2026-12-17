package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import org.junit.Assert;
import mage.game.permanent.Permanent;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.List;

/**
 * Regression test for the unpayable-activation defect:
 * the LLM priority menu offered
 * <pre>Activate: Demolition Field — {2}, {T}, Sacrifice {this}</pre>
 * with only a Mountain {R} and Demolition Field {C} untapped — an activation
 * whose mana cost the board cannot actually pay, because the source's own
 * {T} is part of that cost, so the only other mana available is one Mountain
 * ({2} needs two). The engine rejected the pick and injected a RETRY
 * CONSTRAINT, but the entry stayed in the list.
 *
 * <p>Under test: {@code LLMPlayer.buildActionList}'s battlefield branch
 * (LLMPlayer.java:3294-3340). It gates the whole permanent on
 * {@code playables.getPlayableAmount(perm.getId()) > 0} and then adds EVERY
 * non-mana ability returned by {@code getPlayableActivatedAbilities} without
 * ever asking whether that ability's mana cost is payable. The gate itself is
 * not a payability check either: {@code getPlayableAmount} counts the
 * permanent's MANA ability too (PlayableObjectStats.getPlayableAmount sums
 * basicManaAbilities + ... + other), so an untapped land always reads as
 * "playable" — see the identical warning already written for the hand path at
 * LLMPlayer.java:3213-3216.
 *
 * <p>The positive control (3 Mountains + Demolition Field) proves the assertion
 * is not vacuous: the same enumeration path does emit the entry when the
 * activation is genuinely payable.
 *
 * <p>This test pins the corrected behavior on the current tree.
 */
public class LLMActionMenuUnpayableActivationTest extends CardTestPlayerBaseLLM {

    private static final String TARGET_LAND = "Hallowed Fountain"; // nonbasic, opponent-controlled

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

    private static mage.player.llm.LLMPlayer llm(TestPlayer p) {
        return (mage.player.llm.LLMPlayer) p.getComputerPlayer();
    }

    private static boolean offersDemolitionFieldActivation(List<String> actions) {
        return actions.stream().anyMatch(a -> a.startsWith("Activate: Demolition Field"));
    }

    /**
     * THE BUG: one Mountain + Demolition Field (2 mana on the board, one of
     * which is the source's own {T}) cannot pay {2} for Demolition Field's
     * activation. The entry must not be offered.
     *
     * This test pins that the entry is not offered.
     */
    @Test
    public void unpayableDemolitionFieldActivationNotOffered() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Demolition Field", 1);
        addCard(Zone.BATTLEFIELD, playerB, TARGET_LAND, 1);

        setStrictChooseMode(false);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    // Diagnostic: the ENGINE's own verdict on Demolition Field's
                    // abilities (same call buildActionList iterates), plus the mana
                    // it thinks is available. The {2},{T},Sacrifice ability being in
                    // this list is what makes it appear in the menu.
                    Permanent field = game.getBattlefield().getAllActivePermanents(playerA.getId()).stream()
                            .filter(p -> p.getName().equals("Demolition Field"))
                            .findFirst().orElse(null);
                    StringBuilder diag = new StringBuilder();
                    diag.append(" manaAvailable=").append(playerA.getManaAvailable(game));
                    if (field != null) {
                        diag.append(" enginePlayableAbilities=")
                                .append(playerA.getComputerPlayer()
                                        .getPlayableActivatedAbilities(field, Zone.BATTLEFIELD, game)
                                        .values().stream()
                                        .map(a -> a.getRule())
                                        .collect(java.util.stream.Collectors.toList()));
                    }
                    Assert.assertFalse("board is Mountain {R} + Demolition Field {C} = 2 mana, and the "
                                    + "activation cost {2},{T},Sacrifice {this} needs 2 mana ON TOP of the "
                                    + "source's own tap — the board cannot pay it, so the entry must not be "
                                    + "offered." + diag + " Offered actions: " + actions,
                            offersDemolitionFieldActivation(actions));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * POSITIVE CONTROL: with three Mountains the {2} is payable by the other
     * lands, so the same entry MUST be offered. This is what makes the negative
     * assertion above non-vacuous (it proves the enumeration path reaches
     * Demolition Field's {2},{T},Sacrifice ability at all).
     */
    @Test
    public void payableDemolitionFieldActivationIsOffered() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 3);
        addCard(Zone.BATTLEFIELD, playerA, "Demolition Field", 1);
        addCard(Zone.BATTLEFIELD, playerB, TARGET_LAND, 1);

        setStrictChooseMode(false);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("three untapped Mountains + Demolition Field can pay {2},{T},Sacrifice "
                                    + "{this} (two Mountains pay the {2}) and a nonbasic land is available to "
                                    + "target — the activation must be offered. Offered actions: " + actions,
                            offersDemolitionFieldActivation(actions));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }
}
