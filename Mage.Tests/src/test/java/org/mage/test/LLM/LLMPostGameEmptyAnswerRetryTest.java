package org.mage.test.LLM;

import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Post-game empty-answer recovery.
 *
 * <p>Prod shape: both seats' post-game calls returned HTTP 200 with
 * {@code content:""}, ~30 KB of {@code reasoning_content} and
 * {@code finish_reason:"length"} — the reasoning loop consumed the whole 8192
 * output budget. The engine made a single {@code client.chat} call and wrote
 * the misleading stub "(No response from LLM — the model returned null or
 * timed out)", recording a budget death exactly like a transport failure.
 *
 * <p>Contract pinned here:
 * <ol>
 *   <li>an empty first answer gets EXACTLY ONE retry with thinking disabled
 *       (so the answer channel gets the full configured output budget, never a
 *       hardcoded cap); the retry's prose is what lands in the postgame file;</li>
 *   <li>when both attempts are empty, the file carries a TRUTHFUL stub that
 *       names the empty content channel and {@code finish_reason=length}, not
 *       null/timeout.</li>
 * </ol>
 */
public class LLMPostGameEmptyAnswerRetryTest extends CardTestPlayerBaseLLM {

    private static final String REFLECTION_PROSE =
            "I kept a greedy hand and paid for it; my removal was a turn too slow.";
    private static final String THINKING_BURNED =
            "long reasoning that consumed the entire output budget before the answer channel";

    private static final AtomicInteger firstChatCalls = new AtomicInteger();
    private static final AtomicInteger noThinkingCalls = new AtomicInteger();
    private static volatile boolean retryAlsoEmpty;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("stub-model")
                    .maxTokens(65536)   // seat value is the authority — never a hardcoded 8192
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new EmptyAnswerStubClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    static class EmptyAnswerStubClient extends LLMClient {
        EmptyAnswerStubClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return new LLMResponse("stub", "0");
        }

        /** First post-game attempt: 200 with an empty content channel, budget exhausted. */
        @Override
        public LLMResponse chat(String systemPrompt, String userPrompt) {
            firstChatCalls.incrementAndGet();
            return new LLMResponse(THINKING_BURNED, "", null, null, "length");
        }

        /** One-shot no-thinking retry: prose, or another empty channel for leg 2. */
        @Override
        public LLMResponse chatNoThinking(String systemPrompt, String userPrompt) {
            noThinkingCalls.incrementAndGet();
            if (retryAlsoEmpty) {
                return new LLMResponse(THINKING_BURNED, "", null, null, "length");
            }
            return new LLMResponse(null, REFLECTION_PROSE);
        }
    }

    /**
     * Leg 1: empty first answer, prose on the single no-thinking retry. Exactly
     * one retry must be made and the prose must be the postgame reflection.
     */
    @Test
    public void emptyFirstAnswerRetriesOnceAndKeepsTheProse() throws Exception {
        retryAlsoEmpty = false;
        firstChatCalls.set(0);
        noThinkingCalls.set(0);
        Path tmp = Files.createTempDirectory("postgame-empty-retry");
        try {
            Game gameRef = currentGame;
            seedGameLog(gameRef, 20);
            seedStartedGameState(gameRef);
            LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
            llm.getLLMConfig().transcriptDir(tmp.toString());

            llm.lostForced(gameRef);
            Assert.assertTrue("the async reflection must complete",
                    llm.awaitPostGameReflectionForTest(15000));

            Assert.assertEquals("exactly one initial postgame call", 1, firstChatCalls.get());
            Assert.assertEquals("exactly one retry, with thinking disabled", 1, noThinkingCalls.get());
            Assert.assertEquals("the retry's prose must be stored as the reflection",
                    REFLECTION_PROSE, llm.getPostGameReflection());
            Assert.assertEquals("a recovered empty answer is not a reflection failure", 0,
                    llm.postGameReflectionFailuresForTest());

            Path pg = newestPostgame(tmp);
            Assert.assertNotNull("the postgame file must be written", pg);
            String content = readAll(pg);
            Assert.assertTrue("the file must carry the retry's prose: " + content,
                    content.contains(REFLECTION_PROSE));
            Assert.assertFalse("the recovered reflection must not carry the null/timeout stub: " + content,
                    content.contains("returned null or timed out"));
        } finally {
            deleteRecursively(tmp);
        }
    }

    /**
     * Leg 2: both attempts return an empty content channel. The file must carry
     * a truthful stub naming the empty channel and finish_reason=length — never
     * "null or timed out", which mislabels a provider answer as a transport death.
     */
    @Test
    public void bothAttemptsEmptyWriteTruthfulStub() throws Exception {
        retryAlsoEmpty = true;
        firstChatCalls.set(0);
        noThinkingCalls.set(0);
        Path tmp = Files.createTempDirectory("postgame-empty-stub");
        try {
            Game gameRef = currentGame;
            seedGameLog(gameRef, 20);
            seedStartedGameState(gameRef);
            LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
            llm.getLLMConfig().transcriptDir(tmp.toString());

            llm.lostForced(gameRef);
            Assert.assertTrue("the async reflection must complete",
                    llm.awaitPostGameReflectionForTest(15000));

            Assert.assertEquals("exactly one initial postgame call", 1, firstChatCalls.get());
            Assert.assertEquals("exactly one retry, with thinking disabled", 1, noThinkingCalls.get());
            Assert.assertNull("no reflection text may be stored for an empty answer",
                    llm.getPostGameReflection());
            Assert.assertEquals("an empty answer is a degradation, not a thrown failure", 0,
                    llm.postGameReflectionFailuresForTest());

            Path pg = newestPostgame(tmp);
            Assert.assertNotNull("the postgame file must still be written", pg);
            String content = readAll(pg);
            Assert.assertTrue("the stub must name the empty content channel: " + content,
                    content.contains("empty content channel"));
            Assert.assertTrue("the stub must name the provider finish_reason (length): " + content,
                    content.contains("finish_reason=length"));
            Assert.assertFalse("the stub must NOT claim a null response or a timeout: " + content,
                    content.contains("returned null or timed out"));
        } finally {
            deleteRecursively(tmp);
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Seed a real game-end-sized log. generatePostGameSummary() early-returns
     * when {@code turnNum <= 1 && log < 10} (the "don't waste an API call on an
     * instant concession" guard), so the fixture must present a log past that
     * threshold (same seeding as LLMPostGameReflectionAsyncTest).
     */
    private static void seedGameLog(Game game, int entries) {
        game.getState().setGameLogEnabled(true);
        for (int i = 0; i < entries; i++) {
            game.getState().addGameLog("[test] seeded game event " + i);
        }
    }

    /** Mark the fixture as a STARTED game so getOpponents() works in the end cascade. */
    private static void seedStartedGameState(Game game) {
        for (mage.players.Player p : game.getPlayers().values()) {
            p.updateRange(game);
        }
    }

    /** Newest postgame file in the transcript dir (null when none). */
    private static Path newestPostgame(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().contains("_postgame-"))
                    .sorted()
                    .reduce((a, b) -> b)
                    .orElse(null);
        }
    }

    private static String readAll(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best-effort cleanup only
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup only
        }
    }
}
