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
import mage.filter.FilterCard;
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
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Regression for the surveil prompt mislabelling in
 * {@code LLMPlayer.presentTargetChoice}.
 *
 * <p><b>Defect.</b> A surveil is a {@code Zone.LIBRARY} card pick, so
 * {@code isLibrarySearch} was true and the prompt rendered the library-search
 * header and the paid-cost warning: {@code === LIBRARY SEARCH ===} plus "WARNING:
 * You MUST choose a card — you already paid the cost to search." Neither is true for
 * surveil: the card may legally stay on top of the library and choosing nothing is
 * the keep-on-top branch, not a declined search. The model was pushed to mill a card
 * it was allowed to keep.</p>
 *
 * <p><b>Contract.</b> When the reason carries the engine's {@code (Surveil)} marker
 * ({@code PlayerImpl.doSurveil}'s {@code TargetCard}, {@code PlayerImpl.java:5734-5737}),
 * the prompt renders a surveil-specific header/instruction
 * ("Put it into your graveyard, or keep it on top.") and neither library-search line,
 * while keeping the same 0..1 choice: the same numbered options, option 0 declining
 * (= keep on top) and option 1 putting exactly that card into the graveyard.</p>
 *
 * <p><b>Fixture.</b> PlayerB is the LLM seat; the test drives
 * {@code chooseTarget(Outcome, Cards, TargetCard, …)} with the engine's exact surveil
 * target shape and a prompt-capturing stub (no network). Pre-fix the header and the
 * warning assertions fail; the 0..1 semantics assertions pass on both sides.</p>
 */
public class LLMSurveilPromptTest extends CardTestPlayerBaseLLM {

    /** Records every prompt and answers the surveil pick with the test's script. */
    static class SurveilCapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        private final Supplier<String> answer;

        SurveilCapturingClient(LLMConfig config, Supplier<String> answer) {
            super(config);
            this.answer = answer;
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

        @Override
        public LLMResponse chatConversationNoThinking(String fullPrompt, String compactSummary,
                                                      String promptType, Integer turn, String phaseStep,
                                                      String effortOverride) {
            return answerFor(fullPrompt);
        }

        private LLMResponse answerFor(String fullPrompt) {
            prompts.add(fullPrompt);
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", answer.get());
        }

        /** The surveil prompt — header-independent, so the pre-fix shape is captured too. */
        String surveilPrompt() {
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains("(Surveil)")) {
                    return prompt;
                }
            }
            return null;
        }
    }

    /** Answer used by the stub for the surveil pick; set before {@code execute()}. */
    private String stubAnswer = "1";
    private SurveilCapturingClient captureClient;

    @Override
    public List<String> getFullSimulatedPlayers() {
        // PlayerB = LLM seat: no priority on PlayerA's turn 1, so the only
        // decision under test is the direct chooseTarget() call.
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
            captureClient = new SurveilCapturingClient(llmPlayer.getLLMConfig(), () -> stubAnswer);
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

    /** A battlefield permanent as the ability source, so the prompt has real source context. */
    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        return source;
    }

    private static Card libraryCard(Game game, UUID llmId, String name) {
        for (Card card : game.getPlayer(llmId).getLibrary().getCards(game)) {
            if (card.getName().equals(name)) {
                return card;
            }
        }
        return null;
    }

    /** The engine's exact surveil target shape ({@code PlayerImpl.doSurveil}). */
    private static TargetCardInLibrary surveilTarget() {
        // PlayerImpl.doSurveil's exact shape (PlayerImpl.java:5734-5737): a 0..1
        // card pick over the top of the library, named "(Surveil)".
        return new TargetCardInLibrary(0, 1,
                new FilterCard("card to PUT into your GRAVEYARD (Surveil)"));
    }

    private static Cards single(Card card) {
        Cards cards = new CardsImpl();
        cards.add(card);
        return cards;
    }

    private void setUpBoard() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");     // ability source host
        addCard(Zone.LIBRARY, playerB, "Silvercoat Lion");  // the looked-at top card
    }

    /**
     * The prompt half of the defect: no library-search header, no "MUST choose a
     * card" warning, a surveil-specific instruction, and the same options.
     */
    @Test
    public void surveilPromptIsSurveilSpecific() {
        setUpBoard();

        runCode("drive a surveil pick on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Card top = libraryCard(game, llmId, "Silvercoat Lion");
                    Assert.assertNotNull("setup: Silvercoat Lion must be in the LLM library", top);

                    TargetCardInLibrary target = surveilTarget();
                    boolean chosen = llm.chooseTarget(Outcome.Benefit, single(top),
                            target, sourceHost(game, llmId), game);
                    Assert.assertTrue("the surveil pick must complete", chosen);

                    String prompt = captureClient.surveilPrompt();
                    Assert.assertNotNull("the surveil decision must have been prompted", prompt);

                    Assert.assertTrue("a surveil renders its own header:\n" + prompt,
                            prompt.contains("=== SURVEIL ==="));
                    Assert.assertFalse("a surveil is not a library search:\n" + prompt,
                            prompt.contains("=== LIBRARY SEARCH ==="));
                    Assert.assertFalse("a surveil must not claim the cost was already paid:\n" + prompt,
                            prompt.contains("MUST choose a card"));
                    Assert.assertTrue("the surveil instruction must state both legal outcomes:\n" + prompt,
                            prompt.contains("Put it into your graveyard, or keep it on top."));

                    // Same 0..1 choice and the same options as before the fix.
                    Assert.assertTrue("the 0..1 choice semantics must be kept:\n" + prompt,
                            prompt.contains("Choose 0 to 1 target(s) from 1 option(s)."));
                    Assert.assertTrue("the looked-at card must be option 1:\n" + prompt,
                            prompt.contains("1. Silvercoat Lion"));
                    Assert.assertTrue("option 0 (keep on top) must stay:\n" + prompt,
                            prompt.contains("0. Cancel"));

                    Assert.assertEquals("option 1 selects exactly the looked-at card", 1,
                            target.getTargets().size());
                    Assert.assertEquals("the selected card is the offered one",
                            top.getId(), target.getTargets().iterator().next());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Option 0 stays the keep-on-top branch: no card is selected, nothing is milled. */
    @Test
    public void optionZeroKeepsTheCardOnTop() {
        stubAnswer = "0";
        setUpBoard();

        runCode("decline the surveil on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Card top = libraryCard(game, llmId, "Silvercoat Lion");
                    Assert.assertNotNull("setup: Silvercoat Lion must be in the LLM library", top);

                    TargetCardInLibrary target = surveilTarget();
                    boolean chosen = llm.chooseTarget(Outcome.Benefit, single(top),
                            target, sourceHost(game, llmId), game);
                    Assert.assertFalse("declining a 0..1 surveil is not a completed selection", chosen);
                    Assert.assertTrue("declining picks no card, so it stays on top",
                            target.getTargets().isEmpty());

                    String prompt = captureClient.surveilPrompt();
                    Assert.assertNotNull("the surveil decision must have been prompted", prompt);
                    Assert.assertTrue("the decline branch keeps the surveil instruction:\n" + prompt,
                            prompt.contains("Put it into your graveyard, or keep it on top."));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /**
     * Option 0 in a surveil means KEEP ON TOP, not "declined".
     *
     * <p>Drives the exact {@code PlayerImpl.doSurveil} chain (a 0..1
     * {@code TargetCard} over the top of the library, reason "(Surveil)"),
     * answers 0, and asserts the self-log names the actual choice. Pre-fix the
     * line reads "Declined surveil for Mountain" — the label assertion is RED.</p>
     */
    @Test
    public void optionZeroLogsKeptOnTopNotDeclined() {
        stubAnswer = "0";
        setUpBoard();

        runCode("keep the surveilled card on top", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();
                    Card topBefore = game.getPlayer(llmId).getLibrary()
                            .getTopCards(game, 1).iterator().next();
                    int librarySizeBefore = game.getPlayer(llmId).getLibrary().size();

                    // The exact engine call PlayerImpl.doSurveil makes (0..1 card
                    // pick over the library, target reason carries "(Surveil)").
                    llm.doSurveil(1, sourceHost(game, llmId), game);

                    List<String> selfLog = llm.selfLogForTest();
                    Assert.assertTrue("option 0 keeps the card on top and must say so; selfLog="
                                    + selfLog,
                            selfLog.stream().anyMatch(line ->
                                    line.contains("Kept on top (surveil) for Mountain")));
                    Assert.assertFalse("a keep-on-top choice must not be logged as a decline; selfLog="
                                    + selfLog,
                            selfLog.stream().anyMatch(line -> line.contains("Declined surveil")));

                    Set<Card> remaining = game.getPlayer(llmId).getLibrary().getTopCards(game, 1);
                    Assert.assertEquals("exactly the looked-at card is on top", 1, remaining.size());
                    Assert.assertEquals("the looked-at card must stay on top", topBefore.getId(),
                            remaining.iterator().next().getId());
                    Assert.assertEquals("keep-on-top must not move a card out of the library",
                            librarySizeBefore, game.getPlayer(llmId).getLibrary().size());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
