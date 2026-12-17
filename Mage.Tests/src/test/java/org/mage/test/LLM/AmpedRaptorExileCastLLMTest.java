package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.counters.CounterType;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * The reported Amped Raptor no-op, reproduced on the seat's own fixture.
 *
 * <p>The report: Amped Raptor enters, exiles Pyroblast, the seat answers
 * {@code yes} to "Cast spell by paying energy instead of mana (Pyroblast)?"
 * with blue Tamiyo on the other side — and nothing follows: no cast, no energy
 * spent, no error and no CHOOSE MODE step.
 *
 * <p>Root cause at the time: {@code AmpedRaptorEffect} asks the seat which spell
 * ability to cast ({@code chooseAbilityForCast}), and that method filtered the
 * card's spell abilities with the CURRENT mode's targets. Pyroblast's first
 * printed mode counters a spell, so on an empty stack the only ability was
 * dropped, {@code chooseAbilityForCast} returned null, and the effect silently
 * skipped the cast. Fixed with the mode-aware {@code canChooseTarget} gate in
 * {@code chooseAbilityForCast}. This test pins the exact reported
 * path so it cannot regress: the {@code yes} must end in a cast that pays one
 * energy and destroys the blue permanent.
 *
 * <p>Stub client only — no network, no key.
 */
public class AmpedRaptorExileCastLLMTest extends CardTestPlayerBaseLLM {

    /** The LLM seat's stub; created during the game setup in @Before. */
    private static AmpedRaptorStub activeStub = null;

    @After
    public void resetStub() {
        activeStub = null;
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
            activeStub = new AmpedRaptorStub(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(activeStub);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Answers, in order: cast Amped Raptor from hand, yes to the exile cast
     * question, the Tamiyo line on the target prompt; passes ("0") everywhere
     * else. Deterministic stand-in for the seat's decision.
     */
    static class AmpedRaptorStub extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        volatile boolean castRaptor = false;
        /** Answer NO to the exile cast question, so the exiled card stays put for a direct gate probe. */
        volatile boolean declineExileCast = false;
        volatile boolean sawRaptorEntry = false;
        volatile boolean sawExileCastQuestion = false;
        volatile boolean sawModePrompt = false;
        volatile boolean sawTargetPrompt = false;

        AmpedRaptorStub(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answer(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answer(fullPrompt);
        }

        private LLMResponse answer(String fullPrompt) {
            prompts.add(fullPrompt);
            String prompt = fullPrompt == null ? "" : fullPrompt;
            if (prompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            if (prompt.contains("=== AVAILABLE ACTIONS ===")) {
                if (!castRaptor) {
                    Integer index = numberedLineAfter(prompt, "=== AVAILABLE ACTIONS ===", "Cast: Amped Raptor");
                    if (index != null) {
                        castRaptor = true;
                        sawRaptorEntry = true;
                        return new LLMResponse("stub thinking", String.valueOf(index));
                    }
                }
                return new LLMResponse("stub thinking", "0");
            }
            if (prompt.contains("=== YES/NO DECISION ===")
                    && prompt.contains("Cast spell by paying energy instead of mana")) {
                sawExileCastQuestion = true;
                return new LLMResponse("stub thinking", declineExileCast ? "no" : "yes");
            }
            if (prompt.contains("=== CHOOSE MODE ===")) {
                // Not expected for the reported board (only the destroy mode can
                // target), but answer anyway so a regression shows up as a wrong
                // game state instead of a hung prompt.
                sawModePrompt = true;
                return new LLMResponse("stub thinking", "1");
            }
            if (prompt.contains("=== TARGET SELECTION ===") && prompt.contains("Tamiyo")) {
                Integer index = numberedLineAfter(prompt, "Available targets:", "Tamiyo, Inquisitive Student");
                if (index != null) {
                    sawTargetPrompt = true;
                    return new LLMResponse("stub thinking", String.valueOf(index));
                }
            }
            return new LLMResponse("stub thinking", "0");
        }

        /** The number of the first "N. ..." line after marker that contains needle. */
        private static Integer numberedLineAfter(String prompt, String marker, String needle) {
            int start = prompt.indexOf(marker);
            if (start < 0) return null;
            for (String line : prompt.substring(start + marker.length()).split("\n")) {
                String trimmed = line.trim();
                int dot = trimmed.indexOf(". ");
                if (dot <= 0) continue;
                String number = trimmed.substring(0, dot);
                if (!number.matches("\\d+")) continue;
                if (trimmed.contains(needle)) return Integer.parseInt(number);
            }
            return null;
        }
    }

    /**
     * The exact reported turn: Amped Raptor is cast from hand, its trigger
     * exiles Pyroblast, the seat answers yes, and the cast must happen — the
     * blue Tamiyo dies and one energy is spent.
     */
    @Test
    public void test_yesToExileCastQuestionProducesThePyroblastCast() {
        Assert.assertNotNull("test setup: the LLM seat's stub must exist", activeStub);
        skipInitShuffling();
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        addCard(Zone.HAND, playerA, "Amped Raptor", 1);
        addCard(Zone.LIBRARY, playerA, "Pyroblast", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Tamiyo, Inquisitive Student", 1); // blue 0/3
        setStrictChooseMode(false);

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Assert.assertTrue("the seat must have cast Amped Raptor from hand", activeStub.sawRaptorEntry);
        Assert.assertTrue("the exile cast question must reach the seat", activeStub.sawExileCastQuestion);
        Assert.assertFalse("with a permanent in play only the destroy mode can target, "
                + "so the mode must be preselected instead of asked", activeStub.sawModePrompt);
        Assert.assertTrue("the yes must lead to target selection, not to silence", activeStub.sawTargetPrompt);

        assertExileCount(playerA, 0);                       // Pyroblast left exile for the stack
        assertGraveyardCount(playerA, "Pyroblast", 1);       // ... and resolved into the graveyard
        assertGraveyardCount(playerB, "Tamiyo, Inquisitive Student", 1);
        assertCounterCount(playerA, CounterType.ENERGY, 2 - 1); // 2 from the Raptor, 1 spent
    }

    /**
     * Direct pin of the gate the reported no-op died at, in the exact state the
     * Amped Raptor effect creates: the card sits in exile, the stack is empty,
     * and only the destroy mode can target. The seat's own
     * {@code chooseAbilityForCast} must accept it.
     *
     * <p>This is the method the card effect calls; the end-to-end test above
     * cannot catch a regression here because the test fixture's
     * {@code TestPlayer.chooseAbilityForCast} short-circuits a single castable
     * ability without asking the seat (TestPlayer.java:4657-4662).
     */
    @Test
    public void test_seatAcceptsTheExiledPyroblastThroughItsOwnCastGate() {
        Assert.assertNotNull("test setup: the LLM seat's stub must exist", activeStub);
        activeStub.declineExileCast = true; // keep Pyroblast in exile for the direct probe
        skipInitShuffling();
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        addCard(Zone.HAND, playerA, "Amped Raptor", 1);
        addCard(Zone.LIBRARY, playerA, "Pyroblast", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Tamiyo, Inquisitive Student", 1); // blue 0/3
        setStrictChooseMode(false);

        runCode("exiled pyroblast is castable through the seat gate", 1, PhaseStep.BEGIN_COMBAT, playerA,
                (info, player, game) -> {
                    LLMPlayer seat = (LLMPlayer) ((TestPlayer) playerA).getComputerPlayer();
                    mage.cards.Card pyroblast = null;
                    for (mage.cards.Card card : game.getExile().getAllCards(game)) {
                        if ("Pyroblast".equals(card.getName())) {
                            pyroblast = card;
                        }
                    }
                    Assert.assertNotNull("test setup: Pyroblast must be in exile after the declined offer", pyroblast);
                    Assert.assertTrue("test setup: the stack must be empty for mode 1 to be unusable",
                            game.getStack().isEmpty());
                    Assert.assertNotNull("the seat's chooseAbilityForCast must accept a modal card whose "
                                    + "destroy mode can target, even though its first mode cannot — a null here "
                                    + "is the reported silent skip",
                            seat.chooseAbilityForCast(pyroblast, game, true));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Assert.assertTrue("the exile cast question must have reached the seat", activeStub.sawExileCastQuestion);
        assertExileCount(playerA, "Pyroblast", 1); // declined, so it stays exiled
    }
}
