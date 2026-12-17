package mage.player.llm;

import mage.view.LLMReasoningLabel;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Method;

/**
 * Regression test: the label rule splits at the server's trailing fence instead
 * of the first fence in the stored message.
 *
 * <p>{@code LLMClient.buildAssistantMessage} stores {@code answer} followed by a
 * trailing {@code [model_reasoning]…[/model_reasoning]} fence. Models also
 * <em>mimic</em> that fence inside their own answer — the very behaviour
 * {@code LLMPlayer.stripReasoningFence} exists for ("models mimic the stored
 * [model_reasoning] fence in their own answers"). The server stores
 * {@code resp.answer} unmodified, so a real stored assistant message can carry
 * two fences: the model's stray one inside the answer, and the server's real one
 * at the end.
 *
 * <p>{@code LLMReasoningLabel.fence} takes the FIRST opener
 * ({@code storedMessage.indexOf(REASONING_FENCE_OPEN)}), so on such a message
 * {@code LLMDebugDialog} shows the model's mimic text as the THINKING block and
 * truncates the visible answer at the mimic token: everything the model wrote
 * after it — including the server's real reasoning — disappears from the window.
 * Before this merge the dialog printed the stored message raw, so no text was
 * lost; this class pins the two properties the window must keep.
 */
public class LLMReasoningLabelFirstFenceDefectTest {

    private static final String OPEN = LLMClient.REASONING_FENCE_OPEN;
    private static final String CLOSE = LLMClient.REASONING_FENCE_CLOSE;

    private static final String ANSWER_WITH_MIMIC =
            "Pick Ponder for the card name.\n"
                    + OPEN + "\nI think Ponder is the best card here.\n" + CLOSE + "\n"
                    + "Confidence: high";
    private static final String SERVER_REASONING = "Server-side real reasoning.";

    /** The exact text the server stores (built by the real emitter, not by hand). */
    private static String storedMessage() throws Exception {
        Method build = LLMClient.class.getDeclaredMethod("buildAssistantMessage", LLMResponse.class);
        build.setAccessible(true);
        LLMResponse resp = new LLMResponse(SERVER_REASONING, ANSWER_WITH_MIMIC,
                new LLMResponse.Usage(10, 20, 30, 0));
        return (String) build.invoke(new LLMClient(new LLMConfig()), resp);
    }

    @Test
    public void aMimickedFenceInTheAnswerMustNotTruncateTheVisibleAnswer() throws Exception {
        String stored = storedMessage();
        Assert.assertTrue("test premise: the stored message really carries two fences",
                stored.indexOf(OPEN) != stored.lastIndexOf(OPEN));

        Assert.assertEquals("the debug window must keep the whole answer (the model's stray "
                        + "fence text included) and drop only the server's trailing fence",
                ANSWER_WITH_MIMIC,
                LLMReasoningLabel.answerPart(stored));
    }

    @Test
    public void aMimickedFenceInTheAnswerMustNotBeShownAsTheReasoning() throws Exception {
        String stored = storedMessage();

        Assert.assertEquals("the THINKING block must show the server's reasoning, not the "
                        + "model's imitation of it",
                SERVER_REASONING,
                LLMReasoningLabel.reasoningBody(stored));
    }
}
