package org.mage.test.LLM;

import mage.constants.MultiAmountType;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import mage.util.MultiAmountMessage;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Regression for the lost trample excess.
 *
 * <p><b>Defect.</b> {@code LLMPlayer.getMultiAmountWithIndividualConstraints}
 * short-circuited ANY single-message distribution to {@code [totalMax]}.
 * CombatGroup opens that callback for a single blocker of a trampling attacker
 * with {@code totalMin} = current lethal damage and {@code totalMax} = the
 * attacker's damage, so a 5/3 trampler blocked by a 3/2 assigned all 5 to the
 * blocker and the defender took 0 trample (one reproduced game: 3 damage vanished,
 * the opponent survived).
 *
 * <p><b>Settled contract.</b> A meaningful singleton range is
 * asked, not auto-answered; only {@code totalMin == totalMax} may skip the
 * call. The prompt asks for the assignment to BLOCKERS (one integer per blocker,
 * stable order, actual names, currently-lethal value, legal bounds, the
 * trample formula and legal examples) and parsing is strict: wrong arity,
 * prose, an out-of-range value or an invalid total is rejected into the bounded
 * correction path and never clamped or substituted.
 *
 * <p>Fixture: the callback is driven directly on the LLM seat with a
 * prompt-capturing stub (no network), exactly as CombatGroup would call it.
 */
public class LLMTrampleDistributionTest extends CardTestPlayerBaseLLM {

    static class CapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        volatile String answer = "2";

        CapturingClient(LLMConfig config) {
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
            if (fullPrompt != null && (fullPrompt.contains("ASSIGN COMBAT DAMAGE — TRAMPLE")
                    || fullPrompt.contains("=== DISTRIBUTE AMOUNT ==="))) {
                return new LLMResponse("stub thinking", answer);
            }
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", "0");
        }

        String tramplePrompt() {
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains("ASSIGN COMBAT DAMAGE — TRAMPLE")) {
                    return prompt;
                }
            }
            return null;
        }

        int count(String marker) {
            int n = 0;
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains(marker)) n++;
            }
            return n;
        }
    }

    private static CapturingClient capture;

    @BeforeClass
    public static void checkLLMAvailable() {
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    @Override
    public List<String> getFullSimulatedPlayers() {
        return Arrays.asList("PlayerB");
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            capture = new CapturingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(capture);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    private TestLLMPlayer llmSeat() {
        return (TestLLMPlayer) ((TestPlayer) playerB).getComputerPlayer();
    }

    /** The exact MultiAmountType CombatGroup builds for a trampling attacker. */
    private static MultiAmountType trampleType() {
        return new MultiAmountType("Assign combat damage (with trample)",
                "Assign combat damage among creatures blocking Eldrazi Linebreaker, P/T: 5/3"
                        + " (Unassigned damage tramples through)");
    }

    private static MultiAmountMessage blocker(String name, int min, int max, int lethal) {
        return new MultiAmountMessage(name + ", P/T: 1/1", min, max, lethal);
    }

    private List<Integer> distribute(TestLLMPlayer llm, mage.game.Game game, List<MultiAmountMessage> messages,
                                     int totalMin, int totalMax) {
        return llm.getMultiAmountWithIndividualConstraints(Outcome.Damage, messages,
                totalMin, totalMax, trampleType(), game);
    }

    /**
     * THE BUG: singleton 2..5 is a MEANINGFUL range. Answering 2 must return
     * [2] (3 trample), answering 5 must return [5] (0 trample) — pre-fix both
     * returned [5] with no provider call.
     */
    @Test
    public void singletonRangeIsAskedAndMapsToTrample() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        setStrictChooseMode(false);

        runCode("ask the singleton trample assignment", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    List<MultiAmountMessage> messages =
                            Arrays.asList(blocker("Insectile Aberration", 0, 5, 2));

                    capture.answer = "2";
                    List<Integer> two = distribute(llm, game, messages, 2, 5);
                    Assert.assertEquals("answer 2 keeps 2 on the blocker", Arrays.asList(2), two);
                    Assert.assertEquals("the remaining 3 tramples through", 3, 5 - two.get(0));

                    capture.answer = "5";
                    List<Integer> five = distribute(llm, game, messages, 2, 5);
                    Assert.assertEquals("answer 5 is all to the blocker", Arrays.asList(5), five);
                    Assert.assertEquals("no damage tramples", 0, 5 - five.get(0));

                    String prompt = capture.tramplePrompt();
                    Assert.assertNotNull("a meaningful singleton range must be prompted", prompt);
                    Assert.assertTrue("the actual blocker must be named:\n" + prompt,
                            prompt.contains("Insectile Aberration"));
                    Assert.assertTrue("current lethal damage must be shown:\n" + prompt,
                            prompt.contains("currently lethal: 2"));
                    Assert.assertTrue("legal bounds must be shown:\n" + prompt,
                            prompt.contains("minimum legal: 0"));
                    Assert.assertTrue("the trample formula must be stated:\n" + prompt,
                            prompt.contains("tramples through to the defender"));
                    Assert.assertTrue("examples must include the lethal split:\n" + prompt,
                            prompt.contains("2 = 3 trample"));
                    Assert.assertTrue("examples must include the all-to-blocker line:\n" + prompt,
                            prompt.contains("5 = 0 trample"));
                    Assert.assertTrue("the answer grammar must demand one integer:\n" + prompt,
                            prompt.contains("EXACTLY 1 integer"));
                    Assert.assertTrue("assigning more than the minimum must be legal:\n" + prompt,
                            prompt.contains("Assigning more than the minimum is legal"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Fixed control: totalMin == totalMax needs no provider call. */
    @Test
    public void fixedSingletonRangeSkipsTheProviderCall() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        setStrictChooseMode(false);

        runCode("fixed 2..2 distribution is answered locally", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    int before = capture.count("ASSIGN COMBAT DAMAGE — TRAMPLE");
                    List<Integer> result = distribute(llm, game,
                            Arrays.asList(blocker("Delver of Secrets", 2, 2, 2)), 2, 2);
                    Assert.assertEquals("a fixed range returns the fixed value", Arrays.asList(2), result);
                    Assert.assertEquals("no provider call for a fixed singleton range",
                            before, capture.count("ASSIGN COMBAT DAMAGE — TRAMPLE"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Three blockers, duplicate names, all five documented assignments. */
    @Test
    public void threeBlockerAssignmentsMapPositionally() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        setStrictChooseMode(false);

        runCode("three-blocker trample assignments", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    List<MultiAmountMessage> messages = Arrays.asList(
                            blocker("Delver of Secrets", 0, 5, 1),
                            blocker("Delver of Secrets", 0, 5, 1),   // duplicate name, distinct position
                            blocker("Dragon's Rage Channeler", 0, 5, 1));
                    String[][] cases = {
                            {"5,0,0", "0"},
                            {"3,1,1", "0"},
                            {"2,2,1", "0"},
                            {"2,1,1", "1"},
                            {"1,1,1", "2"},
                    };
                    for (String[] c : cases) {
                        capture.answer = c[0];
                        List<Integer> result = distribute(llm, game, messages, 3, 5);
                        int sum = result.stream().mapToInt(Integer::intValue).sum();
                        Assert.assertEquals("answer " + c[0] + " must map positionally",
                                Arrays.asList(Integer.parseInt(c[0].split(",")[0]),
                                        Integer.parseInt(c[0].split(",")[1]),
                                        Integer.parseInt(c[0].split(",")[2])),
                                result);
                        Assert.assertEquals("answer " + c[0] + " must leave the documented trample",
                                Integer.parseInt(c[1]), 5 - sum);
                    }
                    String prompt = capture.tramplePrompt();
                    Assert.assertNotNull(prompt);
                    Assert.assertTrue("duplicate names keep two distinct numbered positions:\n" + prompt,
                            prompt.contains("1. Delver of Secrets")
                                    && prompt.contains("2. Delver of Secrets"));
                    Assert.assertTrue("the total range must be shown:\n" + prompt,
                            prompt.contains("Assign between 3 and 5 total damage"));
                    Assert.assertTrue("all three blockers must be enumerated:\n" + prompt,
                            prompt.contains("3. Dragon's Rage Channeler"));
                    Assert.assertTrue("the answer must be positional:\n" + prompt,
                            prompt.contains("EXACTLY 3 comma-separated integers"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Invalid answers take the bounded correction path and are never clamped. */
    @Test
    public void invalidAnswersAreRejectedNotClamped() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        setStrictChooseMode(false);

        runCode("reject invalid trample assignments", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    List<MultiAmountMessage> singleton =
                            Arrays.asList(blocker("Insectile Aberration", 0, 5, 2));

                    for (String bad : new String[]{"6", "0", "2,2", "assign 2", "two"}) {
                        capture.answer = bad;
                        try {
                            distribute(llm, game, singleton, 2, 5);
                            Assert.fail("answer '" + bad + "' must be rejected, never clamped");
                        } catch (RuntimeException expected) {
                            Assert.assertTrue("the rejection must explain the failure: " + expected.getMessage(),
                                    expected.getMessage().contains("rejected after 3 attempts"));
                        }
                    }

                    List<MultiAmountMessage> three = Arrays.asList(
                            blocker("A", 0, 5, 1), blocker("B", 0, 5, 1), blocker("C", 0, 5, 1));
                    for (String bad : new String[]{"5,0", "5,0,0,0", "9,0,0", "2,0,0"}) {
                        capture.answer = bad;
                        try {
                            distribute(llm, game, three, 3, 5);
                            Assert.fail("answer '" + bad + "' must be rejected (arity/range/total)");
                        } catch (RuntimeException expected) {
                            Assert.assertTrue(expected.getMessage().contains("rejected after 3 attempts"));
                        }
                    }
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Strict parser unit checks (no game needed). */
    @Test
    public void strictParserAcceptsOnlyPlainIntegers() {
        Assert.assertEquals(Arrays.asList(2), LLMPlayer.parseMultiAmountAnswerStrict("2", 1));
        Assert.assertEquals(Arrays.asList(2, 1, 1), LLMPlayer.parseMultiAmountAnswerStrict("2, 1, 1", 3));
        Assert.assertEquals(Arrays.asList(2, 1, 1), LLMPlayer.parseMultiAmountAnswerStrict("2,1,1.", 3));
        Assert.assertEquals(Arrays.asList(2, 1, 1), LLMPlayer.parseMultiAmountAnswerStrict("\"2,1,1\"", 3));
        Assert.assertNull("wrong arity", LLMPlayer.parseMultiAmountAnswerStrict("2,1", 3));
        Assert.assertNull("prose around the numbers is not mined",
                LLMPlayer.parseMultiAmountAnswerStrict("assign 2,1,1", 3));
        Assert.assertNull("no digit extraction from prose",
                LLMPlayer.parseMultiAmountAnswerStrict("2 to the first and 1 to each", 3));
        Assert.assertNull("empty", LLMPlayer.parseMultiAmountAnswerStrict("", 1));
    }

    /** Prompt examples are derived from the real bounds and are legal assignments. */
    @Test
    public void examplesAreLegalAndDynamic() {
        List<MultiAmountMessage> singleton = Arrays.asList(blocker("X", 0, 5, 2));
        List<String> examples = LLMPlayer.trampleExamples(singleton, 2, 5);
        Assert.assertTrue(examples.toString(), examples.contains("2 = 3 trample"));
        Assert.assertTrue(examples.toString(), examples.contains("5 = 0 trample"));

        List<MultiAmountMessage> three = Arrays.asList(
                blocker("A", 0, 5, 1), blocker("B", 0, 5, 1), blocker("C", 0, 5, 1));
        List<String> threeExamples = LLMPlayer.trampleExamples(three, 3, 5);
        Assert.assertTrue(threeExamples.toString(), threeExamples.contains("5,0,0 = 0 trample"));
        Assert.assertTrue(threeExamples.toString(), threeExamples.contains("1,1,1 = 2 trample"));
        Assert.assertTrue("a few examples, never every combination", threeExamples.size() <= 3);
    }
}
