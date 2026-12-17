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
 * Transforming double-faced cards must appear on the priority menu.
 *
 * <p>The defect (verified in the postgame choice-list analysis):
 * {@code buildActionList} collected hand
 * cast entries only for {@code SpellAbilityType.BASE}. PlayerImpl.getPlayable
 * surfaces a transforming DFC in hand through its FRONT HALF's
 * {@code TRANSFORMED_LEFT} spell ability, so Ral, Monsoon Mage and Tamiyo,
 * Inquisitive Student never got a {@code Cast:} line in any of the 88
 * transcripts' menus, with mana available or not.
 *
 * <p>No live model calls: the stub answers "0" (pass), and the tests assert on
 * the offered action list instead of on choices.
 */
public class LLMActionListDfcCastTest extends CardTestPlayerBaseLLM {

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

    private static long countContaining(List<String> actions, String needle) {
        return actions.stream().filter(a -> a.contains(needle)).count();
    }

    /**
     * Ral, Monsoon Mage ({1}{R}) in hand with two untapped Mountains: the front
     * face must be castable, exactly once, and the back face must not appear.
     */
    @Test
    public void ralMonsoonMageOfferedAsCast() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        addCard(Zone.HAND, playerA, "Ral, Monsoon Mage", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("Ral, Monsoon Mage in hand with {1}{R} payable must be offered as a cast, got: " + actions,
                            actions.stream().anyMatch(a -> a.equals("Cast: Ral, Monsoon Mage ({1}{R})")));
                    Assert.assertEquals("exactly one cast entry for the card (no duplicate half-card entry), got: " + actions,
                            1, countContaining(actions, "Cast: Ral, Monsoon Mage"));
                    Assert.assertFalse("the transformed back face must not be a separate cast candidate, got: " + actions,
                            actions.stream().anyMatch(a -> a.contains("Ral, Leyline Prodigy")));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * Tamiyo, Inquisitive Student ({U}) in hand with one untapped Island: same
     * requirement — the front face appears as {@code Cast:}, once, with no
     * back-face entry ("Tamiyo, Seasoned Scholar").
     */
    @Test
    public void tamiyoInquisitiveStudentOfferedAsCast() {
        addCard(Zone.BATTLEFIELD, playerA, "Island", 1);
        addCard(Zone.HAND, playerA, "Tamiyo, Inquisitive Student", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertTrue("Tamiyo, Inquisitive Student in hand with {U} payable must be offered as a cast, got: " + actions,
                            actions.stream().anyMatch(a -> a.equals("Cast: Tamiyo, Inquisitive Student ({U})")));
                    Assert.assertEquals("exactly one cast entry for the card (no duplicate half-card entry), got: " + actions,
                            1, countContaining(actions, "Cast: Tamiyo, Inquisitive Student"));
                    Assert.assertFalse("the transformed back face must not be a separate cast candidate, got: " + actions,
                            actions.stream().anyMatch(a -> a.contains("Tamiyo, Seasoned Scholar")));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }

    /**
     * Regression guard for the engine gate: without the mana the card must
     * stay off the menu (the fix accepts DFC spell-ability TYPES, not every
     * DFC in hand).
     */
    @Test
    public void ralNotOfferedWithoutMana() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.HAND, playerA, "Ral, Monsoon Mage", 1);

        runCode("snapshot the offered actions", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    List<String> actions = llm(playerA).actionDescriptionsForTest(game);
                    Assert.assertFalse("an unpayable Ral must not be offered, got: " + actions,
                            actions.stream().anyMatch(a -> a.contains("Cast: Ral, Monsoon Mage")));
                });

        setStopAt(1, PhaseStep.PRECOMBAT_MAIN);
        execute();
    }
}
