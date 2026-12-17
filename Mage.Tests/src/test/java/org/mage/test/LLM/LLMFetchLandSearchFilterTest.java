package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.FetchLandActivatedAbility;
import mage.cards.Card;
import mage.cards.Cards;
import mage.cards.CardsImpl;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.SubType;
import mage.constants.Zone;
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
 * Filtered library search regression: a fetchland's search must never offer,
 * accept or apply a card outside the printed filter.
 *
 * <p><b>Defect.</b> A library search larger than 50 cards is presented by
 * {@code LLMPlayer.presentLargeCardTargetChoice}, which built its name list
 * from every card the engine handed it and applied any name it matched.
 * {@code TargetCardInLibrary.choose} deliberately hands the player the WHOLE
 * library ({@code TargetCardInLibrary.java:69-77}) and {@code TargetImpl.add}
 * checks nothing, so the player implementation owns the filter gate — the
 * numbered path applies {@code TargetCard.canTarget} per candidate, the
 * free-text path applied none. In one reported game the seat sacrificed
 * Windswept Heath ("Search your library for a Forest or Plains
 * card"), the prompt listed {@code Mountain}, the seat answered
 * {@code Mountain}, and the Mountain entered the battlefield.
 *
 * <p><b>Contract.</b> The presented name list contains only cards the target
 * accepts; an off-filter name is rejected with a filter-specific message and
 * never applied; a library with no legal card gets no provider call and
 * resolves as a legal "find nothing" (the fetchland's cost is already paid).
 *
 * <p><b>Fixture.</b> PlayerB is the LLM seat (no priority on PlayerA's turn 1,
 * so every captured prompt is the direct call). The default fixture deck is 71
 * Mountains, so the engine's candidate list is always larger than 50 and the
 * free-text path is exercised with real library contents; the injected Plains,
 * Forest and Plateau are the legal fetch targets and the deck's Mountains are
 * the off-filter ones. The target comes from the real
 * {@link FetchLandActivatedAbility}, so the test follows the card if its filter
 * ever changes.
 */
public class LLMFetchLandSearchFilterTest extends CardTestPlayerBaseLLM {

    /**
     * Scripted stub: answers card-search prompts from a list (last answer
     * repeats), keeps the hand, and passes every other prompt.
     */
    static class ScriptedSearchClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        private final List<String> answers = new ArrayList<>();
        private int searchAnswers = 0;

        ScriptedSearchClient(LLMConfig config) {
            super(config);
        }

        void setScript(String... script) {
            answers.clear();
            answers.addAll(Arrays.asList(script));
            searchAnswers = 0;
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
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            if (isCardSearch(fullPrompt)) {
                Assert.assertFalse("test bug: no card-search answer scripted", answers.isEmpty());
                String answer = searchAnswers < answers.size()
                        ? answers.get(searchAnswers)
                        : answers.get(answers.size() - 1);
                searchAnswers++;
                return new LLMResponse("stub thinking", answer);
            }
            // Priority/menu decisions: pass. None is expected in this fixture.
            return new LLMResponse("stub thinking", "0");
        }

        /** The initial prompt and every correction prompt carry this section. */
        private static boolean isCardSearch(String prompt) {
            return prompt != null
                    && (prompt.contains("=== CARD SEARCH ===")
                    || prompt.contains("=== AVAILABLE CARDS ("));
        }

        List<String> searchPrompts() {
            List<String> out = new ArrayList<>();
            for (String prompt : prompts) {
                if (isCardSearch(prompt)) {
                    out.add(prompt);
                }
            }
            return out;
        }
    }

    private ScriptedSearchClient captureClient;

    @Override
    public List<String> getFullSimulatedPlayers() {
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
            captureClient = new ScriptedSearchClient(llmPlayer.getLLMConfig());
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

    /** The fetch target itself, so the filter under test is the card's own. */
    private static Ability heathAbility(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Windswept Heath")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Windswept Heath host must be on the LLM battlefield", host);
        Ability source = new FetchLandActivatedAbility(SubType.FOREST, SubType.PLAINS);
        source.setSourceId(host.getId());
        return source;
    }

    private static TargetCardInLibrary searchTarget(Ability source) {
        return (TargetCardInLibrary) ((mage.abilities.effects.SearchEffect) source.getEffects().get(0))
                .getTarget();
    }

    /** Exactly the candidate set the engine hands the player (the whole library). */
    private static Cards libraryCandidates(Game game, UUID llmId) {
        Cards cards = new CardsImpl();
        for (Card card : game.getPlayer(llmId).getLibrary().getCards(game)) {
            cards.add(card);
        }
        Assert.assertTrue("setup: the library must exceed the 50-card free-text threshold, was "
                + cards.size(), cards.size() > 50);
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

    /** The AVAILABLE CARDS section only — the board line must not be searched. */
    private static String availableSection(String prompt) {
        int start = prompt.indexOf("=== AVAILABLE CARDS (");
        if (start < 0) {
            return "";
        }
        int end = prompt.indexOf("Reply with", start);
        return end < 0 ? prompt.substring(start) : prompt.substring(start, end);
    }

    private void setUpBoard() {
        addCard(Zone.BATTLEFIELD, playerB, "Windswept Heath");  // ability source host
        addCard(Zone.LIBRARY, playerB, "Plains");               // legal: Plains land type
        addCard(Zone.LIBRARY, playerB, "Forest");               // legal: Forest land type
        addCard(Zone.LIBRARY, playerB, "Plateau");              // legal: Plains land type (also Mountain)
    }

    private void setAnswerScript(String... script) {
        Assert.assertNotNull("setup: LLM stub was not injected", captureClient);
        captureClient.setScript(script);
    }

    @Test
    public void testOffFilterNameIsNotOfferedAndIsRejectedThenCorrected() {
        setUpBoard();
        setAnswerScript("Mountain", "Plains");   // the witnessed illegal answer, then a legal one

        runCode("drive a filtered fetchland search answered with an off-filter card",
                1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Ability source = heathAbility(game, llmId);
                    TargetCardInLibrary target = searchTarget(source);
                    Card mountain = findLibraryCard(game, llmId, "Mountain");
                    Card plains = findLibraryCard(game, llmId, "Plains");
                    Assert.assertNotNull("setup: Mountain must be in the library", mountain);
                    Assert.assertNotNull("setup: Plains must be in the library", plains);

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, libraryCandidates(game, llmId),
                            target, source, game);

                    Assert.assertTrue("the legal retry answer must complete the selection", chosen);

                    List<String> prompts = captureClient.searchPrompts();
                    Assert.assertFalse("a card search must be presented", prompts.isEmpty());
                    String first = prompts.get(0);
                    String firstCards = availableSection(first);
                    Assert.assertFalse("the off-filter Mountain must never be presented:\n" + firstCards,
                            firstCards.contains("Mountain"));
                    Assert.assertTrue("the legal Plains must be presented:\n" + firstCards,
                            firstCards.contains("Plains"));
                    Assert.assertTrue("the legal Forest must be presented:\n" + firstCards,
                            firstCards.contains("Forest"));
                    Assert.assertTrue("Plateau is a Plains card and must be presented:\n" + firstCards,
                            firstCards.contains("Plateau"));
                    Assert.assertTrue("the prompt must state the printed filter:\n" + first,
                            first.contains("Forest or Plains"));

                    Assert.assertEquals("one prompt plus exactly one off-filter retry",
                            2, prompts.size());
                    String retry = prompts.get(1);
                    Assert.assertTrue("the retry must name the filter, not claim the card unknown:\n"
                                    + retry,
                            retry.contains("do not match this search's filter"));
                    String retryCards = availableSection(retry);
                    Assert.assertFalse("the retry list must not offer Mountain:\n" + retryCards,
                            retryCards.contains("Mountain"));
                    Assert.assertTrue("the retry list must still offer Plains:\n" + retryCards,
                            retryCards.contains("Plains"));

                    Assert.assertEquals("exactly the legal card must be selected",
                            1, target.getTargets().size());
                    Assert.assertTrue("the fetch must select the Plains",
                            target.getTargets().contains(plains.getId()));
                    Assert.assertFalse("the off-filter Mountain must never be a target",
                            target.getTargets().contains(mountain.getId()));
                    Assert.assertEquals("the rejected Mountain must stay in the library",
                            Zone.LIBRARY, game.getState().getZone(mountain.getId()));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    @Test
    public void testOffFilterNameRepeatedIsNeverApplied() {
        setUpBoard();
        setAnswerScript("Mountain", "Mountain", "Forest");  // illegal twice, legal on the second retry

        runCode("drive a filtered fetchland search answered with the off-filter card twice",
                1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Ability source = heathAbility(game, llmId);
                    TargetCardInLibrary target = searchTarget(source);
                    Card mountain = findLibraryCard(game, llmId, "Mountain");
                    Card forest = findLibraryCard(game, llmId, "Forest");
                    Assert.assertNotNull("setup: Mountain must be in the library", mountain);
                    Assert.assertNotNull("setup: Forest must be in the library", forest);

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, libraryCandidates(game, llmId),
                            target, source, game);

                    Assert.assertTrue("the final legal answer must complete the selection", chosen);
                    Assert.assertEquals("initial prompt plus two bounded retries",
                            3, captureClient.searchPrompts().size());
                    Assert.assertEquals("exactly one target", 1, target.getTargets().size());
                    Assert.assertTrue("the legal Forest must be selected",
                            target.getTargets().contains(forest.getId()));
                    Assert.assertFalse("the repeated Mountain answer must never be applied",
                            target.getTargets().contains(mountain.getId()));
                    Assert.assertEquals("the repeatedly named Mountain must stay in the library",
                            Zone.LIBRARY, game.getState().getZone(mountain.getId()));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    @Test
    public void testLibraryWithNoLegalCardSkipsThePromptAndTakesNothing() {
        // The witnessed board: the deck's Mountains are the only library cards
        // (the Plains had already been fetched on turn 1).
        addCard(Zone.BATTLEFIELD, playerB, "Windswept Heath");  // ability source host
        setAnswerScript("Mountain");

        runCode("drive a filtered fetchland search whose library holds no legal card",
                1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Ability source = heathAbility(game, llmId);
                    TargetCardInLibrary target = searchTarget(source);
                    Card mountain = findLibraryCard(game, llmId, "Mountain");
                    Assert.assertNotNull("setup: the fixture deck must contain Mountain", mountain);

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, libraryCandidates(game, llmId),
                            target, source, game);

                    Assert.assertFalse("with no legal card the search must resolve as find-nothing",
                            chosen);
                    Assert.assertTrue("no target may be recorded", target.getTargets().isEmpty());
                    Assert.assertEquals("no card may be moved or selected", Zone.LIBRARY,
                            game.getState().getZone(mountain.getId()));
                    Assert.assertTrue("no model call may be spent on a search with no legal card, prompts: "
                                    + captureClient.prompts.size(),
                            captureClient.searchPrompts().isEmpty());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
