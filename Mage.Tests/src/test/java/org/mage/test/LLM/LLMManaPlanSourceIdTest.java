package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMGameSerializer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Two casts that could not be paid were offered and then rejected in one
 * reported game.
 *
 * <p>Observed:
 *
 * <ul>
 *   <li>Turn 3: the menu offered
 *       {@code 4. Cast: Glaring Fleshraker ({2}{C})}; the seat answered
 *       {@code 4 mana:L1}, and the engine declined the mana plan —
 *       {@code permanent Eye of Ugin (5c8f) cannot pay [{C}]}, then re-prompted with
 *       {@code YOUR LAST ACTION FAILED: 'Cast: Glaring Fleshraker ({2}{C})'}.</li>
 *   <li>Turn 7: {@code 1. Cast: Chalice of the Void ({X}{X})},
 *       answer {@code 1 mana:L1,L2}, X announced as 1, declined the same way —
 *       {@code permanent Eye of Ugin (5c8f) cannot pay [{1}]}.</li>
 * </ul>
 *
 * <p>Both entries were legal: Eye of Ugin's {@code Colorless Eldrazi spells you
 * cast cost {2} less to cast} makes Glaring Fleshraker cost {@code {C}}
 * (castable from Cavern of Souls — it was cast on turn 5 the same way), and
 * Chalice is castable at X=0 for {0}. What made the casts fail is the
 * <em>plan</em>: the prompt's "Untapped Mana Sources (for mana planning)"
 * section handed {@code L1} to Eye of Ugin, a land with no mana ability at all
 * (its only activated ability is {@code {7}, {T}: Search…}), and the mana-plan
 * parser accepted that id, so the payment path was asked to tap a permanent
 * that cannot produce mana. The seat itself reaches that conclusion later in
 * the same transcript.
 *
 * <p>The defect under test is in the seat's prompt: a plan id must name a
 * permanent that can actually produce mana right now, otherwise the model is
 * invited to build a plan the engine will reject and the whole cast is lost.
 *
 * <p>No live model calls — the stub answers "0" (pass priority).
 */
public class LLMManaPlanSourceIdTest extends CardTestPlayerBaseLLM {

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

    /**
     * THE BUG: Eye of Ugin is an untapped land with no mana ability. It may stay
     * in the section as information about its other ability, but it must not be
     * numbered as a mana-plan source — {@code mana:L1} against it produced the
     * rejected casts in the reproduced game.
     */
    @Test
    public void nonManaLandHasNoManaPlanId() {
        addCard(Zone.BATTLEFIELD, playerA, "Eye of Ugin", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 2);

        setStrictChooseMode(false);

        runCode("snapshot the mana-plan source list", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Map<String, UUID> landIdMap = new HashMap<>();
                    String prompt = LLMGameSerializer.buildPrompt(game, playerA.getId(),
                            new LLMConfig(), new ArrayList<String>(), 0,
                            new ArrayList<String>(), 0L, landIdMap);
                    String section = section(prompt);
                    UUID eyeId = permanentId(game, "Eye of Ugin");
                    UUID wastesId = permanentId(game, "Wastes");

                    Assert.assertNotNull("fixture: Eye of Ugin must be on the battlefield", eyeId);
                    Assert.assertNotNull("fixture: Wastes must be on the battlefield", wastesId);
                    Assert.assertTrue("fixture: both lands must be listed as untapped sources, got:\n"
                                    + section,
                            section.contains("Eye of Ugin") && section.contains("Wastes"));
                    Assert.assertFalse("Eye of Ugin has NO mana ability (its only activated ability is"
                                    + " {7}, {T}: Search…), so it must not carry a mana-plan id: a plan"
                                    + " naming it is accepted by the parser and then fails the payment,"
                                    + " costing the whole cast ('permanent Eye of Ugin (5c8f) cannot pay"
                                    + " [{C}]' on turns 3 and 7 of the reproduced game). Got:\n"
                                    + section,
                            section.matches("(?s).*L\\d+: Eye of Ugin.*"));
                    Assert.assertTrue("Wastes can produce mana and must keep a plan id, got:\n"
                                    + section,
                            section.contains("L1: Wastes"));
                    Assert.assertFalse("a mana-plan id must never resolve to a permanent with no mana"
                                    + " ability, got map=" + landIdMap,
                            landIdMap.containsValue(eyeId));
                    Assert.assertEquals("only the real mana source may be numbered, got map="
                                    + landIdMap,
                            wastesId, landIdMap.get("L1"));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * Positive control / information contract: the non-mana land is still worth
     * showing (the {T} conflict with its search ability is real decision
     * information), it just cannot be named in a plan. With only Eye of Ugin on
     * the board no plan id exists at all.
     */
    @Test
    public void nonManaLandIsStillListedWithoutAPlanId() {
        addCard(Zone.BATTLEFIELD, playerA, "Eye of Ugin", 1);

        setStrictChooseMode(false);

        runCode("snapshot the mana-plan source list", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Map<String, UUID> landIdMap = new HashMap<>();
                    String prompt = LLMGameSerializer.buildPrompt(game, playerA.getId(),
                            new LLMConfig(), new ArrayList<String>(), 0,
                            new ArrayList<String>(), 0L, landIdMap);
                    String section = section(prompt);

                    Assert.assertTrue("the land's non-mana ability is decision information and must"
                                    + " stay visible, got:\n" + section,
                            section.contains("Eye of Ugin")
                                    && section.contains("Search your library"));
                    Assert.assertTrue("the entry must say it has no usable mana ability, got:\n"
                                    + section,
                            section.contains("no usable mana ability"));
                    Assert.assertTrue("no source in the section may be numbered, got:\n" + section,
                            !section.matches("(?s).*L\\d+: .*"));
                    Assert.assertTrue("no plan id may exist for a board with no mana producer, got map="
                                    + landIdMap, landIdMap.isEmpty());
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    private static UUID permanentId(Game game, String name) {
        return game.getBattlefield().getAllPermanents().stream()
                .filter(p -> p.getName().equals(name))
                .map(mage.game.permanent.Permanent::getId)
                .findFirst().orElse(null);
    }

    private static String section(String prompt) {
        int start = prompt.indexOf("--- Untapped Mana Sources (for mana planning) ---");
        if (start < 0) return "";
        int end = prompt.indexOf("To choose an action", start);
        return end > start ? prompt.substring(start, end) : prompt.substring(start);
    }
}
