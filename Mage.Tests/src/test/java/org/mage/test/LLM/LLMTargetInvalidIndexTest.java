package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.GainLifeEffect;
import mage.cards.Card;
import mage.cards.Cards;
import mage.cards.CardsImpl;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.filter.common.FilterCreatureCard;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import mage.target.common.TargetCardInLibrary;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Regression: an LLM target index the prompt itself marked
 * {@code [INVALID — does not match filter]} must never be applied.
 *
 * <p><b>Defect.</b> {@code LLMPlayer.presentTargetChoice} computed
 * {@code validIndices} with {@code TargetCard.canTarget} only to annotate the
 * displayed list ("N valid card choice(s) marked above — pick ONLY from
 * these"), then applied the answer with a bare bounds check:
 * {@code if (idx >= 0 && idx < cards.size())}. {@code TargetImpl.add} does not
 * call {@code canTarget} either, so the index was accepted. The real-game
 * witness: Birthing Ritual's "creature card with mana value 4 or less"
 * library search marked Windswept Heath {@code [INVALID]}; the blind
 * format-retry answered {@code 1}; the land entered the battlefield.</p>
 *
 * <p><b>Fixture.</b> PlayerB is the LLM seat (so it never gets priority on
 * PlayerA's turn 1 and every captured prompt is the direct call). A stub
 * client records each prompt and answers on a script. The test drives
 * {@code chooseTarget(Outcome, Cards, TargetCard, …)} directly with a
 * hand-built candidate list of one filter-mismatched card (Forest, land) and
 * one legal card (Silvercoat Lion, creature) for a
 * {@link FilterCreatureCard} search — the same shape the engine produces for
 * a filtered library search.</p>
 *
 * <p><b>Legs.</b> Invalid-then-valid: the invalid index is rejected, the
 * original prompt (candidate list included) is re-sent, and the valid index is
 * applied. Always-invalid: nothing is ever applied, the rejected card does not
 * change zone, and the call passes. Valid index on the first answer still
 * applies with no retry (unchanged behaviour).</p>
 */
public class LLMTargetInvalidIndexTest extends CardTestPlayerBaseLLM {

    /**
     * Scripted stub. The first answer is used until a retry prompt arrives
     * ("ERROR: Your previous answer"); then {@code retryAnswer} is used when
     * non-null. A null {@code retryAnswer} keeps repeating the first answer.
     */
    static class ScriptedTargetClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        private String firstAnswer;
        private String retryAnswer;

        ScriptedTargetClient(LLMConfig config, String firstAnswer, String retryAnswer) {
            super(config);
            this.firstAnswer = firstAnswer;
            this.retryAnswer = retryAnswer;
        }

        void setScript(String firstAnswer, String retryAnswer) {
            this.firstAnswer = firstAnswer;
            this.retryAnswer = retryAnswer;
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answerFor(fullPrompt);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answerFor(fullPrompt);
        }

        private LLMResponse answerFor(String fullPrompt) {
            prompts.add(fullPrompt);
            // The pre-game mulligan is the only other LLM decision in this
            // fixture; keep the hand so it cannot disturb the test.
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            boolean isRetry = fullPrompt != null
                    && fullPrompt.contains("ERROR: Your previous answer");
            String answer = (isRetry && retryAnswer != null) ? retryAnswer : firstAnswer;
            return new LLMResponse("stub thinking", answer);
        }

        /** Prompts from the direct filtered library search (mulligan excluded). */
        List<String> searchPrompts() {
            List<String> out = new ArrayList<>();
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains("=== LIBRARY SEARCH ===")) {
                    out.add(prompt);
                }
            }
            return out;
        }
    }

    private ScriptedTargetClient captureClient;

    @Override
    public List<String> getFullSimulatedPlayers() {
        // PlayerB = LLM seat: it has no priority on PlayerA's turn 1, so the
        // only captured prompts are the direct chooseTarget() calls below.
        return Arrays.asList("PlayerB");
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")  // fixture policy: flash, never pro
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            // Inject AFTER reconnect — reconnect() replaces the client wholesale.
            captureClient = new ScriptedTargetClient(llmPlayer.getLLMConfig(), "1", null);
            llmPlayer.injectTestClient(captureClient);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @BeforeClass
    public static void checkLLMAvailable() {
        // Stub-only: no live model call happens.
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    private TestLLMPlayer llmSeat() {
        return (TestLLMPlayer) ((TestPlayer) playerB).getComputerPlayer();
    }

    /** The filter-mismatched library card, then the legal one: index 1 is INVALID, index 2 valid. */
    private Cards candidateList(Game game, UUID llmId) {
        Card land = findLibraryCard(game, llmId, "Forest");
        Card creature = findLibraryCard(game, llmId, "Silvercoat Lion");
        Assert.assertNotNull("setup: Forest must be in the LLM library", land);
        Assert.assertNotNull("setup: Silvercoat Lion must be in the LLM library", creature);
        Cards cards = new CardsImpl();
        cards.add(land);
        cards.add(creature);
        return cards;
    }

    private static Card findLibraryCard(Game game, UUID playerId, String name) {
        for (Card card : game.getPlayer(playerId).getLibrary().getCards(game)) {
            if (card.getName().equals(name)) {
                return card;
            }
        }
        return null;
    }

    /** A battlefield permanent as the ability source (so the prompt names a real Source). */
    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        return source;
    }

    private static TargetCardInLibrary creatureSearch() {
        return new TargetCardInLibrary(0, 1, new FilterCreatureCard("creature card"));
    }

    private void setUpBoard() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");          // ability source host
        addCard(Zone.LIBRARY, playerB, "Forest");                // invalid for FilterCreatureCard
        addCard(Zone.LIBRARY, playerB, "Silvercoat Lion");       // legal creature
    }

    private void setAnswerScript(String firstAnswer, String retryAnswer) {
        // @Before reset() builds the game (and this stub) before the test body.
        Assert.assertNotNull("setup: LLM stub was not injected", captureClient);
        captureClient.setScript(firstAnswer, retryAnswer);
    }

    @Test
    public void testInvalidIndexIsRejectedAndRepromptedWithTheList() {
        setUpBoard();
        setAnswerScript("1", "2");   // invalid index first, valid index on the retry

        runCode("drive a filtered library search on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Cards candidates = candidateList(game, llmId);
                    Card land = findLibraryCard(game, llmId, "Forest");
                    Card creature = findLibraryCard(game, llmId, "Silvercoat Lion");
                    TargetCardInLibrary target = creatureSearch();

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, candidates, target,
                            sourceHost(game, llmId), game);

                    Assert.assertTrue("a legal retry answer must complete the selection", chosen);
                    Assert.assertEquals("exactly the valid card must be selected",
                            1, target.getTargets().size());
                    Assert.assertTrue("the valid creature must be the selected target",
                            target.getTargets().contains(creature.getId()));
                    Assert.assertFalse("the [INVALID] land must never be a target",
                            target.getTargets().contains(land.getId()));
                    Assert.assertEquals("rejected card must stay in the library", Zone.LIBRARY,
                            game.getState().getZone(land.getId()));

                    Assert.assertEquals("one prompt plus exactly one invalid-index retry",
                            2, captureClient.searchPrompts().size());
                    String firstPrompt = captureClient.searchPrompts().get(0);
                    Assert.assertTrue("the prompt must annotate the filter mismatch:\n" + firstPrompt,
                            firstPrompt.contains("[INVALID — does not match filter]"));
                    Assert.assertTrue("the prompt must list the valid alternative:\n" + firstPrompt,
                            firstPrompt.contains("Silvercoat Lion"));
                    Assert.assertTrue("the prompt must state the valid-choice count:\n" + firstPrompt,
                            firstPrompt.contains("1 valid card choice(s) marked above"));

                    String retryPrompt = captureClient.searchPrompts().get(1);
                    Assert.assertTrue("the re-prompt must carry the original candidate list:\n"
                                    + retryPrompt,
                            retryPrompt.contains("Available targets:")
                                    && retryPrompt.contains("Silvercoat Lion")
                                    && retryPrompt.contains("Forest"));
                    Assert.assertTrue("the re-prompt must explain the rejection:\n" + retryPrompt,
                            retryPrompt.contains("ERROR: Your previous answer")
                                    && retryPrompt.contains("[INVALID — does not match filter]"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    @Test
    public void testAlwaysInvalidIndexIsNeverAppliedAndLeavesStateUntouched() {
        setUpBoard();
        setAnswerScript("1", null);   // every answer names the [INVALID] index

        runCode("drive a filtered library search answered only with an invalid index",
                1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Cards candidates = candidateList(game, llmId);
                    Card land = findLibraryCard(game, llmId, "Forest");
                    Card creature = findLibraryCard(game, llmId, "Silvercoat Lion");
                    Assert.assertEquals("setup: the rejected card starts in the library",
                            Zone.LIBRARY, game.getState().getZone(land.getId()));
                    TargetCardInLibrary target = creatureSearch();

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, candidates, target,
                            sourceHost(game, llmId), game);

                    Assert.assertFalse("an invalid-only answer must pass, never complete", chosen);
                    Assert.assertTrue("no target may be recorded on rejection",
                            target.getTargets().isEmpty());
                    Assert.assertEquals("rejected card must not change zone", Zone.LIBRARY,
                            game.getState().getZone(land.getId()));
                    Assert.assertEquals("the legal card must not be moved either", Zone.LIBRARY,
                            game.getState().getZone(creature.getId()));
                    Assert.assertFalse("the invalid index must never be recorded as a target",
                            target.getTargets().contains(land.getId()));

                    // Initial prompt + two bounded retries (each with the list).
                    Assert.assertEquals("initial prompt plus two bounded retries",
                            3, captureClient.searchPrompts().size());
                    for (String prompt : captureClient.searchPrompts()) {
                        Assert.assertTrue("every re-prompt must carry the candidate list:\n" + prompt,
                                prompt.contains("Available targets:")
                                        && prompt.contains("Silvercoat Lion"));
                    }
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    @Test
    public void testValidIndexStillApplies() {
        setUpBoard();
        setAnswerScript("2", null);   // valid index immediately

        runCode("drive a filtered library search answered with a valid index",
                1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Cards candidates = candidateList(game, llmId);
                    Card land = findLibraryCard(game, llmId, "Forest");
                    Card creature = findLibraryCard(game, llmId, "Silvercoat Lion");
                    TargetCardInLibrary target = creatureSearch();

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, candidates, target,
                            sourceHost(game, llmId), game);

                    Assert.assertTrue("a valid index must complete the selection", chosen);
                    Assert.assertEquals("exactly one target", 1, target.getTargets().size());
                    Assert.assertTrue("the valid creature must be selected",
                            target.getTargets().contains(creature.getId()));
                    Assert.assertFalse("the invalid land must never be selected",
                            target.getTargets().contains(land.getId()));
                    Assert.assertEquals("a valid first answer must not trigger a retry",
                            1, captureClient.searchPrompts().size());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
