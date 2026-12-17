package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cards the engine allows casting from a non-hand zone must appear
 * on the priority menu.
 *
 * <p>The defect (verified in the postgame choice-list analysis):
 * the non-hand loop of
 * {@code buildActionList} kept only {@code PlayLandAbility}, so a card exiled
 * by Dauthi Voidwalker ("You may play it this turn without paying its mana
 * cost") produced no action at all. In the reported game the model chose
 * Murktide Regent through the Voidwalker target prompt, the next priority menu
 * offered only fetchland activations, and Murktide stayed in exile.
 *
 * <p>Scenario: playerB (LLM) controls Dauthi Voidwalker. Scripted playerA casts
 * Murktide Regent and then Doom Blade on its own Murktide, so BOTH cards are
 * exiled with void counters (the Doom Blade too). On turn 2 the stub activates
 * Dauthi and picks the exiled Murktide only; every later priority prompt is
 * scanned by the stub. The menu must offer
 * {@code Cast from exile zone: Murktide Regent ...} and must NOT offer the other
 * exiled card — the engine's play permission is per card, not per exile zone.
 *
 * <p>No live model calls.
 */
public class LLMActionListExileCastTest extends CardTestPlayerBaseLLM {

    /** Prompt text seen by the stub, for post-game assertions. */
    private DauthiStubClient stub;

    @Override
    public List<String> getFullSimulatedPlayers() {
        return java.util.Arrays.asList("PlayerB");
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
            // Stub after reconnect (reconnect replaces the client wholesale).
            stub = new DauthiStubClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(stub);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Drive: pass by default, activate Dauthi Voidwalker on turn 2, pick the
     * exiled Murktide at the target prompt, then record every priority prompt.
     */
    static class DauthiStubClient extends mage.player.llm.LLMClient {
        boolean activatedDauthi = false;
        final List<String> priorityPrompts = new ArrayList<>();

        DauthiStubClient(mage.player.llm.LLMConfig config) { super(config); }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            String answer = "0";
            if ("priority".equals(promptType)) {
                priorityPrompts.add(fullPrompt);
                if (!activatedDauthi && turn != null && turn == 2) {
                    String idx = actionNumberFor(fullPrompt, "Activate: Dauthi Voidwalker");
                    if (idx != null) {
                        activatedDauthi = true;
                        answer = idx;
                    }
                }
            } else if ("target".equals(promptType)) {
                // Choose the exiled Murktide by name — never rely on list order
                // (Doom Blade is exiled with a void counter too).
                String idx = numberedLineContaining(fullPrompt, "Murktide Regent");
                if (idx != null) {
                    answer = idx;
                }
            }
            return new mage.player.llm.LLMResponse("stub", answer);
        }
    }

    /** Number of the action-list line "{n}. ...needle...", or null. */
    static String actionNumberFor(String prompt, String needle) {
        Matcher m = Pattern.compile("(?m)^(\\d+)\\. .*" + Pattern.quote(needle) + ".*$").matcher(prompt);
        return m.find() ? m.group(1) : null;
    }

    /** Number of the first prompt line "{n}. ...needle...", or null. */
    static String numberedLineContaining(String prompt, String needle) {
        return actionNumberFor(prompt, needle);
    }

    @Test
    public void murktideOfferedAsCastFromExileAfterDauthiGrant() {
        // LLM seat: the Dauthi Voidwalker that grants the free cast.
        addCard(Zone.BATTLEFIELD, playerB, "Dauthi Voidwalker", 1);
        // Scripted seat: casts Murktide, then kills it with Doom Blade so the
        // Voidwalker replacement exiles it with a void counter.
        addCard(Zone.BATTLEFIELD, playerA, "Island", 7);
        addCard(Zone.BATTLEFIELD, playerA, "Swamp", 2);
        addCard(Zone.HAND, playerA, "Murktide Regent", 1);
        addCard(Zone.HAND, playerA, "Doom Blade", 1);

        // Tap the Islands explicitly: Murktide costs {5}{U}{U}, and an order-dependent
        // auto-tap can spend both Swamps on the generic part, leaving Doom Blade ({1}{B})
        // uncastable and aborting the fixture at "Can't find ability to activate".
        activateManaAbility(1, PhaseStep.PRECOMBAT_MAIN, playerA, "{T}: Add {U}", 7);
        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Murktide Regent");
        waitStackResolved(1, PhaseStep.PRECOMBAT_MAIN);
        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Doom Blade", "Murktide Regent");
        waitStackResolved(1, PhaseStep.PRECOMBAT_MAIN);
        checkExileCount("Murktide must be exiled with a void counter", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, "Murktide Regent", 1);

        setStopAt(2, PhaseStep.END_TURN);
        execute();

        Assert.assertTrue("test setup: the LLM seat must have activated Dauthi Voidwalker",
                stub.activatedDauthi);
        Assert.assertTrue("the exiled Murktide must be offered once the Voidwalker grants the play permission;"
                        + " saw prompts: " + stub.priorityPrompts,
                stub.priorityPrompts.stream().anyMatch(p -> p.contains("Cast from exile zone: Murktide Regent")));
        Assert.assertFalse("the other exiled card (Doom Blade) has no play permission and must not be offered;"
                        + " saw prompts: " + stub.priorityPrompts,
                stub.priorityPrompts.stream().anyMatch(p -> p.contains("Cast from exile zone: Doom Blade")));
        // Sanity: without the permission nothing is offered — the menu entry
        // must come from the activation, not from simply sitting in exile.
        Assert.assertTrue("Dauthi's activation must be offered on the menu, saw prompts: " + stub.priorityPrompts,
                stub.priorityPrompts.stream().anyMatch(p -> p.contains("Activate: Dauthi Voidwalker")));
    }
}
