package org.mage.test.LLM;

import mage.abilities.ActivatedAbility;
import mage.abilities.costs.common.SacrificeSourceCost;
import mage.abilities.costs.common.SacrificeTargetCost;
import mage.abilities.costs.common.PayLifeCost;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Regression for the sacrificed-creature mana plan.
 *
 * <p><b>Defect.</b> {@code selectManaPlanEntry} treated every mana ability of a
 * permanent as interchangeable. Lazotep Quarry has BOTH a free "{T}: Add {C}"
 * and "{T}, Sacrifice a creature: Add one mana of any color". For {1}{W} with
 * the plan [Plateau, Lazotep Quarry] the greedy assignment spent Plateau on the
 * generic pip and then used the Quarry's SACRIFICE ability for {W} — killing a
 * live Thalia, Guardian of Thraben for a pip the Quarry's free tap already
 * covered.
 *
 * <p><b>Contract.</b> The candidate is a (permanent, ability) pair with a cost
 * class (free tap &lt; tap + life &lt; tap + sacrifice another permanent &lt;
 * sacrifice this source); the assignment minimises the total cost class, and a
 * sacrifice that is the only way to complete the payment is surfaced as an
 * explicit model choice, never taken silently.
 *
 * <p>Fixture: the LLM seat's plan is injected through the same protected
 * {@code pendingManaPlan} seam {@code LLMManaPlanOrderTest} uses; the stub client
 * records prompts and answers "no" to any yes/no, so a silent sacrifice path
 * cannot pass as green.
 */
public class LLMManaPlanSacrificeCostTest extends CardTestPlayerBaseLLM {

    private static final String TEST_SPELL = "Silvercoat Lion";  // {1}{W}

    static boolean armInjector = false;
    static boolean injected = false;
    static String failDuringCast = null;

    /** Records prompts; answers "no" to yes/no (so a sacrifice prompt is refused). */
    static class RecordingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();

        RecordingClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answerFor(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answerFor(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answerFor(fullPrompt);
        }

        private LLMResponse answerFor(String fullPrompt) {
            prompts.add(fullPrompt);
            if (fullPrompt != null && fullPrompt.contains("=== YES/NO DECISION ===")) {
                return new LLMResponse("stub thinking", "no");
            }
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", "0");
        }

        boolean anyPromptContains(String marker) {
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains(marker)) return true;
            }
            return false;
        }
    }

    private static RecordingClient recording;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence range) {
        if (name.equals("PlayerA")) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, range, 0) {
                @Override
                public boolean activateAbility(ActivatedAbility ability, Game game) {
                    Card source = game.getCard(ability == null ? null : ability.getSourceId());
                    if (armInjector && source != null && source.getName().equals(TEST_SPELL)) {
                        // Plan: Plateau first, Lazotep Quarry second (the live
                        // game's "1 mana:L1,L2"). The pip ORDER must not decide
                        // which ABILITY the Quarry spends.
                        List<UUID> plan = new ArrayList<>();
                        List<Permanent> lands = game.getBattlefield()
                                .getAllActivePermanents(getId())
                                .stream()
                                .filter(p -> p.isLand(game))
                                .sorted((a, b) -> {
                                    int aP = a.getName().equals("Plateau") ? 0 : 1;
                                    int bP = b.getName().equals("Plateau") ? 0 : 1;
                                    if (aP != bP) return aP - bP;
                                    return a.getId().compareTo(b.getId());
                                })
                                .collect(Collectors.toList());
                        Assert.assertEquals("test setup: expected 2 lands on PlayerA's battlefield",
                                2, lands.size());
                        lands.forEach(l -> plan.add(l.getId()));
                        pendingManaPlan = new ArrayList<>(plan);
                        injected = true;
                        armInjector = false;
                        try {
                            return super.activateAbility(ability, game);
                        } catch (Throwable t) {
                            failDuringCast = t.getMessage();
                            throw t;
                        } finally {
                            pendingManaPlan = null;
                        }
                    }
                    return super.activateAbility(ability, game);
                }
            };
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(true);
            llmPlayer.reconnect();
            recording = new RecordingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(recording);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            // NOT setAIPlayer(true): scripted priority control, so the cast is
            // driven deterministically and no live model call is made.
            return testPlayer;
        }
        return super.createPlayer(name, range);
    }

    /**
     * THE BUG: with a free {T}: Add {C} available, the sacrifice ability must
     * never be used. Pre-fix Thalia died and the free tap stayed unused.
     */
    @Test
    public void freeTapBeatsSacrificeForAColouredPip() {
        addCard(Zone.BATTLEFIELD, playerA, "Plateau", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Lazotep Quarry", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Thalia, Guardian of Thraben", 1);
        addCard(Zone.HAND, playerA, TEST_SPELL, 1);
        addCard(Zone.BATTLEFIELD, playerB, "Hill Giant", 1);

        setStrictChooseMode(false);
        armInjector = true;
        injected = false;
        failDuringCast = null;

        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, TEST_SPELL);

        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();

        Assert.assertNull("the cast must not throw: " + failDuringCast, failDuringCast);
        Assert.assertTrue("the mana plan must have been injected", injected);
        assertPermanentCount(playerA, TEST_SPELL, 1);
        assertPermanentCount(playerA, "Thalia, Guardian of Thraben", 1);
        Assert.assertFalse("no sacrifice confirmation may be needed when a free tap exists: "
                        + recording.prompts,
                recording.anyPromptContains("requires SACRIFICING"));
    }

    /**
     * Negative control: only the dual-ability land is untapped, so the sacrifice
     * IS the only way to make {W}. The seat must ASK before spending a creature
     * (the stub answers no, so the cast is declined rather than silently
     * sacrificing).
     */
    @Test
    public void unavoidableSacrificeIsSurfacedAsAnExplicitChoice() {
        addCard(Zone.BATTLEFIELD, playerA, "Lazotep Quarry", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Thalia, Guardian of Thraben", 1);
        addCard(Zone.HAND, playerA, TEST_SPELL, 1);
        addCard(Zone.BATTLEFIELD, playerB, "Hill Giant", 1);

        setStrictChooseMode(false);
        armInjector = false;
        injected = false;
        failDuringCast = null;

        // Directly exercise the payment decision: a {W} that only the Quarry's
        // sacrifice ability can pay.
        runCode("pay {W} from a sacrifice-only source", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = (TestLLMPlayer) ((TestPlayer) playerA).getComputerPlayer();
                    Permanent quarry = game.getBattlefield().getAllActivePermanents(llm.getId())
                            .stream().filter(x -> x.getName().equals("Lazotep Quarry"))
                            .findFirst().orElse(null);
                    Assert.assertNotNull(quarry);
                    java.lang.reflect.Field f = null;
                    try {
                        f = LLMPlayer.class.getDeclaredField("pendingManaPlan");
                        f.setAccessible(true);
                        f.set(llm, new ArrayList<>(java.util.Collections.singletonList(quarry.getId())));
                    } catch (ReflectiveOperationException e) {
                        throw new RuntimeException(e);
                    }
                    boolean paid;
                    try {
                        paid = llm.playMana(null,
                                new mage.abilities.costs.mana.ManaCostsImpl<>("{W}"),
                                "test {W}", game);
                    } finally {
                        try {
                            f.set(llm, null);
                        } catch (ReflectiveOperationException e) {
                            throw new RuntimeException(e);
                        }
                    }
                    Assert.assertFalse("the model declined the sacrifice, so the payment must fail", paid);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Assert.assertTrue("a sacrifice that is the only way to pay MUST be surfaced as a choice: "
                        + recording.prompts,
                recording.anyPromptContains("requires SACRIFICING"));
        assertPermanentCount(playerA, "Thalia, Guardian of Thraben", 1);
    }

    /** Cost-class unit checks: the class comes from the ability's own costs. */
    @Test
    public void abilityCostClassesAreReadFromCosts() {
        Assert.assertEquals(LLMPlayer.MANA_ABILITY_COST_FREE,
                LLMPlayer.manaAbilityCostClass(new mage.abilities.common.SimpleStaticAbility(
                        Zone.BATTLEFIELD, new mage.abilities.effects.common.GainLifeEffect(1))));
        mage.abilities.common.SimpleStaticAbility tapPlusLife =
                new mage.abilities.common.SimpleStaticAbility(Zone.BATTLEFIELD,
                        new mage.abilities.effects.common.GainLifeEffect(1));
        tapPlusLife.addCost(new PayLifeCost(2));
        Assert.assertEquals(LLMPlayer.MANA_ABILITY_COST_LIFE,
                LLMPlayer.manaAbilityCostClass(tapPlusLife));
        mage.abilities.common.SimpleStaticAbility tapPlusSac =
                new mage.abilities.common.SimpleStaticAbility(Zone.BATTLEFIELD,
                        new mage.abilities.effects.common.GainLifeEffect(1));
        tapPlusSac.addCost(new SacrificeTargetCost(mage.filter.StaticFilters.FILTER_PERMANENT_CREATURE));
        Assert.assertEquals(LLMPlayer.MANA_ABILITY_COST_SACRIFICE_PERMANENT,
                LLMPlayer.manaAbilityCostClass(tapPlusSac));
        mage.abilities.common.SimpleStaticAbility sacSelf =
                new mage.abilities.common.SimpleStaticAbility(Zone.BATTLEFIELD,
                        new mage.abilities.effects.common.GainLifeEffect(1));
        sacSelf.addCost(new SacrificeSourceCost());
        Assert.assertEquals(LLMPlayer.MANA_ABILITY_COST_SACRIFICE_SELF,
                LLMPlayer.manaAbilityCostClass(sacSelf));
    }
}
