package mage.player.llm;

import mage.view.LLMReasoningLabel;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Adversarial edge cases of the Swing reasoning label beyond the four happy states
 * pinned by {@link LLMReasoningLabelTest}: null/empty inputs,
 * a marker with surrounding whitespace, an unclosed fence, both flags at once, and the
 * server-side fill of the flag the dialog reads
 * ({@code LLMClient.ConversationMessage.thinkingSummarized} →
 * {@code LLMConversationView.LLMMessageView.reasoningSummarized}).
 *
 * <p>The case where the fence is not the server's trailing one is a separate class
 * ({@code LLMReasoningLabelFirstFenceDefectTest}) because it is a known defect, not a pin.
 */
public class LLMReasoningLabelEdgeTest {

    private static final String OPEN = LLMClient.REASONING_FENCE_OPEN;
    private static final String CLOSE = LLMClient.REASONING_FENCE_CLOSE;

    // ── null / empty inputs ──────────────────────────────────────────────────

    @Test
    public void nullAndEmptyInputsGiveNoLabel() {
        Assert.assertNull("null text, no marker", LLMReasoningLabel.label(null, false, false));
        Assert.assertNull("empty text, no marker", LLMReasoningLabel.label("", false, false));
        Assert.assertNull("whitespace text, no marker", LLMReasoningLabel.label(" \n\t ", false, false));
        Assert.assertNull("nothing to summarize and no marker", LLMReasoningLabel.label(null, true, false));
        Assert.assertNull("blank text is not summarized reasoning to show",
                LLMReasoningLabel.label("   ", true, false));

        Assert.assertNull("null message has no body", LLMReasoningLabel.reasoningBody(null));
        Assert.assertNull("null message has no answer part", LLMReasoningLabel.answerPart(null));
        Assert.assertFalse("null message is not the marker", LLMReasoningLabel.hiddenMarkerPresent(null));
    }

    // ── marker shapes ────────────────────────────────────────────────────────

    @Test
    public void markerWithSurroundingWhitespaceIsHidden() {
        String stored = "  Pass the turn.  \n  " + OPEN + "  \n \t \n  " + CLOSE + "\n   ";
        Assert.assertTrue("leading/trailing whitespace around the fence is still the marker",
                LLMReasoningLabel.hiddenMarkerPresent(stored));
        Assert.assertEquals("", LLMReasoningLabel.reasoningBody(stored));
        Assert.assertEquals("Pass the turn.", LLMReasoningLabel.answerPart(stored));
        Assert.assertEquals("no reasoning text plus the marker is the hidden placeholder",
                LLMReasoningLabel.HIDDEN, LLMReasoningLabel.label("", false, true));
    }

    @Test
    public void aBareOpenOrBareCloseTokenIsNotTheMarker() {
        Assert.assertFalse("an opener with no closer is not the marker",
                LLMReasoningLabel.hiddenMarkerPresent("Ponder\n" + OPEN + "\n"));
        Assert.assertFalse("a lone closer is not the marker",
                LLMReasoningLabel.hiddenMarkerPresent("Ponder\n" + CLOSE));
        Assert.assertEquals("an unclosed fence's body runs to the end of the message",
                "thinking out loud", LLMReasoningLabel.reasoningBody("Ponder\n" + OPEN + "\nthinking out loud"));
        Assert.assertEquals("the answer stops at an unclosed fence",
                "Ponder", LLMReasoningLabel.answerPart("Ponder\n" + OPEN + "\nthinking out loud"));
    }

    // ── flag combinations ────────────────────────────────────────────────────

    @Test
    public void textWinsOverBothFlags() {
        Assert.assertEquals("text present wins over the summary flag and the marker",
                LLMReasoningLabel.THINKING_SUMMARY, LLMReasoningLabel.label("a summary", true, true));
        Assert.assertEquals("text present wins over the marker",
                LLMReasoningLabel.THINKING, LLMReasoningLabel.label("own reasoning", false, true));
    }

    @Test
    public void markerWithoutTextWinsOverTheSummaryFlag() {
        Assert.assertEquals("nothing to summarize, marker present: the hidden placeholder is the truth",
                LLMReasoningLabel.HIDDEN, LLMReasoningLabel.label(null, true, true));
    }

    // ── the server-side fill the dialog reads ────────────────────────────────

    @Test
    public void addAssistantMessageCarriesTheSummaryFlag() throws Exception {
        Method add = LLMClient.class.getDeclaredMethod(
                "addAssistantMessage", LLMResponse.class, String.class);
        add.setAccessible(true);
        LLMClient client = new LLMClient(new LLMConfig());
        LLMResponse summary = new LLMResponse("provider summary", "Pass.",
                null, null, null, true, null);
        add.invoke(client, summary, "Pass.\n" + OPEN + "\nprovider summary\n" + CLOSE);

        List<LLMClient.ConversationMessage> history = client.getConversationHistory();
        Assert.assertEquals(1, history.size());
        Assert.assertTrue("the stored message must remember that its reasoning text is a summary",
                history.get(0).thinkingSummarized);
        Assert.assertEquals("and the label for it is the summary label",
                LLMReasoningLabel.THINKING_SUMMARY,
                LLMReasoningLabel.label(LLMReasoningLabel.reasoningBody(history.get(0).content), true,
                        LLMReasoningLabel.hiddenMarkerPresent(history.get(0).content)));
    }

    @Test
    public void copyDebugStateKeepsTheSummaryFlag() throws Exception {
        Method add = LLMClient.class.getDeclaredMethod(
                "addAssistantMessage", LLMResponse.class, String.class);
        add.setAccessible(true);
        LLMClient source = new LLMClient(new LLMConfig());
        add.invoke(source, new LLMResponse("provider summary", "Pass.",
                null, null, null, true, null), "Pass.\n" + OPEN + "\nprovider summary\n" + CLOSE);
        add.invoke(source, new LLMResponse("own reasoning", "Swing.",
                null, null, null, false, null), "Swing.\n" + OPEN + "\nown reasoning\n" + CLOSE);

        LLMClient copy = new LLMClient(new LLMConfig());
        copy.copyDebugState(source);

        List<LLMClient.ConversationMessage> copied = copy.getConversationHistory();
        Assert.assertEquals(2, copied.size());
        Assert.assertTrue("copyDebugState must keep the summary flag of message 0",
                copied.get(0).thinkingSummarized);
        Assert.assertFalse("and must not invent one for message 1", copied.get(1).thinkingSummarized);
        Assert.assertEquals("content must be copied verbatim",
                source.getConversationHistory().get(1).content, copied.get(1).content);
    }

    // ── the server fills the view the dialog reads ────────────────────────────

    @Test
    public void theDebugViewCarriesTheSummaryFlagForTheDialog() throws Exception {
        org.mage.test.player.TestLLMPlayer seat = new org.mage.test.player.TestLLMPlayer(
                "Seat", mage.constants.RangeOfInfluence.ONE, 0);
        seat.getLLMConfig().model("stub-model");
        seat.reconnect();
        LLMClient client = seat.clientForTest();
        Assert.assertNotNull("test setup: the seat must expose its client", client);

        Method add = LLMClient.class.getDeclaredMethod(
                "addAssistantMessage", LLMResponse.class, String.class);
        add.setAccessible(true);
        add.invoke(client, new LLMResponse("provider summary", "Pass.",
                null, null, null, true, null), "Pass.\n" + OPEN + "\nprovider summary\n" + CLOSE);
        add.invoke(client, new LLMResponse("own reasoning", "Swing.",
                null, null, null, false, null), "Swing.\n" + OPEN + "\nown reasoning\n" + CLOSE);

        mage.view.LLMConversationView view = seat.getLLMDebugData();
        Assert.assertNotNull("the seat has history, so the debug view must exist", view);
        List<mage.view.LLMConversationView.LLMMessageView> assistant =
                new java.util.ArrayList<>();
        for (mage.view.LLMConversationView.LLMMessageView message : view.messages) {
            if ("assistant".equals(message.role)) {
                assistant.add(message);
            }
        }
        Assert.assertEquals(2, assistant.size());
        Assert.assertTrue("LLMPlayer must copy ConversationMessage.thinkingSummarized into "
                + "LLMConversationView.LLMMessageView.reasoningSummarized",
                assistant.get(0).reasoningSummarized);
        Assert.assertFalse("and must leave a non-summary message false", assistant.get(1).reasoningSummarized);
        Assert.assertEquals("the rule applied to what the view carries yields the summary label",
                LLMReasoningLabel.THINKING_SUMMARY,
                LLMReasoningLabel.label(LLMReasoningLabel.reasoningBody(assistant.get(0).content),
                        assistant.get(0).reasoningSummarized,
                        LLMReasoningLabel.hiddenMarkerPresent(assistant.get(0).content)));
    }

    // ── the streaming label's dialect gate ───────────────────────────────────
    @Test
    public void dialectDecidesTheStreamingSummaryLabel() {
        Assert.assertFalse("chat-completions returns raw reasoning, not a summary",
                new LLMClient(new LLMConfig()).isThinkingSummarizedDialect());
        Assert.assertTrue("the Responses API returns reasoning summaries",
                new LLMClient(new LLMConfig().apiDialect("openai-responses")).isThinkingSummarizedDialect());
        Assert.assertTrue("Anthropic's summarized thinking is a provider summary",
                new LLMClient(new LLMConfig().apiDialect("anthropic-messages")).isThinkingSummarizedDialect());
    }
}
