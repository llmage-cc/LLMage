package org.mage.test.LLM;

import com.sun.net.httpserver.HttpServer;
import mage.player.llm.LLMAnswerParser;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Empty-content recovery in the LLM client.
 *
 * <p><b>Defect.</b> Some provider responses return an empty {@code content}
 * channel with the decision present only in the reasoning channel. Blindly
 * retrying the SAME prompt inflates cost, and every rejected retry walks the
 * empty-answer ladder toward terminal forfeit.
 *
 * <p><b>Contract (three legs, all offline here):</b>
 * <ol>
 *   <li>An empty answer channel is recovered from the reasoning channel ONLY
 *       when the reasoning unambiguously selects exactly one id from the action
 *       list that is actually in the prompt. Prose is never mined, two ids are
 *       never resolved to one, and {@code finish_reason=length} is never mined.</li>
 *   <li>Otherwise the decision gets ONE corrective prompt that restates the
 *       EXACT action list and asks for a single id, and one retry. The
 *       correction is spent at most once per decision, so the ladder's own
 *       retries cannot multiply it.</li>
 *   <li>Otherwise the empty answer is returned UNCHANGED, so the existing ladder
 *       (nudge, effort descent, thinking disabled) and its terminal forfeit keep
 *       owning the failure. This is the negative control: nothing is guessed.</li>
 * </ol>
 *
 * <p>The last three tests drive the REAL {@code chatConversation} path over a
 * loopback {@link HttpServer} (no live model, no external network), so the
 * wiring — not just the stage — is pinned.
 */
public class LLMEmptyAnswerActionRecoveryTest {

    /**
     * A priority prompt in the production shape
     * ({@code LLMGameSerializer} SECTION 4): header, numbered entries, footer
     * that itself contains "action:3", so a footer echo can never be read as a
     * selection.
     */
    private static final String PRIORITY_PROMPT =
            "=== CURRENT BOARD STATE ===\n"
            + "Turn: 7 | Phase: Precombat Main\n"
            + "Active player: RecoveryBot\n"
            + "\n=== AVAILABLE ACTIONS ===\n"
            + "0. Pass priority (skip this priority window only)\n"
            + "1. Play land: Arid Mesa\n"
            + "2. Play land: Elegant Parlor\n"
            + "3. Cast: Preordain ({U})\n"
            + "4. SKIP TO YOUR NEXT TURN\n"
            + "5. SKIP TO END STEP BEFORE YOUR TURN\n"
            + "6. SKIP UNTIL STACK RESOLVES\n"
            + "7. CANCEL ALL SKIPS\n"
            + "\nYou are player: RecoveryBot.\n"
            + "To choose an action, respond with ONLY the action number (e.g., '3').\n"
            + "If mana of a specific color matters, append your mana plan: action:3 mana:L1,L3\n";

    /** Long reasoning with no decision statement. */
    private static final String PROSE_REASONING =
            "We have a game state. Turn 7, precombat main, we are active player. "
            + "The opponent has 2 cards in hand and 18 life. We are at 14 life with "
            + "Arid Mesa and Elegant Parlor untapped. Preordain digs for action but "
            + "we already have 3 lands in play, so playing the land first keeps the "
            + "mana open. Let me think about the sequencing once more.";

    /** The same reasoning, truncated by the output budget mid-sentence. */
    private static final String TRUNCATED_REASONING =
            "Best line: play the land, then cast Preordain. Answer: 3 because the land";

    // ==================================================================
    //  Leg 1 — the action list and the reasoning extractor (pure)
    // ==================================================================

    /** The exact numbered list the model was offered, entries verbatim. */
    @Test
    public void actionListIsReadVerbatimFromThePrompt() {
        LLMAnswerParser.ActionList list = LLMAnswerParser.parseActionList(PRIORITY_PROMPT);

        Assert.assertNotNull("the priority prompt carries an action list", list);
        Assert.assertEquals(Arrays.asList(0, 1, 2, 3, 4, 5, 6, 7), list.ids());
        Assert.assertEquals(8, list.size());
        Assert.assertEquals("0. Pass priority (skip this priority window only)", list.entries().get(0));
        Assert.assertEquals("3. Cast: Preordain ({U})", list.entries().get(3));
        Assert.assertEquals("7. CANCEL ALL SKIPS", list.entries().get(7));
        Assert.assertFalse("the footer must never be read as an entry",
                list.entries().toString().contains("You are player"));
    }

    /** No action list = not an action-number decision: nothing may be recovered. */
    @Test
    public void promptWithoutAnActionListHasNoListAndNoRetryPrompt() {
        String mulligan = "=== MULLIGAN DECISION ===\nYour opening hand: Plains, Tundra, Ponder\n"
                + "Reply with ONLY \"keep\" or \"mulligan\".";

        Assert.assertNull(LLMAnswerParser.parseActionList(mulligan));
        Assert.assertNull(LLMAnswerParser.parseActionList(""));
        Assert.assertNull(LLMAnswerParser.parseActionList(null));
        Assert.assertNull("there is nothing to restate, so no correction may be sent",
                LLMAnswerParser.buildActionListRetryPrompt(mulligan));
    }

    /** A decision-only line selects; the trailing reason does not interfere. */
    @Test
    public void bareAndLabelledDecisionLinesSelectTheirId() {
        List<Integer> ids = Arrays.asList(0, 1, 2, 3);

        Assert.assertEquals(Integer.valueOf(2), LLMAnswerParser.selectedActionId("2", ids));
        Assert.assertEquals("the first line is the answer",
                Integer.valueOf(2),
                LLMAnswerParser.selectedActionId("2\nREASON: casting the lion wins the race", ids));
        Assert.assertEquals(Integer.valueOf(3), LLMAnswerParser.selectedActionId("Answer: 3", ids));
        Assert.assertEquals(Integer.valueOf(3), LLMAnswerParser.selectedActionId("Action: 3", ids));
        Assert.assertEquals("the 'FINAL: N' conclusion shape seen live",
                Integer.valueOf(3), LLMAnswerParser.selectedActionId("Some deliberation.\nFINAL: 3.", ids));
        Assert.assertEquals(Integer.valueOf(0), LLMAnswerParser.selectedActionId("decision = 0", ids));
        Assert.assertEquals("markdown emphasis is stripped",
                Integer.valueOf(1), LLMAnswerParser.selectedActionId("**1**", ids));
        Assert.assertEquals("a decision statement inside prose still selects",
                Integer.valueOf(1),
                LLMAnswerParser.selectedActionId("The board is stable. I choose action 1.", ids));
    }

    /** Prose is never mined, however many numbers it mentions. */
    @Test
    public void proseReasoningNeverSelectsAnId() {
        List<Integer> ids = Arrays.asList(0, 1, 2, 3, 4, 5, 6, 7);

        Assert.assertNull("reasoning without a decision statement", LLMAnswerParser.selectedActionId(PROSE_REASONING, ids));
        Assert.assertNull("a turn number is not an action id",
                LLMAnswerParser.selectedActionId("Turn 19, opponent's turn. I pass.", ids));
        Assert.assertNull("a mentioned id with no decision verb is not a selection",
                LLMAnswerParser.selectedActionId("Action 3 is tempting, but the board says otherwise.", ids));
        Assert.assertNull("'I'll take 4 → 1' is 4 DAMAGE, not action 4 (live false positive)",
                LLMAnswerParser.selectedActionId(
                        "They attack with Emeritus 3/4 and Delighted Halfling 1/2, both unblocked."
                        + " I'm at 5, so I'll take 4 → 1.", ids));
        Assert.assertNull(LLMAnswerParser.selectedActionId("", ids));
        Assert.assertNull(LLMAnswerParser.selectedActionId(null, ids));
        Assert.assertNull(LLMAnswerParser.selectedActionId("Answer: 3", Collections.<Integer>emptyList()));
    }

    /**
     * The decision must be the CONCLUSION. A statement buried in the middle of a
     * long (often truncated) exploration is not one — the live corpus has blobs
     * that name a candidate id 500 lines before they cut off mid-sentence.
     */
    @Test
    public void decisionBuriedMidExplorationIsNotAConclusion() {
        List<Integer> ids = Arrays.asList(0, 1, 2, 3, 4, 5);

        String buried = "Answer: 2\n"
                + "Wait, let me reconsider the mana.\n"
                + "Actually we could also play the land first.\n"
                + "Hmm, what about holding up interaction instead?\n"
                + "The opponent has two cards and three untapped lands.\n"
                + "That changes the race math a little.\n"
                + "Let me think about the sequencing once more.\n"
                + "And whether the skip is better.\n"
                + "I have not decided yet";

        Assert.assertNull("a decision stated early and never concluded is not a recovery",
                LLMAnswerParser.selectedActionId(buried, ids));
        Assert.assertEquals("the same decision, stated last, IS a recovery",
                Integer.valueOf(2),
                LLMAnswerParser.selectedActionId(buried.replace("I have not decided yet", "Answer: 2"), ids));
    }

    /** Two different ids are ambiguous: no answer, no default. */
    @Test
    public void twoDifferentIdsAreAmbiguous() {
        List<Integer> ids = Arrays.asList(0, 1, 2, 3, 4, 5);

        Assert.assertNull(LLMAnswerParser.selectedActionId(
                "I choose 2 first. Actually the right action is 5.", ids));
        Assert.assertNull("an echoed menu is a list, not a decision",
                LLMAnswerParser.selectedActionId("Options:\n0.\n1.\n2.", ids));
        Assert.assertEquals("the SAME id stated twice is still unambiguous",
                Integer.valueOf(4),
                LLMAnswerParser.selectedActionId("I choose 4.\nAnswer: 4", ids));
    }

    /** An id that is not offered is not a selection. */
    @Test
    public void idOutsideTheListIsNotASelection() {
        List<Integer> ids = Arrays.asList(0, 1, 2, 3, 4, 5, 6, 7);

        Assert.assertNull(LLMAnswerParser.selectedActionId("Answer: 19", ids));
        Assert.assertNull("one real id and one out-of-range id is ambiguous, not a recovery",
                LLMAnswerParser.selectedActionId("Answer: 3\nDecision: 19", ids));
    }

    /** The corrective prompt keeps the decision context and restates the EXACT list. */
    @Test
    public void retryPromptRestatesTheExactActionListAndAsksForOneId() {
        String retry = LLMAnswerParser.buildActionListRetryPrompt(PRIORITY_PROMPT);

        Assert.assertNotNull(retry);
        Assert.assertTrue("the original prompt must ride along: the failed exchange is never"
                        + " stored in history, so the board state exists nowhere else",
                retry.startsWith(PRIORITY_PROMPT));
        for (String entry : LLMAnswerParser.parseActionList(PRIORITY_PROMPT).entries()) {
            Assert.assertTrue("entry must be restated verbatim: " + entry,
                    retry.contains(entry));
        }
        Assert.assertTrue("the one-token answer contract must be stated",
                retry.contains("Reply with ONLY the number of the single action you choose"));
        Assert.assertFalse("chain-of-thought must never be quoted back",
                retry.contains("Let me think about the sequencing"));
        Assert.assertEquals("the list is restated exactly once on top of the original",
                2, occurrences(retry, "=== AVAILABLE ACTIONS ==="));
    }

    // ==================================================================
    //  Legs 1-3 — the recovery stage itself, scripted sender
    // ==================================================================

    /**
     * Leg 1: the reasoning selects one offered id → recovered on the FIRST
     * attempt, no corrective provider call.
     */
    @Test
    public void reasoningSelectionIsRecoveredWithoutASecondCall() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();
        List<String> sent = new ArrayList<>();

        LLMResponse out = client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse("I choose action 2 — the land keeps the mana open.", "", null, null, "stop"),
                "priority", prompt -> {
                    corrections.incrementAndGet();
                    sent.add(prompt);
                    return new LLMResponse(null, "9");
                });

        Assert.assertEquals("the reasoning id is the answer", "2", out.answer);
        Assert.assertEquals("no corrective call is spent when the reasoning answers", 0, corrections.get());
        Assert.assertTrue("no correction prompt may have been sent: " + sent, sent.isEmpty());
    }

    /**
     * Leg 2: prose reasoning → exactly ONE corrective prompt whose body restates
     * the exact action list; its answer is the decision.
     */
    @Test
    public void proseReasoningSpendsExactlyOneCorrectivePrompt() throws Exception {
        LLMClient client = client();
        List<String> sent = new ArrayList<>();

        LLMResponse out = client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", prompt -> {
                    sent.add(prompt);
                    return new LLMResponse(null, "5");
                });

        Assert.assertEquals("exactly one corrective prompt", 1, sent.size());
        for (String entry : LLMAnswerParser.parseActionList(PRIORITY_PROMPT).entries()) {
            Assert.assertTrue("the corrective prompt must restate '" + entry + "'", sent.get(0).contains(entry));
        }
        Assert.assertEquals("the corrective answer is the decision", "5", out.answer);
    }

    /**
     * Leg 3, THE NEGATIVE CONTROL: the corrective prompt also comes back empty, so
     * the stage must hand back an EMPTY answer — never a guess, never a default —
     * and the existing ladder's terminal forfeit stays authoritative.
     */
    @Test
    public void correctiveFailureHandsTheEmptyAnswerBackToTheLadder() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();

        LLMResponse out = client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", prompt -> {
                    corrections.incrementAndGet();
                    return new LLMResponse(PROSE_REASONING, "", null, null, "stop");
                });

        Assert.assertEquals("one corrective attempt, no more", 1, corrections.get());
        Assert.assertNotNull("the response itself is passed through", out);
        Assert.assertTrue("an empty answer must stay empty — no default action may be invented: '"
                + out.answer + "'", out.answer == null || out.answer.trim().isEmpty());
    }

    /**
     * The empty-answer ladder re-sends the SAME prompt on every attempt: the
     * corrective prompt must not be spent again (that would multiply provider
     * calls for the same decision).
     */
    @Test
    public void correctivePromptIsNotRepeatedForTheSameDecision() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();
        LLMClient.CorrectiveSender sender = prompt -> {
            corrections.incrementAndGet();
            return new LLMResponse(PROSE_REASONING, "", null, null, "stop");
        };

        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", sender);
        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", sender);
        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", sender);

        Assert.assertEquals("three ladder attempts, ONE corrective prompt", 1, corrections.get());
    }

    /**
     * The guard re-arms as soon as a decision is answered, so a LATER decision
     * (even one whose prompt text repeats) gets its own single corrective prompt.
     */
    @Test
    public void correctivePromptIsReArmedAfterAnAnsweredDecision() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();
        LLMClient.CorrectiveSender sender = prompt -> {
            corrections.incrementAndGet();
            return new LLMResponse(PROSE_REASONING, "", null, null, "stop");
        };

        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", sender);
        Assert.assertEquals("decision 1 spends its one corrective prompt", 1, corrections.get());

        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse("I choose 2.", "2", null, null, "stop"), "priority", sender);
        Assert.assertEquals("an answered decision is not corrected", 1, corrections.get());

        client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "priority", sender);
        Assert.assertEquals("decision 3 is armed again: exactly one more prompt", 2, corrections.get());
    }

    /** Both channels blank is a genuine empty answer: nothing to recover, nothing to correct. */
    @Test
    public void bothChannelsEmptyIsNotRecovered() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();

        LLMResponse out = client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse("   ", "", null, null, "stop"), "priority", prompt -> {
                    corrections.incrementAndGet();
                    return new LLMResponse(null, "0");
                });

        Assert.assertEquals("no correction for a genuinely dead model", 0, corrections.get());
        Assert.assertTrue(out.answer == null || out.answer.trim().isEmpty());
    }

    /** finish_reason=length is never mined: a cut-off thought is not an answer. */
    @Test
    public void truncatedReasoningIsNeverMined() throws Exception {
        LLMClient client = client();
        List<String> sent = new ArrayList<>();

        LLMResponse out = client.recoverEmptyAnswer(PRIORITY_PROMPT,
                new LLMResponse(TRUNCATED_REASONING, "", null, null, "length"), "priority", prompt -> {
                    sent.add(prompt);
                    return new LLMResponse(null, "3");
                });

        Assert.assertEquals("a truncated blob earns the corrective prompt, not a promotion",
                1, sent.size());
        Assert.assertEquals("and the corrective answer is used when it arrives", "3", out.answer);
    }

    /** A non-action-number decision keeps its existing path untouched. */
    @Test
    public void promptWithoutActionListNeverSendsACorrection() throws Exception {
        LLMClient client = client();
        AtomicInteger corrections = new AtomicInteger();

        LLMResponse out = client.recoverEmptyAnswer(
                "=== TARGET CHOICE ===\nChoose targets for Lightning Bolt.\n0. Cancel",
                new LLMResponse(PROSE_REASONING, "", null, null, "stop"), "target", prompt -> {
                    corrections.incrementAndGet();
                    return new LLMResponse(null, "0");
                });

        Assert.assertEquals("no action list to restate, so no corrective prompt", 0, corrections.get());
        Assert.assertTrue(out.answer == null || out.answer.trim().isEmpty());
    }

    // ==================================================================
    //  Wiring — the REAL chatConversation path over loopback HTTP
    // ==================================================================

    private static HttpServer server;
    private static int port;
    /** Response bodies served in call order; each call records the request body. */
    private static final List<String> requestBodies = Collections.synchronizedList(new ArrayList<String>());
    private static final List<String> responseBodies = Collections.synchronizedList(new ArrayList<String>());

    @BeforeClass
    public static void startStubProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            StringBuilder body = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(exchange.getRequestBody(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) body.append(line);
            }
            requestBodies.add(body.toString());
            int idx = requestBodies.size() - 1;
            String response = idx < responseBodies.size()
                    ? responseBodies.get(idx)
                    : chatCompletion("", PROSE_REASONING, "stop");
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterClass
    public static void stopStubProvider() {
        if (server != null) server.stop(0);
    }

    /** One provider call, one recovered decision: the reasoning id IS the answer. */
    @Test
    public void chatConversationRecoversTheReasoningSelectionInOneCall() throws Exception {
        script(chatCompletion("", "Answer: 3", "stop"));

        LLMClient client = liveClient();
        LLMResponse resp = client.chatConversation(PRIORITY_PROMPT, "summary", "priority", 7, "Precombat Main");

        Assert.assertEquals("the reasoning id is dispatched as the answer", "3", resp.answer);
        Assert.assertEquals("recovery costs NO extra provider call", 1, requestBodies.size());
    }

    /** Prose reasoning: exactly two calls, and the second one restates the list. */
    @Test
    public void chatConversationSendsOneCorrectivePromptAndUsesItsAnswer() throws Exception {
        script(chatCompletion("", PROSE_REASONING, "stop"), chatCompletion("2", null, "stop"));

        LLMClient client = liveClient();
        LLMResponse resp = client.chatConversation(PRIORITY_PROMPT, "summary", "priority", 7, "Precombat Main");

        Assert.assertEquals("exactly one corrective retry", 2, requestBodies.size());
        String correction = requestBodies.get(1);
        // Gson's default HTML-safe encoding escapes '=' as \u003d, so count the
        // header's non-'=' body text instead of the raw header line.
        Assert.assertEquals("the corrective body carries the original prompt AND the restated list",
                2, occurrences(correction, "AVAILABLE ACTIONS"));
        Assert.assertTrue("the restated list must include every offered entry",
                correction.contains("2. Play land: Elegant Parlor"));
        Assert.assertTrue("the correction asks for one id",
                correction.contains("Reply with ONLY the number of the single action you choose"));
        Assert.assertFalse("chain-of-thought is never quoted back to the model",
                correction.contains("Let me think about the sequencing"));
        Assert.assertEquals("the corrective answer is the decision", "2", resp.answer);
    }

    /**
     * NEGATIVE CONTROL, end to end: the corrective prompt is also empty. The client
     * returns the empty answer (no invented action) after exactly two calls, so the
     * ladder above it still sees an empty answer and its terminal forfeit stands.
     */
    @Test
    public void chatConversationLeavesAnEmptyAnswerWhenTheCorrectionAlsoFails() throws Exception {
        script(chatCompletion("", PROSE_REASONING, "stop"), chatCompletion("", PROSE_REASONING, "stop"));

        LLMClient client = liveClient();
        LLMResponse resp = client.chatConversation(PRIORITY_PROMPT, "summary", "priority", 7, "Precombat Main");

        Assert.assertEquals("one decision attempt plus one corrective attempt", 2, requestBodies.size());
        Assert.assertNotNull(resp);
        Assert.assertTrue("an unrecoverable empty answer stays empty (no default, no guess): '"
                + resp.answer + "'", resp.answer == null || resp.answer.trim().isEmpty());
        Assert.assertFalse("the failed exchange must not pollute the conversation history",
                client.getConversationHistory().stream()
                        .anyMatch(m -> m.content != null && m.content.contains(PROSE_REASONING)));
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static LLMClient client() {
        LLMConfig config = new LLMConfig()
                .apiEndpoint("http://127.0.0.1:9/v1/chat/completions")
                .model("stub-model")
                .streamingEnabled(false)
                .timeoutSeconds(5);
        return new LLMClient(config);
    }

    /** A real client pointed at the loopback stub; conversation state reset. */
    private static LLMClient liveClient() {
        LLMConfig config = new LLMConfig()
                .apiEndpoint("http://127.0.0.1:" + port + "/v1/chat/completions")
                .model("stub-model")
                .streamingEnabled(false)
                .timeoutSeconds(5);
        LLMClient client = new LLMClient(config);
        client.resetConversation("You are a test seat.");
        return client;
    }

    private static void script(String... responses) {
        requestBodies.clear();
        responseBodies.clear();
        responseBodies.addAll(Arrays.asList(responses));
    }

    /** An OpenAI chat-completions 200 body with one choice. */
    private static String chatCompletion(String content, String reasoning, String finishReason) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"")
                .append(escape(content)).append("\"");
        if (reasoning != null) {
            sb.append(",\"reasoning_content\":\"").append(escape(reasoning)).append("\"");
        }
        sb.append("},\"finish_reason\":");
        sb.append(finishReason == null ? "null" : "\"" + finishReason + "\"");
        sb.append("}]}");
        return sb.toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static int occurrences(String haystack, String needle) {
        int n = 0;
        int i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}
