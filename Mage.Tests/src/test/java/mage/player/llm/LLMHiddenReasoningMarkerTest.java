package mage.player.llm;

import java.lang.reflect.Method;

import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the hidden-reasoning marker in the stored assistant message
 * (settled contract).
 *
 * <p><b>Signal.</b> When a provider bills reasoning tokens but returns no
 * reasoning text, the web client must still show a short placeholder for the
 * hidden reasoning channel. The only signal it reads is the stored assistant
 * message from {@code LLMClient.buildAssistantMessage}: the
 * {@code [model_reasoning]} fence must be PRESENT with a blank body. Before
 * this unit the emitter wrote the fence only when thinking text was non-empty,
 * so a billed-but-hidden reasoning response left no trace and the placeholder
 * could never appear.
 *
 * <p><b>Contract.</b>
 * <ul>
 *   <li>reasoningTokens &gt; 0 and empty/missing thinking text: the fence is
 *       written with nothing between its markers;</li>
 *   <li>reasoningTokens == 0 or unknown (null usage, null count) and no
 *       thinking text: no fence, exactly as before;</li>
 *   <li>thinking text present: written in the fence as before, whatever the
 *       billed count.</li>
 * </ul>
 *
 * <p>Deterministic and offline: the private emitter is invoked through
 * reflection (same pattern as {@code LLMConversationDefaultsTest}) so no
 * provider call or game fixture is involved.
 */
public class LLMHiddenReasoningMarkerTest {

    private static final Method BUILD_ASSISTANT;

    static {
        try {
            BUILD_ASSISTANT = LLMClient.class.getDeclaredMethod(
                    "buildAssistantMessage", LLMResponse.class);
            BUILD_ASSISTANT.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The exact stored shape that means "fence present, blank body". */
    private static String blankFence() {
        return LLMClient.REASONING_FENCE_OPEN + "\n\n" + LLMClient.REASONING_FENCE_CLOSE;
    }

    private static String build(LLMResponse resp) throws Exception {
        return (String) BUILD_ASSISTANT.invoke(new LLMClient(new LLMConfig()), resp);
    }

    // ── the new signal ───────────────────────────────────────────────────────

    @Test
    public void billedReasoningWithEmptyTextWritesAnEmptyFence() throws Exception {
        // The shape an OpenAI/DeepSeek-compatible provider reports when its
        // reasoning summary is hidden: billed reasoning tokens, no text.
        LLMResponse resp = new LLMResponse("", "Pass the turn.",
                new LLMResponse.Usage(100, 480, 580, 480));

        String content = build(resp);

        Assert.assertEquals("answer + a fence with a blank body",
                "Pass the turn.\n" + blankFence(), content);
        Assert.assertEquals("nothing but whitespace between the fence markers",
                "", bodyBetweenMarkers(content).trim());
    }

    @Test
    public void billedReasoningWithMissingThinkingWritesAnEmptyFence() throws Exception {
        LLMResponse resp = new LLMResponse(null, "Cast Lightning Bolt.",
                new LLMResponse.Usage(120, 64, 184, 40));

        Assert.assertEquals("missing thinking text is the same signal as empty",
                "Cast Lightning Bolt.\n" + blankFence(), build(resp));
    }

    // ── unchanged branches: no billed reasoning -> no fence ──────────────────

    @Test
    public void zeroReasoningTokensWritesNoFence() throws Exception {
        LLMResponse resp = new LLMResponse("", "Pass the turn.",
                new LLMResponse.Usage(100, 12, 112, 0));

        Assert.assertEquals("a zero count is not a hidden-reasoning signal", "Pass the turn.", build(resp));
    }

    @Test
    public void unknownReasoningTokensWriteNoFence() throws Exception {
        LLMResponse resp = new LLMResponse("", "Pass the turn.",
                new LLMResponse.Usage(100, 2793, 2893, null));

        Assert.assertEquals("a provider that reports no reasoning count is not a signal",
                "Pass the turn.", build(resp));
    }

    @Test
    public void noUsageObjectWritesNoFence() throws Exception {
        Assert.assertEquals("unknown billing is not a signal", "Pass the turn.",
                build(new LLMResponse("", "Pass the turn.")));
    }

    // ── unchanged branch: real reasoning text still wins ─────────────────────

    @Test
    public void thinkingTextIsStillWrittenInTheFence() throws Exception {
        LLMResponse resp = new LLMResponse("They are tapped out.",
                "Swing with everything.", new LLMResponse.Usage(90, 30, 120, 20));

        String content = build(resp);

        Assert.assertEquals("reasoning text keeps the established shape",
                "Swing with everything.\n" + LLMClient.REASONING_FENCE_OPEN
                        + "\nThey are tapped out.\n" + LLMClient.REASONING_FENCE_CLOSE,
                content);
        Assert.assertFalse("a text-bearing fence must not be confused with the blank marker",
                content.endsWith(blankFence()));
    }

    // ── helper ───────────────────────────────────────────────────────────────

    private static String bodyBetweenMarkers(String content) {
        int open = content.indexOf(LLMClient.REASONING_FENCE_OPEN);
        Assert.assertTrue("the fence opener must be present", open >= 0);
        int bodyStart = open + LLMClient.REASONING_FENCE_OPEN.length();
        int close = content.indexOf(LLMClient.REASONING_FENCE_CLOSE, bodyStart);
        Assert.assertTrue("the fence closer must follow the opener", close >= bodyStart);
        return content.substring(bodyStart, close);
    }
}
