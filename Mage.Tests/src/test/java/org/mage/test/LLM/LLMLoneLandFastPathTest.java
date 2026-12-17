package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * In one reviewed benchmark game (#20-#21) the "extra land the
 * model never chose" is the INTENTIONAL trivial-decision fast path, not an
 * action-mapping anomaly.
 *
 * <p><b>Evidence.</b> Exchange #20 offered
 * {@code 1. Play land: Mountain / 2. Cast: Pyroclasm / 3. Cast: Emberheart
 * Challenger}; the model answered {@code 3 mana:L1,L2} and tapped out both
 * lands. The next priority window therefore had exactly one non-pass action —
 * the unused land drop — and {@code LLMPlayer.promptAndExecute} auto-played it
 * with the self-log line {@code Turn 6 Precombat Main: Auto-play land (trivial
 * decision): Play land: Mountain}. The land entering untapped is what made the
 * follow-up {@code Cast: Kumano Faces Kakkazan} (exchange #21) castable. That
 * line and the code (episodes 4/6/7 of the empty-answer reasoning-loop
 * death-spiral investigation) agree:
 * a lone land play is deterministic — one reasonable answer — so the harness
 * deliberately skips the provider call instead of burning a 64K-token
 * reasoning budget on it.
 *
 * <p>These tests pin both halves of that contract, so a future widening of the
 * fast path (or its accidental removal) is caught:
 * <ul>
 *   <li>a window whose ONLY action is a land play is auto-played with ZERO
 *       priority prompts to the model;</li>
 *   <li>a window with a land play AND a castable spell is NOT auto-played — the
 *       model is prompted and the land stays in hand when the stub passes.</li>
 * </ul>
 *
 * <p>Offline and deterministic: the injected client answers "0" (pass priority)
 * and performs no network I/O.
 *
 * <p>Run with:
 * {@code mvn test -pl Mage.Tests -Dtest=LLMLoneLandFastPathTest}
 */
public class LLMLoneLandFastPathTest extends CardTestPlayerBaseLLM {

    /** Stub provider: records every prompt; answers "0" = pass priority. */
    static final class CountingPassClient extends LLMClient {
        private final List<String> promptTypes = new ArrayList<>();
        private final List<String> prompts = new ArrayList<>();

        CountingPassClient(LLMConfig config) {
            super(config);
        }

        private LLMResponse answer(String fullPrompt, String promptType) {
            promptTypes.add(promptType);
            prompts.add(fullPrompt);
            return new LLMResponse("stub", "0");
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answer(fullPrompt, promptType);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answer(fullPrompt, promptType);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answer(fullPrompt, promptType);
        }

        List<String> priorityPrompts() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < promptTypes.size(); i++) {
                if ("priority".equals(promptTypes.get(i))) {
                    out.add(prompts.get(i));
                }
            }
            return out;
        }
    }

    private CountingPassClient client;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence range) {
        TestPlayer testPlayer = super.createPlayer(name, range);
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = (TestLLMPlayer) testPlayer.getComputerPlayer();
            client = new CountingPassClient(llmPlayer.getLLMConfig());
            // reconnect() replaced the live client in super.createPlayer(); inject
            // the stub last so no decision can reach the network.
            llmPlayer.injectTestClient(client);
        }
        return testPlayer;
    }

    private TestLLMPlayer llm() {
        return (TestLLMPlayer) playerA.getComputerPlayer();
    }

    /**
     * A lone land play is the trivial-decision fast path: the land is played
     * WITHOUT a model call. On the pre-fix tree this documents the intended
     * behavior (it is not a bug fix); if the fast path is ever removed, the
     * stub would be prompted, answer "0" (pass), and the Mountain would stay in
     * hand — both assertions below go red.
     */
    @Test
    public void loneLandPlayIsAutoPlayedWithoutAModelCall() {
        addCard(Zone.HAND, playerA, "Mountain", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();

        assertPermanentCount(playerA, "Mountain", 1);

        List<String> log = llm().selfLogForTest();
        Assert.assertTrue("the trivial fast path must record its decision line; selfLog=" + log,
                log.stream().anyMatch(line -> line.contains(
                        "Auto-play land (trivial decision): Play land: Mountain")));
        Assert.assertEquals("a window whose only action is a land play must not "
                        + "spend a priority prompt; prompts=" + client.priorityPrompts(),
                0, client.priorityPrompts().size());
    }

    /**
     * The fast path must stay narrow: with a land play AND a castable spell the
     * menu has two real actions, so the model is prompted. The stub answers
     * "0" (pass), so if the harness auto-played the land anyway the Mountain
     * would be on the battlefield — which is the symptom this pins as NOT
     * happening in a non-trivial window.
     */
    @Test
    public void multiActionWindowDoesNotAutoPlayTheLand() {
        addCard(Zone.HAND, playerA, "Mountain", 1);
        addCard(Zone.HAND, playerA, "Silvercoat Lion", 1);
        addCard(Zone.BATTLEFIELD, playerA, "Plains", 2);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();

        List<String> priorityPrompts = client.priorityPrompts();
        Assert.assertFalse("a multi-action window must be offered to the model, not auto-played",
                priorityPrompts.isEmpty());
        Assert.assertTrue("the offered menu must contain BOTH the land and the cast; prompts="
                        + priorityPrompts,
                priorityPrompts.stream().anyMatch(prompt ->
                        prompt.contains("Play land: Mountain")
                                && prompt.contains("Cast: Silvercoat Lion")));

        assertPermanentCount(playerA, "Mountain", 0);
        List<String> log = llm().selfLogForTest();
        Assert.assertFalse("the trivial fast path must NOT fire when a real choice exists; selfLog="
                        + log,
                log.stream().anyMatch(line -> line.contains("Auto-play land (trivial decision)")));
    }
}
