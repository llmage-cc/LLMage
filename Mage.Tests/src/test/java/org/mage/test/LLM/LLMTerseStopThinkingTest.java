package org.mage.test.LLM;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.TwoPlayerDuel;
import mage.game.mulligan.MulliganType;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Pins the terse-answer stop gate for THINKING seats in
 * {@code LLMPlayer.chatAndRecord}.
 *
 * <p><b>Defect pinned here.</b> Every strict-format decision (target/menu/number
 * choices — anything with a format validator) armed the one-shot terse answer and
 * the first provider call carried {@code stop:["\n"]}. Providers can apply that
 * stop inside the model's REASONING stream, so generation halts at the first
 * newline of the chain of thought and the answer channel is never produced: the
 * completion comes back as {@code content:""} with reasoning cut mid-word.
 *
 * <p><b>Pinned fix.</b> The gate gains {@code && !config.isThinkingEnabled()}:
 * a thinking seat is never sent the stop; a thinking-disabled seat still is
 * (the config and the non-thinking behaviour are unchanged — this is a gate, not
 * a removal). The first-line validators ({@link LLMPlayer#firstLineOf(String)})
 * already make the stop redundant for answer hygiene.
 *
 * <p><b>How the legs are driven.</b> All three legs run offline and
 * deterministically. A stub {@link LLMClient} overrides the transport
 * ({@link LLMClient#sendRequest(String)}), so every real stage above it runs:
 * the gate in {@code chatAndRecord}, the empty-answer ladder, the conversation
 * entry point ({@code chatConversation} vs {@code chatConversationWithStop}) and
 * the real {@code ChatCompletionsCodec} body build. The stub decides on the
 * ACTUAL JSON body: no {@code stop} member → {@code content:"1"} (a valid answer
 * for the decision's numeric validator); a {@code stop} member → the measured
 * truncation shape, {@code content:""} with newline-bearing reasoning prose.
 *
 * <ol>
 *   <li><b>Body leg</b> — with thinking on, the single request body has NO
 *       {@code stop} member; with thinking off the first body still has
 *       {@code stop:["\n"]}.</li>
 *   <li><b>Behaviour leg</b> — the thinking seat resolves the decision to
 *       {@code 1} on its FIRST call (no stop to recover from), while the
 *       thinking-disabled seat still takes the stop-bearing path and only lands
 *       the decision on the next ladder rung.</li>
 *   <li><b>Non-vacuity</b> — the negative control re-creates the unfixed gate by
 *       arming the one-shot terse flag exactly as {@code markNextCallTerse()}
 *       did for a thinking seat: the first body then carries the stop, the stub
 *       returns the truncated shape, and the decision cannot land on that
 *       attempt. That makes the body leg's "one call, no stop" assertion
 *       load-bearing: on the unfixed gate it fails.</li>
 * </ol>
 *
 * <p>No network, no provider call, no game loop: {@code chatAndRecord} is the
 * private gate owner and every public caller needs a full decision fixture, so
 * the test invokes it reflectively (the same style the body-shape suites use for
 * {@code buildRequestBodyConv}) and supplies a bare {@link TwoPlayerDuel} — the
 * method only reads {@code isSimulation()/getGameStates()/getTurnNum()/getPhase()/getStep()}
 * and skips replay recording when there is no saved state.
 */
public class LLMTerseStopThinkingTest {

    /** Production-shaped (ollama-classified) endpoint — no traffic ever leaves the stub. */
    private static final String ENDPOINT = "http://localhost:11434/v1/chat/completions";

    /** The strict-format decision: a numeric answer is the only legal shape. */
    private static final Predicate<String> NUMBER_VALIDATOR =
            answer -> answer != null && answer.trim().matches("\\d{1,2}");

    private static final String PROMPT =
            "=== TARGET SELECTION ===\n"
                    + "Source: Manifold Key\n"
                    + "Reason: Select another target artifact\n"
                    + "Choose 1 to 1 target(s) from 3 option(s).\n\n"
                    + "1. Mox Jet [{0}] Artifact\n"
                    + "2. Sol Ring [{1}] Artifact\n"
                    + "3. Mana Vault [{1}] Artifact\n\n"
                    + "Reply with ONLY the number (e.g., '3') — do NOT list multiple numbers.";

    /** A provider that answers the un-stopped body: a legal decision. */
    private static final String ANSWER_BODY =
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"1\"}}]}";

    /**
     * The measured ollama truncation shape: the stop was applied inside the
     * reasoning stream, so the content channel is empty and the reasoning text is
     * newline-cut prose that is not a legal answer for a numeric decision.
     */
    private static final String TRUNCATED_BODY =
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"\","
                    + "\"reasoning\":\"Comparing the three options:\\nthe Sol Ring ramp is tempting\\n"
                    + "but Mox Jet is the legal pick\"}}]}";

    /** A delivered but format-invalid answer — forces the correction re-prompt. */
    private static final String INVALID_BODY =
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"banana\"}}]}";

    private static final Method CHAT_AND_RECORD;
    private static final Method MARK_NEXT_CALL_TERSE;

    static {
        try {
            CHAT_AND_RECORD = LLMPlayer.class.getDeclaredMethod("chatAndRecord",
                    Game.class, String.class, String.class, String.class, Predicate.class,
                    boolean.class);
            CHAT_AND_RECORD.setAccessible(true);
            MARK_NEXT_CALL_TERSE = LLMPlayer.class.getDeclaredMethod("markNextCallTerse");
            MARK_NEXT_CALL_TERSE.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Stub transport. Decides on the real request body — the same JSON the codec
     * would POST — so the stop's presence is observed at the wire boundary, not
     * inferred from which client method was called.
     */
    private static final class TerseProbeClient extends LLMClient {
        final List<String> bodies = new ArrayList<>();
        final List<LLMResponse> responses = new ArrayList<>();
        /** When true the FIRST call returns a format-invalid answer, forcing a correction. */
        boolean invalidFirstAnswer = false;

        TerseProbeClient(LLMConfig config) {
            super(config);
        }

        @Override
        protected String sendRequest(String requestBody) {
            bodies.add(requestBody);
            boolean carriesStop = JsonParser.parseString(requestBody).getAsJsonObject().has("stop");
            String responseJson = invalidFirstAnswer && bodies.size() == 1
                    ? INVALID_BODY
                    : (carriesStop ? TRUNCATED_BODY : ANSWER_BODY);
            // Record the parsed shape exactly as the client would see it.
            responses.add(parseResponse(responseJson));
            return responseJson;
        }
    }

    /** LLM seat: no init-time probes, configurable thinking, no streaming. */
    private static final class TerseSeat extends TestLLMPlayer {
        TerseSeat(boolean thinkingEnabled) {
            super("TerseStopSeat", RangeOfInfluence.ONE, 0);
            getLLMConfig()
                    .apiEndpoint(ENDPOINT)
                    .model("terse-stop-probe")
                    .temperature(0.0)
                    .streamingEnabled(false)      // the stub owns the transport (sendRequest)
                    .askReason(false)             // the other clause of the same gate
                    .thinkingEnabled(thinkingEnabled)
                    .reasoningEffort("high")
                    .reasoningEffortLevels("high,medium,low")
                    .maxTokens(4096)
                    .timeoutSeconds(2)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
        }
    }

    /** A bare duel: {@code chatAndRecord} reads metadata only, no players needed. */
    private static Game newGame() {
        Game game = new TwoPlayerDuel(MultiplayerAttackOption.LEFT, RangeOfInfluence.ONE,
                MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7);
        GameOptions options = new GameOptions();
        options.testMode = true;
        game.setGameOptions(options);
        return game;
    }

    private static TerseProbeClient install(TerseSeat seat) {
        seat.reconnect();
        TerseProbeClient stub = new TerseProbeClient(seat.getLLMConfig());
        stub.resetConversation("Test seat. Answer the numbered decision.");
        seat.injectTestClient(stub);
        return stub;
    }

    /** Run the real strict-format decision (the gate + ladder + codec + stub transport). */
    private static LLMResponse decide(TerseSeat seat, Game game) throws Exception {
        try {
            return (LLMResponse) CHAT_AND_RECORD.invoke(seat, game, PROMPT,
                    "target probe summary", "target", NUMBER_VALIDATOR, false);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    private static JsonObject body(TerseProbeClient stub, int index) {
        Assert.assertTrue("expected a captured request body at index " + index
                        + " (captured " + stub.bodies.size() + ")",
                stub.bodies.size() > index);
        return JsonParser.parseString(stub.bodies.get(index)).getAsJsonObject();
    }

    /** The last user message the codec built — proof this is the real conversation body. */
    private static String lastUserContent(JsonObject root) {
        JsonArray messages = root.getAsJsonArray("messages");
        Assert.assertNotNull("the body must carry messages", messages);
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonObject msg = messages.get(i).getAsJsonObject();
            if ("user".equals(msg.get("role").getAsString())) {
                return msg.get("content").getAsString();
            }
        }
        Assert.fail("the body must carry a user message");
        return null;
    }

    // ------------------------------------------------------------------
    //  Leg 1 — the request body
    // ------------------------------------------------------------------

    /**
     * The thinking seat's strict-validator body must not carry the stop. This is
     * the fix: ollama applies it inside the reasoning stream, so the answer
     * channel is never emitted.
     */
    @Test
    public void thinkingSeatBodyOmitsTheTerseStop() throws Exception {
        TerseSeat seat = new TerseSeat(true);
        TerseProbeClient stub = install(seat);

        LLMResponse resp = decide(seat, newGame());

        Assert.assertEquals("fixture precondition: the stub answers an un-stopped body",
                "1", resp.answer.trim());
        JsonObject first = body(stub, 0);
        Assert.assertFalse("A THINKING seat must NOT be sent stop:[\"\\n\"] — ollama applies"
                        + " `stop` inside the reasoning stream, halting generation at the first"
                        + " newline of the chain of thought so the answer channel is never"
                        + " emitted. Body: "
                        + stub.bodies.get(0),
                first.has("stop"));
        Assert.assertEquals("a thinking seat must make exactly ONE provider call — there is"
                        + " no truncated attempt to climb the ladder past",
                1, stub.bodies.size());

        // It must still be the REAL codec body for a thinking seat — the stop is
        // the only thing missing.
        Assert.assertTrue("the body must be the real thinking-seat conversation body",
                first.has("thinking") && first.has("reasoning_effort"));
        Assert.assertEquals("the body must carry the real prompt as its last user message",
                PROMPT, lastUserContent(first));
    }

    /**
     * The non-thinking path is unchanged: a thinking-DISABLED seat must still be
     * sent {@code stop:["\n"]}. The fix is a gate, not a removal of the terse
     * contract (the config stays, and every non-thinking seat keeps today's body).
     */
    @Test
    public void nonThinkingSeatStillCarriesTheTerseStop() throws Exception {
        TerseSeat seat = new TerseSeat(false);
        TerseProbeClient stub = install(seat);

        LLMResponse resp = decide(seat, newGame());

        JsonObject first = body(stub, 0);
        Assert.assertTrue("a thinking-DISABLED seat must still get the terse stop —"
                        + " the fix gates the stop, it does not remove it. Body: "
                        + stub.bodies.get(0),
                first.has("stop"));
        JsonArray stop = first.getAsJsonArray("stop");
        Assert.assertEquals("the terse stop is exactly one sequence", 1, stop.size());
        Assert.assertEquals("the terse stop is the newline that cuts continuation text",
                "\n", stop.get(0).getAsString());
        Assert.assertFalse("a thinking-disabled body must not carry reasoning_effort",
                first.has("reasoning_effort"));

        Assert.assertEquals("the stub answers only the un-stopped body, so the stopped"
                + " attempt must have produced no answer", "", stub.responses.get(0).answer.trim());
        Assert.assertTrue("the stopped attempt's reasoning is the newline-bearing"
                        + " truncation shape (what ollama returned on the failing prompts)",
                stub.responses.get(0).thinking.contains("\n"));

        Assert.assertEquals("the stop-bearing attempt is spent before the decision can land"
                        + " — one stop call, then one un-stopped call",
                2, stub.bodies.size());
        Assert.assertFalse("the ladder's second attempt must itself be un-stopped",
                body(stub, 1).has("stop"));
        Assert.assertEquals("the decision still lands once an un-stopped body is sent",
                "1", resp.answer.trim());
    }

    // ------------------------------------------------------------------
    //  Correction re-prompt (same defect class, second gate site)
    // ------------------------------------------------------------------

    /**
     * The correction re-prompt is itself a strict-format request and used to arm
     * the stop unconditionally. A thinking seat must not get it there either:
     * the same reasoning-stream truncation would otherwise prevent an answer.
     */
    @Test
    public void thinkingSeatCorrectionBodyOmitsTheTerseStop() throws Exception {
        TerseSeat seat = new TerseSeat(true);
        TerseProbeClient stub = install(seat);
        stub.invalidFirstAnswer = true;

        try {
            decide(seat, newGame());
        } catch (Exception ignored) {
            // the outcome is immaterial: the assertion is on the correction BODY
        }

        Assert.assertTrue("precondition: a format-invalid first answer must trigger the"
                        + " correction re-prompt (captured " + stub.bodies.size() + " bodies)",
                stub.bodies.size() >= 2);
        Assert.assertFalse("a THINKING seat's correction re-prompt must NOT be sent"
                        + " stop:[\"\\n\"] — the same reasoning-stream truncation applies to"
                        + " the correction call. Body: " + stub.bodies.get(1),
                body(stub, 1).has("stop"));
    }

    /** The non-thinking correction path keeps the stop, unchanged. */
    @Test
    public void nonThinkingSeatCorrectionStillCarriesTheTerseStop() throws Exception {
        TerseSeat seat = new TerseSeat(false);
        TerseProbeClient stub = install(seat);
        stub.invalidFirstAnswer = true;

        try {
            decide(seat, newGame());
        } catch (Exception ignored) {
            // the outcome is immaterial: the assertion is on the correction BODY
        }

        Assert.assertTrue("precondition: a format-invalid first answer must trigger the"
                        + " correction re-prompt (captured " + stub.bodies.size() + " bodies)",
                stub.bodies.size() >= 2);
        Assert.assertTrue("a thinking-DISABLED seat's correction re-prompt must still carry"
                        + " the terse stop (gate, not removal). Body: " + stub.bodies.get(1),
                body(stub, 1).has("stop"));
    }

    // ------------------------------------------------------------------
    //  Leg 3 — negative control (non-vacuity)
    // ------------------------------------------------------------------

    /**
     * Negative control: re-create the UNFIXED gate by arming the one-shot terse
     * flag exactly as {@code markNextCallTerse()} did for a thinking seat before
     * the fix, then run the same decision.
     *
     * <p>It pins two things: (1) the stub really discriminates on the wire body —
     * a stop-bearing body yields {@code content:""} plus newline-cut reasoning,
     * and that attempt cannot land the decision; (2) therefore the body leg's
     * "one call, no stop" assertion fails on the unfixed gate instead of passing
     * vacuously. Remove {@code && !config.isThinkingEnabled()} from the gate and
     * {@link #thinkingSeatBodyOmitsTheTerseStop()} goes red on exactly this
     * shape.
     */
    @Test
    public void unfixedGateShapedRequestStillTruncates() throws Exception {
        TerseSeat seat = new TerseSeat(true);
        TerseProbeClient stub = install(seat);

        // What the pre-fix gate did to every strict-format call of a thinking seat.
        MARK_NEXT_CALL_TERSE.invoke(null);

        LLMResponse resp = decide(seat, newGame());

        Assert.assertTrue("negative control: the unfixed gate's first body carries the stop",
                body(stub, 0).has("stop"));
        Assert.assertEquals("negative control: the stop-bearing body answers with an EMPTY"
                        + " content channel", "", stub.responses.get(0).answer.trim());
        Assert.assertTrue("negative control: the reasoning channel is the newline-cut shape",
                stub.responses.get(0).thinking.contains("\n"));
        Assert.assertEquals("negative control: the decision cannot land on the truncating"
                        + " attempt — it needs a second, un-stopped call",
                2, stub.bodies.size());
        Assert.assertFalse("negative control: the recovery call is the un-stopped one",
                body(stub, 1).has("stop"));
        Assert.assertEquals("negative control: the decision lands only after the truncated"
                        + " attempt is spent", "1", resp.answer.trim());
    }
}
