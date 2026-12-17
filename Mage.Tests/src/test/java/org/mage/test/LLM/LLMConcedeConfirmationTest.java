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
import java.util.List;

/**
 * CONCEDE requires an explicit, default-NO confirmation.
 *
 * <p>Verified mechanism (see the postgame concede/forfeit analysis): the
 * CONCEDE number is {@code actionCount + 5}, and the prompt's selectable range
 * INCLUDES it, because {@code ActionMenu.maxNumber()} is
 * {@code actionCount + (concedeEnabled ? 5 : 4)} and {@code isSelectable}
 * accepts {@code 0..maxNumber()}. Moving the concede branch behind the range
 * guard is therefore a no-op. In three v1 games a reasoning blob promoted to
 * the answer ("…7 cards in hand", "Turn 7…", "Turn 6…") was mined for its first
 * integer, which equalled {@code actions+5}, and the seat conceded at 19-20
 * life with no confirmation.
 *
 * <p>Post-fix contract pinned here (OFFLINE — provider stubbed):
 * <ol>
 *   <li>a bare number equal to {@code actions+5} asks ONE explicit yes/no
 *       confirmation;</li>
 *   <li>a NON-exact-yes answer ("no", "forfeit", prose) defaults to NO, passes
 *       priority, and never forfeits the seat;</li>
 *   <li>only an exact "yes" concedes;</li>
 *   <li>a prose answer whose first integer equals the concede slot never even
 *       reaches the confirmation (the menu re-validation rejects it first) and passes;</li>
 *   <li>a normal action number never asks for confirmation.</li>
 * </ol>
 *
 * <p>Compile-only in this suite; run with:
 * {@code mvn -o -pl Mage.Tests -am -Dtest=LLMConcedeConfirmationTest -DfailIfNoTests=false test}
 */
public class LLMConcedeConfirmationTest extends CardTestPlayerBaseLLM {

    /** CONCEDE slot for the one-action fixture: 1 real action + 5. */
    private static final String CONCEDE_NUMBER = "6";

    private static ConcedeStubClient stub;
    private static TestLLMPlayer llmSeat;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence range) {
        if ("PlayerA".equals(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, range, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                    .model("concede-stub")
                    .temperature(0.0)
                    .maxTokens(1024)
                    .timeoutSeconds(5)
                    .deckAssessmentEnabled(false)
                    .concedeEnabled(true)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            stub = new ConcedeStubClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(stub);
            llmSeat = llmPlayer;
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, range);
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

    private static List<String> selfLog() {
        try {
            java.lang.reflect.Field f = LLMPlayer.class.getDeclaredField("selfLog");
            f.setAccessible(true);
            return new ArrayList<>((List<String>) f.get(llmSeat));
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("cannot read LLMPlayer.selfLog", e);
        }
    }

    /**
     * A bare {@code actions+5} is not a concession any more: the engine asks,
     * the model says "no", and priority is passed with the seat intact.
     */
    @Test
    public void numberEqualToActionsPlusFiveAsksAndDefaultsToNo() {
        stub.priorityAnswer = CONCEDE_NUMBER;
        stub.concedeAnswer = "no";
        oneActionBoard();

        execute();

        Assert.assertTrue("the concede number must trigger an explicit confirmation",
                stub.sawConcedeConfirmation());
        Assert.assertFalse("default NO must not end the game",
                currentGame.checkIfGameIsOver());
        Assert.assertFalse("the seat must not be marked lost", playerA.hasLost());
        assertPermanentCount(playerA, "Silvercoat Lion", 0);
        assertHandCount(playerA, "Silvercoat Lion", 1);
        Assert.assertTrue("the decline must be visible in the decision self-log; selfLog="
                        + selfLog(),
                selfLog().stream().anyMatch(line -> line.contains("CONCEDE not confirmed")));
    }

    /**
     * "forfeit" is not "yes": the confirmation must bias to NO and never route
     * through a forfeiting path.
     */
    @Test
    public void nonExactYesAnswerNeverForfeits() {
        stub.priorityAnswer = CONCEDE_NUMBER;
        stub.concedeAnswer = "forfeit";
        oneActionBoard();

        execute();

        Assert.assertTrue(stub.sawConcedeConfirmation());
        Assert.assertFalse("a non-exact-yes answer must not concede or forfeit",
                currentGame.checkIfGameIsOver());
        Assert.assertFalse(playerA.hasLost());
        assertHandCount(playerA, "Silvercoat Lion", 1);
    }

    /** Only the exact word "yes" concedes. */
    @Test
    public void exactYesConcedes() {
        stub.priorityAnswer = CONCEDE_NUMBER;
        stub.concedeAnswer = "yes";
        oneActionBoard();

        execute();

        Assert.assertTrue("an exact 'yes' must concede the game",
                currentGame.checkIfGameIsOver());
        Assert.assertTrue("the confirming seat loses", playerA.hasLost());
        Assert.assertFalse("the opponent must not be marked lost", playerB.hasLost());
    }

    /**
     * The evidence shape: prose whose FIRST INTEGER equals the concede
     * number. It must pass priority and must never reach the confirmation
     * question (the menu re-validation rejects it first).
     */
    @Test
    public void proseWhoseFirstIntegerEqualsTheConcedeSlotPasses() {
        stub.priorityAnswer = CONCEDE_NUMBER + " cards in hand — I will keep mana up and hold the Lion.";
        // A "yes" here would concede if the prose ever reached the confirmation.
        stub.concedeAnswer = "yes";
        oneActionBoard();

        execute();

        Assert.assertFalse("prose must never reach the concede-confirmation branch",
                stub.sawConcedeConfirmation());
        Assert.assertFalse("the game must continue", currentGame.checkIfGameIsOver());
        Assert.assertFalse(playerA.hasLost());
        assertHandCount(playerA, "Silvercoat Lion", 1);
    }

    /** A normal action number is unaffected: no confirmation, real dispatch. */
    @Test
    public void validActionNumberDoesNotAskForConfirmation() {
        stub.priorityAnswer = "1";
        stub.concedeAnswer = "yes"; // would concede if it were ever asked
        oneActionBoard();

        execute();

        Assert.assertFalse("an ordinary action must not ask about conceding",
                stub.sawConcedeConfirmation());
        assertPermanentCount(playerA, "Silvercoat Lion", 1);
        Assert.assertFalse(currentGame.checkIfGameIsOver());
    }

    /**
     * Provider stub: a priority answer and a separate concede-confirmation
     * answer, so the confirmation question can be answered independently.
     */
    static final class ConcedeStubClient extends LLMClient {

        final List<String> promptsSeen = new ArrayList<>();
        volatile String priorityAnswer = "0";
        volatile String concedeAnswer = "no";

        ConcedeStubClient(LLMConfig config) {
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
