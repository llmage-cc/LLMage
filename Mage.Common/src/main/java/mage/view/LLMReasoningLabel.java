package mage.view;

/**
 * The Swing client's label for an LLM message's reasoning channel. Decided from
 * the reasoning text, whether the provider returned a summary of it, and whether
 * the stored message carries the hidden-reasoning marker (a closed
 * {@code [model_reasoning]} fence with a blank body). No Swing dependency, so
 * the rule is unit-testable.
 */
public final class LLMReasoningLabel {

    /** The fence tokens the server stores around condensed reasoning. */
    public static final String REASONING_FENCE_OPEN = "[model_reasoning]";
    public static final String REASONING_FENCE_CLOSE = "[/model_reasoning]";

    /** The label a reasoning section has always used. */
    public static final String THINKING = "THINKING";
    /** The label for provider-written reasoning summaries. */
    public static final String THINKING_SUMMARY = "THINKING (SUMMARY)";
    /** The web client's English placeholder for hidden reasoning. */
    public static final String HIDDEN = "This model does not share its reasoning.";

    private LLMReasoningLabel() {
    }

    /**
     * The label for a reasoning section, or null when there is no reasoning to
     * show and the message keeps its ordinary rendering.
     */
    public static String label(String reasoningText, boolean summarized, boolean hiddenMarkerPresent) {
        if (reasoningText != null && !reasoningText.trim().isEmpty()) {
            return summarized ? THINKING_SUMMARY : THINKING;
        }
        return hiddenMarkerPresent ? HIDDEN : null;
    }

    /** True when the stored message has a closed reasoning fence with a blank body. */
    public static boolean hiddenMarkerPresent(String storedMessage) {
        int[] fence = fence(storedMessage);
        if (fence == null || fence[2] < 0) {
            return false;
        }
        return storedMessage.substring(fence[1], fence[2]).trim().isEmpty();
    }

    /** The reasoning text of the stored message, or null when it carries no fence. */
    public static String reasoningBody(String storedMessage) {
        int[] fence = fence(storedMessage);
        if (fence == null) {
            return null;
        }
        int end = fence[2] >= 0 ? fence[2] : storedMessage.length();
        return storedMessage.substring(fence[1], end).trim();
    }

    /** The stored message without its reasoning fence. */
    public static String answerPart(String storedMessage) {
        int[] fence = fence(storedMessage);
        return fence == null ? storedMessage : storedMessage.substring(0, fence[0]).trim();
    }

    /**
     * {open index, body start, close index or -1} of the server's trailing fence.
     * The message's fence tokens are paired in order: the server appends its fence
     * after the answer and stores the answer verbatim
     * ({@code LLMClient.buildAssistantMessage}), so only the fence that ends the
     * message is the server's own. A fence a model wrote inside its answer closes
     * before the answer goes on and stays plain text. An opener with no closer is
     * reasoning to the end of the message, as in
     * {@code LLMPlayer.stripReasoningFence}.
     */
    private static int[] fence(String storedMessage) {
        if (storedMessage == null) {
            return null;
        }
        int end = endOfText(storedMessage);
        int close = end - REASONING_FENCE_CLOSE.length();
        if (close >= 0 && storedMessage.startsWith(REASONING_FENCE_CLOSE, close)) {
            int open = matchingOpen(storedMessage, close);
            if (open >= 0) {
                return new int[]{open, open + REASONING_FENCE_OPEN.length(), close};
            }
        }
        int open = unclosedOpen(storedMessage);
        return open < 0 ? null : new int[]{open, open + REASONING_FENCE_OPEN.length(), -1};
    }

    /** The opener that pairs with the closer at {@code close}, or -1 when it has none. */
    private static int matchingOpen(String storedMessage, int close) {
        int depth = 1;
        int i = close - 1;
        while (i >= 0) {
            int nextClose = storedMessage.lastIndexOf(REASONING_FENCE_CLOSE, i);
            int nextOpen = storedMessage.lastIndexOf(REASONING_FENCE_OPEN, i);
            if (nextOpen < 0) {
                return -1;
            }
            if (nextClose > nextOpen) {
                depth++;
                i = nextClose - 1;
            } else {
                depth--;
                if (depth == 0) {
                    return nextOpen;
                }
                i = nextOpen - 1;
            }
        }
        return -1;
    }

    /** The first opener with no closer after it, or -1. */
    private static int unclosedOpen(String storedMessage) {
        int lastClose = storedMessage.lastIndexOf(REASONING_FENCE_CLOSE);
        return storedMessage.indexOf(REASONING_FENCE_OPEN,
                lastClose < 0 ? 0 : lastClose + REASONING_FENCE_CLOSE.length());
    }

    /** The index just past the message's last non-whitespace character. */
    private static int endOfText(String storedMessage) {
        int end = storedMessage.length();
        while (end > 0 && Character.isWhitespace(storedMessage.charAt(end - 1))) {
            end--;
        }
        return end;
    }
}
