package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Validation and dispatch must read the SAME action menu.
 *
 * <p>Pre-fix defect (verified in the postgame parser analysis):
 * {@code chatAndRecord} performs one format correction and, when it fails,
 * returns the <b>original</b> answer — the one its own validator rejected
 * ({@code LLMPlayer.java:1743-1748}). {@code promptAndExecute} then called
 * {@code menu.numberFor(resp.answer)} → {@code parseFirstNumber}, which mines
 * the FIRST INTEGER out of the first line. A rejected prose answer therefore
 * still dispatched a number: {@code "Turn 19, …"} became action 19 (fallback
 * pass), and a sentence starting {@code "1 card in hand …"} became a real
 * action. 395 fallback lines across 13 games came from this path; 0 of them
 * were bare numbers.
 *
 * <p>Post-fix contract pinned here (OFFLINE — the provider call is stubbed; no
 * network, no server):
 * <ol>
 *   <li>a prose answer whose first integer is 19 is NEVER parsed and takes the
 *       legal pass fallback;</li>
 *   <li>a prose answer whose first integer collides with an OFFERED action is
 *       also not dispatched (the strong form of the same defect);</li>
 *   <li>a well-formed action number still dispatches normally;</li>
 *   <li>the lone-action "yes"/"no" compatibility interpretation still works;</li>
 *   <li>the menu's selectable range still includes the CONCEDE slot — the
 *       reason a range check alone cannot fix the concede case (kept here as the shared
 *       precondition for {@link LLMConcedeConfirmationTest}).</li>
 * </ol>
 *
 * <p>Compile-only in this suite; run with:
 * {@code mvn -o -pl Mage.Tests -am -Dtest=LLMPriorityValidationDispatchTest -DfailIfNoTests=false test}
 */
public class LLMPriorityValidationDispatchTest extends CardTestPlayerBaseLLM {

    /** Stub provider shared with the test body; re-created by createPlayer. */
    private static LadderProbeStubClient stub;
    /** The LLM seat, for reading the private decision self-log. */
    private static TestLLMPlayer llmSeat;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence range) {
        if ("PlayerA".equals(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, range, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("priority-validation-stub")
                    .temperature(0.0)
                    .maxTokens(1024)
                    .timeoutSeconds(5)
                    .deckAssessmentEnabled(false)
                    .concedeEnabled(true)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            stub = new LadderProbeStubClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(stub);
            llmSeat = llmPlayer;
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true); // the LLM seat takes priority itself
            return testPlayer;
        }
        return super.createPlayer(name, range);
    }

    /** Snapshot of the seat's private decision self-log (the postgame digest). */
    private static List<String> selfLog() {
        try {
            java.lang.reflect.Field f = LLMPlayer.class.getDeclaredField("selfLog");
            f.setAccessible(true);
            synchronized (f.get(llmSeat)) {
                return new ArrayList<>((List<String>) f.get(llmSeat));
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("cannot read LLMPlayer.selfLog", e);
        }
    }

    @Before
    public void resetStub() {
        if (stub != null) {
            stub.reset();
        }
    }

    /** One castable creature, no land in hand → exactly ONE offered action. */
    private void oneActionBoard() {
        addCard(Zone.BATTLEFIELD, playerA, "Plains", 2);
        addCard(Zone.HAND, playerA, "Silvercoat Lion", 1);
        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
    }

    /**
     * The claim's exact shape: prose whose first integer is 19. 19 is outside
     * this menu's range, so the OLD code also fell back here; the assertion
     * that matters is that no number was parsed at all (the failure report says
     * so) and the creature stayed in hand.
     */
    @Test
    public void proseAnswerWithFirstIntegerNineteenIsNotParsed() {
        stub.priorityAnswer = "Turn 19, opponent's turn — I should keep mana up and hold the Lion.";
        oneActionBoard();

        execute();

        assertHandCount(playerA, "Silvercoat Lion", 1);
        assertPermanentCount(playerA, "Silvercoat Lion", 0);
        Assert.assertFalse("a prose priority answer must not end the game",
                currentGame.checkIfGameIsOver());
        Assert.assertTrue("the pre-fix correction round must still run (prose was rejected once)",
                stub.promptsSeen.stream().anyMatch(p ->
                        p.contains("That answer is not in the correct format")));
        Assert.assertTrue("the fallback must fire and say the answer was NOT parsed; selfLog="
                        + selfLog(),
                selfLog().stream().anyMatch(line ->
                        line.contains("was NOT parsed for an action number")
                                && line.contains("pass priority")));
    }

    /**
     * RED pre-fix / GREEN post-fix: the prose's first integer collides with a
     * number the menu DID offer (1 = Cast: Silvercoat Lion). Pre-fix,
     * {@code parseFirstNumber} returned 1 and the Lion was cast although the
     * answer had failed validation. Post-fix the answer is rejected by the
     * shared menu and never parsed.
     */
    @Test
    public void proseAnswerWithFirstIntegerEqualToAnOfferedActionIsNotDispatched() {
        stub.priorityAnswer = "1 card in hand — the Lion can wait, I will keep mana up.";
        oneActionBoard();

        execute();

        assertPermanentCount(playerA, "Silvercoat Lion", 0);
        assertHandCount(playerA, "Silvercoat Lion", 1);
        Assert.assertFalse(currentGame.checkIfGameIsOver());
    }

    /** A well-formed offered number still dispatches the chosen action. */
    @Test
    public void validActionNumberStillDispatches() {
        stub.priorityAnswer = "1";
        oneActionBoard();

        execute();

        assertPermanentCount(playerA, "Silvercoat Lion", 1);
        Assert.assertFalse(currentGame.checkIfGameIsOver());
    }

    /**
     * Backwards compatibility: the lone-action "yes"/"no" interpretation is a
     * deliberate whole-word path, not prose mining. "yes" still takes the only
     * real action.
     */
    @Test
    public void loneActionYesStillMeansTakeTheAction() {
        stub.priorityAnswer = "yes";
        oneActionBoard();

        execute();

        assertPermanentCount(playerA, "Silvercoat Lion", 1);
    }

    /**
     * The concede precondition, pinned so the next reader cannot conclude that
     * "move the concede branch after the range check" fixes anything:
     * {@code isSelectable} and the menu validator both accept {@code n+5}.
     */
    @Test
    public void menuSelectableRangeStillIncludesTheConcedeSlot() {
        LLMPlayer.ActionMenu menu = LLMPlayer.actionMenuForTest(
                Arrays.asList("Cast: Silvercoat Lion ({1}{W})"), true);

        Assert.assertEquals("one real action", 1, menu.actionCount());
        Assert.assertEquals("n + 5 = the CONCEDE slot", 6, menu.maxNumber());
        Assert.assertTrue("isSelectable accepts the CONCEDE slot", menu.isSelectable(6));
        Assert.assertTrue("the menu validator accepts it too (so validation cannot be the guard)",
                menu.test("6"));
        Assert.assertTrue("and 6 is exactly the concede number", menu.isConcedeNumber(6));
        Assert.assertFalse("a number past the slot is still rejected", menu.isSelectable(7));
    }

    /**
     * Provider stub: answers every prompt from the test-controlled fields and
     * records the full prompt text. The three chat entry points are the ones
     * the retry ladder uses (plain / terse stop / no-thinking final rung).
     */
    static final class LadderProbeStubClient extends LLMClient {

        final List<String> promptsSeen = new ArrayList<>();
        volatile String priorityAnswer = "0";
        volatile String concedeAnswer = "no";

        LadderProbeStubClient(LLMConfig config) {
            super(config);
        }

        void reset() {
            promptsSeen.clear();
            priorityAnswer = "0";
            concedeAnswer = "no";
        }

        boolean sawConcedeConfirmation() {
            return promptsSeen.stream().anyMatch(p -> p.contains("=== CONCEDE CONFIRMATION ==="));
        }

        private LLMResponse respond(String fullPrompt) {
            promptsSeen.add(fullPrompt);
            if (fullPrompt != null && fullPrompt.contains("=== CONCEDE CONFIRMATION ===")) {
                return new LLMResponse("", concedeAnswer);
            }
            return new LLMResponse("stub thinking", priorityAnswer);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn,
                                            String phaseStep, String effortOverride) {
            return respond(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn,
                                                    String phaseStep, String effortOverride,
                                                    String stopSequence) {
            return respond(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn,
                                                      String phaseStep, String effortOverride) {
            return respond(fullPrompt);
        }
    }
}
