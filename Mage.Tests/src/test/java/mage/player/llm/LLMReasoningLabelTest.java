package mage.player.llm;

import mage.view.LLMReasoningLabel;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the Swing client's reasoning label rule against the four states the
 * desktop window can show: shared reasoning, a provider-written summary, the
 * hidden-reasoning marker, and no reasoning at all.
 */
public class LLMReasoningLabelTest {

    private static final String ANSWER = "Pass the turn.";

    private static String blankFence() {
        return ANSWER + "\n" + LLMClient.REASONING_FENCE_OPEN + "\n\n"
                + LLMClient.REASONING_FENCE_CLOSE;
    }

    private static String sharedFence(String reasoning) {
        return ANSWER + "\n" + LLMClient.REASONING_FENCE_OPEN + "\n" + reasoning + "\n"
                + LLMClient.REASONING_FENCE_CLOSE;
    }

    @Test
    public void sharedReasoningKeepsTheThinkingLabel() {
        Assert.assertEquals("text present, not summarized",
                LLMReasoningLabel.THINKING,
                LLMReasoningLabel.label("They are tapped out.", false, false));
    }

    @Test
    public void summarizedReasoningSaysSo() {
        Assert.assertEquals("text present, provider summary",
                LLMReasoningLabel.THINKING_SUMMARY,
                LLMReasoningLabel.label("They are tapped out.", true, false));
    }

    @Test
    public void hiddenReasoningUsesTheWebPlaceholder() {
        Assert.assertEquals("no text, marker present",
                "This model does not share its reasoning.",
                LLMReasoningLabel.label(null, false, true));
        Assert.assertEquals("blank text, marker present",
                "This model does not share its reasoning.",
                LLMReasoningLabel.label("   ", false, true));
    }

    @Test
    public void noReasoningAndNoMarkerKeepsTodaysBehaviour() {
        Assert.assertNull("no text, no marker",
                LLMReasoningLabel.label(null, false, false));
        Assert.assertNull("blank text, no marker",
                LLMReasoningLabel.label("", false, false));
    }

    @Test
    public void markerDetectionUsesTheServerMarker() {
        Assert.assertEquals(LLMClient.REASONING_FENCE_OPEN, LLMReasoningLabel.REASONING_FENCE_OPEN);
        Assert.assertEquals(LLMClient.REASONING_FENCE_CLOSE, LLMReasoningLabel.REASONING_FENCE_CLOSE);

        String hidden = blankFence();
        Assert.assertTrue("a closed fence with a blank body is the marker",
                LLMReasoningLabel.hiddenMarkerPresent(hidden));
        Assert.assertEquals("", LLMReasoningLabel.reasoningBody(hidden));
        Assert.assertEquals(ANSWER, LLMReasoningLabel.answerPart(hidden));

        String shared = sharedFence("They are tapped out.");
        Assert.assertFalse("a text-bearing fence is not the marker",
                LLMReasoningLabel.hiddenMarkerPresent(shared));
        Assert.assertEquals("They are tapped out.", LLMReasoningLabel.reasoningBody(shared));
        Assert.assertEquals(ANSWER, LLMReasoningLabel.answerPart(shared));

        Assert.assertFalse("a message without a fence is not the marker",
                LLMReasoningLabel.hiddenMarkerPresent(ANSWER));
        Assert.assertNull(LLMReasoningLabel.reasoningBody(ANSWER));
    }
}
