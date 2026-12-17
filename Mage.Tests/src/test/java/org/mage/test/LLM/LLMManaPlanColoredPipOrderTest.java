package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.costs.mana.ManaCost;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Regression test for the mana-plan ordering defect:
 * the LLM answered a legal cast with the explicit plan {@code 1 mana:L1,L3}
 * (Demonic Tutor {1}{B}; L1 Underground Sea -> {U}/{B}, L3 Snow-Covered Island
 * -> {U}) and the cast was rejected three times; a bare {@code 1} then cast it.
 *
 * <p>The prompt documents the plan as a SET of lands to tap (no ordering
 * contract), but {@code LLMPlayer.playMana} (LLMPlayer.java:3567-3601) consumes
 * it greedily, once per {@code ManaCostsImpl.pay} iteration: it scans the
 * remaining plan for the FIRST entry whose mana can pay ANY currently-unpaid
 * pip ({@code ManaCostsImpl.testPay} = "any component accepts this mana",
 * ManaCostsImpl.java:568-576), removes that entry and taps it. For {1}{B} the
 * first {@code playMana} call sees unpaid [{1}{B}] and takes Underground Sea for
 * the GENERIC pip (a dual can pay either symbol); the unpaid cost is then [{B}]
 * and the only plan entry left is Snow-Covered Island, which produces {U}. No
 * plan entry can pay {B}, so :3600 removes the Island anyway, the mana-ability
 * selection at :3609-3629 finds no ability that {@code testPay}s {B}, and
 * playMana returns false (:3694) — the engine rolls the cast back.
 *
 * <p>This test injects the plan [Underground Sea, Snow-Covered Island] for
 * {1}{B} and asserts the cast succeeds.
 *
 * <p>No product code is changed by this test.
 */
public class LLMManaPlanColoredPipOrderTest extends CardTestPlayerBaseLLM {

    private static final String TEST_SPELL = "Demonic Tutor";

    /** Mechanism trace: one line per playMana call (unpaid pips + remaining plan). */
    static final List<String> trace = new ArrayList<>();
    /** Result of the production cast call (LLMPlayer.playCard with the plan armed). */
    static Boolean castReturned = null;

    /**
     * LLM seat that exposes the protected {@code pendingManaPlan} so the test can
     * inject the prod plan, and records what playMana saw on each call.
     */
    static class PlanInjectingLLMPlayer extends TestLLMPlayer {
        PlanInjectingLLMPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
        }

        /** Production cast path: PlayerImpl.playCard -> cast -> ManaCostsImpl.pay -> playMana. */
        boolean castWithPlanForTest(Card card, List<UUID> plan, Game game) {
            pendingManaPlan = new ArrayList<>(plan);
            try {
                return playCard(card, game, false, null);
            } finally {
                pendingManaPlan = null;
            }
        }

        @Override
        public boolean playMana(Ability ability, ManaCost unpaid, String promptText, Game game) {
            if (pendingManaPlan == null) {
                return super.playMana(ability, unpaid, promptText, game);
            }
            trace.add("playMana unpaid=[" + unpaid + "] plan=[" + landNamesOf(game, pendingManaPlan) + "]");
            boolean paid = super.playMana(ability, unpaid, promptText, game);
            trace.add("  -> returned " + paid
                    + " remainingPlan=[" + landNamesOf(game, pendingManaPlan) + "]"
                    + " tappedLands=" + tappedLandNames(game));
            return paid;
        }

        private List<String> tappedLandNames(Game game) {
            return game.getBattlefield().getAllActivePermanents(getId()).stream()
                    .filter(p -> p.isLand(game) && p.isTapped())
                    .map(Permanent::getName)
                    .collect(Collectors.toList());
        }
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (name.equals("PlayerA")) {
            PlanInjectingLLMPlayer llmPlayer = new PlanInjectingLLMPlayer(name);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(true);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new PassLLMClient(llmPlayer.getLLMConfig()));
            // NOT setAIPlayer(true): no LLM priority decisions, only the scripted
            // cast below, so the run is deterministic and network-free.
            return new TestPlayer(llmPlayer);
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

    private static PlanInjectingLLMPlayer llm(TestPlayer p) {
        return (PlanInjectingLLMPlayer) p.getComputerPlayer();
    }

    private static String landNamesOf(Game game, List<UUID> ids) {
        if (ids == null) return "<null>";
        return ids.stream()
                .map(id -> {
                    Permanent p = game.getPermanent(id);
                    return p == null ? "<gone>" : p.getName();
                })
                .collect(Collectors.joining(", "));
    }

    private static List<String> handCards(TestPlayer p) {
        return p.getHand().getCards(currentGame).stream()
                .map(Card::getName).collect(Collectors.toList());
    }

    private static List<String> graveyardCards(TestPlayer p) {
        return p.getGraveyard().getCards(currentGame).stream()
                .map(Card::getName).collect(Collectors.toList());
    }

    /**
     * THE BUG: plan [Underground Sea, Snow-Covered Island] is a legal way to pay
     * {1}{B} (Sea -> {B}, Island -> {U} for the {1}); the greedy per-pip scan
     * spends the dual on the generic pip, then cannot pay {B}.
     *
     * The cast succeeds and the lands are tapped.
     */
    @Test
    public void manaPlanDualLandMustNotPayTheGenericPip() {
        addCard(Zone.BATTLEFIELD, playerA, "Underground Sea", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Snow-Covered Island", 1);
        addCard(Zone.HAND, playerA, TEST_SPELL, 1);

        setStrictChooseMode(false); // Demonic Tutor's library search is unscripted
        trace.clear();
        castReturned = null;

        runCode("cast " + TEST_SPELL + " with the prod plan L1,L3", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Card tutor = null;
                    for (Card c : playerA.getHand().getCards(game)) {
                        if (TEST_SPELL.equals(c.getName())) tutor = c;
                    }
                    Assert.assertNotNull("test setup: " + TEST_SPELL + " must be in hand", tutor);

                    // Exactly the prod plan "1 mana:L1,L3": the dual first, the
                    // Island second. The plan is a set, not an order.
                    Permanent dual = null;
                    Permanent island = null;
                    for (Permanent p : game.getBattlefield().getAllActivePermanents(playerA.getId())) {
                        if (!p.isLand(game)) continue;
                        if (p.getName().equals("Underground Sea")) dual = p;
                        if (p.getName().equals("Snow-Covered Island")) island = p;
                    }
                    Assert.assertNotNull("test setup: Underground Sea must be on the battlefield", dual);
                    Assert.assertNotNull("test setup: Snow-Covered Island must be on the battlefield", island);

                    List<UUID> plan = new ArrayList<>();
                    plan.add(dual.getId());
                    plan.add(island.getId());
                    castReturned = llm(playerA).castWithPlanForTest(tutor, plan, game);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        List<String> untapped = currentGame.getBattlefield()
                .getAllActivePermanents(playerA.getId()).stream()
                .filter(p -> p.isLand(currentGame) && !p.isTapped())
                .map(Permanent::getName)
                .collect(Collectors.toList());
        String state = "castReturned=" + castReturned + " hand=" + handCards(playerA)
                + " graveyard=" + graveyardCards(playerA) + " untappedLands=" + untapped;

        Assert.assertEquals("Demonic Tutor ({1}{B}) must be castable from the plan "
                        + "[Underground Sea, Snow-Covered Island] — the plan is a SET of lands, so the {1} "
                        + "pip must not consume the only black source and leave {B} unpayable. "
                        + state + " trace=" + trace,
                1, graveyardCards(playerA).stream().filter(TEST_SPELL::equals).count());

        Assert.assertEquals("both plan lands must be tapped after paying {1}{B}. "
                + state + " trace=" + trace, 0, untapped.size());
    }
}
