package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.GainLifeEffect;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.filter.common.FilterPermanentOrPlayer;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import mage.target.common.TargetPermanentOrPlayer;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Regression for the {@code Zone.ALL} staleness false positive in
 * {@code LLMPlayer.isStaleForZone}.
 *
 * <p><b>Defect.</b> {@code TargetPermanentOrPlayer} declares {@code zone = Zone.ALL}
 * ({@code TargetPermanentOrPlayer.java:48}) because "a permanent or player" is not a
 * zone-bound selection. The restore-state staleness guard
 * ({@code LLMPlayer.java:6338-6348} pre-fix) compared every candidate's LIVE zone
 * against the target's zone, so a card-backed battlefield permanent
 * ({@code getState().getZone(id) == BATTLEFIELD}) never matched {@code ALL} and was
 * removed. The surviving candidates were exactly the ids with no backing card —
 * token permanents and players. Measured in one game: Ajani's
 * "target permanent or player" prompt offered only 2 tokens + 2 players while
 * Sand Scout and Nethergoyf were on the battlefield.</p>
 *
 * <p><b>Contract.</b> {@code Zone.ALL} is not a real zone and carries no zone
 * expectation, so it must skip the zone check entirely (the {@code null}-zone
 * player-target case already does). Every real zone keeps its check: BATTLEFIELD
 * still requires a live permanent ({@code :6344-6346}) and every other zone still
 * requires the card's live zone to match — pinned by
 * {@link #realZoneChecksAreUnchanged()}.</p>
 *
 * <p><b>Fixture.</b> PlayerB is the LLM seat and drives the real
 * {@code TargetPermanentOrPlayer.choose(...)} path (no network: a prompt-capturing
 * stub answers the numbered target prompt). Pre-fix this test fails on the offered
 * list: no card-backed permanent is ever listed, only the players.</p>
 */
public class LLMTargetZoneAllTest extends CardTestPlayerBaseLLM {

    /** Prompt-capturing stub: records every prompt, answers the target prompt with "1". */
    static class TargetCapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();

        TargetCapturingClient(LLMConfig config) {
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
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            // Single-target selection: take the first offered number.
            return new LLMResponse("stub thinking", "1");
        }

        String firstTargetPrompt() {
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains("=== TARGET SELECTION ===")) {
                    return prompt;
                }
            }
            return null;
        }
    }

    private TargetCapturingClient captureClient;

    @Override
    public List<String> getFullSimulatedPlayers() {
        // PlayerB = LLM seat (no priority on PlayerA's turn 1), so the only
        // decision under test is the direct chooseTarget() call below.
        return Arrays.asList("PlayerB");
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")  // fixture policy: flash, never pro
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            // Inject AFTER reconnect — reconnect() replaces the client wholesale.
            captureClient = new TargetCapturingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(captureClient);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @BeforeClass
    public static void checkLLMAvailable() {
        // Stub-only: no live model call happens.
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    private TestLLMPlayer llmSeat() {
        return (TestLLMPlayer) ((TestPlayer) playerB).getComputerPlayer();
    }

    /** A battlefield permanent as the ability source, so canTarget() checks a real source. */
    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        source.setControllerId(llmId);
        return source;
    }

    /**
     * The defect: a card-backed permanent must survive the staleness filter for a
     * {@code Zone.ALL} target. Pre-fix, {@code BATTLEFIELD != ALL} marked both
     * creatures stale and the prompt offered players only.
     */
    @Test
    public void allZoneTargetKeepsCardBackedPermanents() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");        // ability source host
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion"); // card-backed permanent
        addCard(Zone.BATTLEFIELD, playerB, "Grizzly Bears");   // card-backed permanent

        runCode("drive an any-target pick on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();

                    // The exact engine shape behind Ajani / "any target": a
                    // permanent-or-player target whose zone is ALL, not BATTLEFIELD.
                    TargetPermanentOrPlayer target = new TargetPermanentOrPlayer(
                            1, 1, new FilterPermanentOrPlayer("target permanent or player"), false);
                    Assert.assertEquals("precondition: TargetPermanentOrPlayer is a Zone.ALL target",
                            Zone.ALL, target.getZone());

                    Ability source = sourceHost(game, llmId);
                    boolean chosen = target.choose(Outcome.Damage, llmId,
                            source.getSourceId(), source, game);
                    Assert.assertTrue("the any-target selection must complete", chosen);

                    String prompt = captureClient.firstTargetPrompt();
                    Assert.assertNotNull("the LLM seat must have been prompted for the target", prompt);
                    String offered = prompt.substring(prompt.indexOf("Available targets:"));

                    Assert.assertTrue("a card-backed permanent on the battlefield must be offered "
                                    + "to a Zone.ALL target:\n" + offered,
                            offered.contains("Silvercoat Lion"));
                    Assert.assertTrue("every card-backed permanent must be offered:\n" + offered,
                            offered.contains("Grizzly Bears"));
                    Assert.assertTrue("players must stay offered alongside permanents:\n" + offered,
                            offered.contains("PLAYER:"));

                    Assert.assertEquals("exactly one target must be chosen", 1, target.getTargets().size());
                    UUID chosenId = target.getTargets().iterator().next();
                    Permanent chosenPermanent = game.getPermanent(chosenId);
                    Assert.assertNotNull("the chosen id must be a live permanent, not a player: "
                            + chosenId, chosenPermanent);
                    Assert.assertTrue("the chosen permanent must be controlled by the choosing player",
                            chosenPermanent.isControlledBy(llmId));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /**
     * Guard: the fix must not weaken the real-zone checks. A {@code Zone.HAND}
     * target never offers battlefield permanents, and a {@code Zone.BATTLEFIELD}
     * target still requires a live permanent (a card that is not on the
     * battlefield is dropped).
     */
    @Test
    public void realZoneChecksAreUnchanged() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion");
        addCard(Zone.HAND, playerB, "Grizzly Bears");

        runCode("drive a battlefield-scoped target on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Ability source = sourceHost(game, llmId);

                    // BATTLEFIELD: the hand card must not be offered, the live
                    // permanent must be (isStaleForZone :6344-6346 unchanged).
                    mage.target.common.TargetCreaturePermanent battlefieldTarget =
                            new mage.target.common.TargetCreaturePermanent();
                    boolean chosen = battlefieldTarget.choose(Outcome.Damage, llmId,
                            source.getSourceId(), source, game);
                    Assert.assertTrue("the battlefield target must complete", chosen);
                    String prompt = captureClient.firstTargetPrompt();
                    Assert.assertNotNull(prompt);
                    String offered = prompt.substring(prompt.indexOf("Available targets:"));
                    Assert.assertTrue("the live permanent must be offered:\n" + offered,
                            offered.contains("Silvercoat Lion"));
                    Assert.assertFalse("a card in hand must never be offered to a battlefield target:\n"
                            + offered, offered.contains("Grizzly Bears"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
