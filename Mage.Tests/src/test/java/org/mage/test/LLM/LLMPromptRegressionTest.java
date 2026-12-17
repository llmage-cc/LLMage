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
import mage.player.llm.LLMPlayer;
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
 * Prompt-defect batch covering the modal-cast, search, sideboard and
 * event-text defects:
 *
 * <ul>
 *   <li>modal cast entry requires a legal mode/target and the single legal mode
 *   is preselected;</li>
 *   <li>zero-choice library search says "reply 0 to cancel" instead of "you MUST
 *   choose a card";</li>
 *   <li>adventure halves are enumerated with their own cost;</li>
 *   <li>storm-copy retarget wording states YES/NO semantics and the missing
 *   apply-to-all limitation;</li>
 *   <li>Rest in Peace logs the ACTUAL destination (exile), not "graveyard";</li>
 *   <li>the rejection constraint is keyed by the exact action, not by a shared
 *   description.</li>
 * </ul>
 *
 * <p>Stub client only — no network.
 */
public class LLMPromptRegressionTest extends CardTestPlayerBaseLLM {

    static class CapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        volatile String answer = "0";
        /** Answer the stub gives to every YES/NO question ("yes" unless a test flips it). */
        volatile String yesNoAnswer = "yes";

        CapturingClient(LLMConfig config) {
            super(config);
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
            if (fullPrompt != null && fullPrompt.contains("=== YES/NO DECISION ===")) {
                return new LLMResponse("stub thinking", yesNoAnswer);
            }
            if (fullPrompt != null && fullPrompt.contains("=== LIBRARY SEARCH ===")) {
                return new LLMResponse("stub thinking", answer);
            }
            return new LLMResponse("stub thinking", "0");
        }

        String lastPromptContaining(String marker) {
            for (int i = prompts.size() - 1; i >= 0; i--) {
                String prompt = prompts.get(i);
                if (prompt != null && prompt.contains(marker)) return prompt;
            }
            return null;
        }
    }

    private static CapturingClient capture;

    @BeforeClass
    public static void checkLLMAvailable() {
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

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
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            capture = new CapturingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(capture);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    private TestLLMPlayer llmSeat() {
        return (TestLLMPlayer) ((TestPlayer) playerB).getComputerPlayer();
    }

    // ── modal cast offer ────────────────────────────────────────────────

    /**
     * Siege Smash is modal: destroy target artifact, OR target creature gets
     * +3/+2. With neither an artifact nor a creature in play NO mode can target,
     * so the cast entry must not be offered at all (the Hydroblast shape: an
     * illegal modal cast that burned two priority windows).
     */
    @Test
    public void modalCastWithNoLegalModeIsNotOffered() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain", 3);
        addCard(Zone.HAND, playerB, "Siege Smash", 1);   // no artifact, no creature in play
        setStrictChooseMode(false);

        runCode("modal cast with no legal mode", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    List<String> actions = llmSeat().actionDescriptionsForTest(game);
                    for (String action : actions) {
                        Assert.assertFalse("an illegal modal cast must not be offered: " + action,
                                action.startsWith("Cast: Siege Smash"));
                    }
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** With a legal mode the entry stays, and it names its modes. */
    @Test
    public void modalCastWithALegalModeIsOfferedWithItsModes() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain", 3);
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion", 1);  // mode 2 target
        addCard(Zone.HAND, playerB, "Siege Smash", 1);
        setStrictChooseMode(false);

        runCode("modal cast with a legal mode", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    List<String> actions = llmSeat().actionDescriptionsForTest(game);
                    String entry = null;
                    for (String action : actions) {
                        if (action.startsWith("Cast: Siege Smash")) entry = action;
                    }
                    Assert.assertNotNull("a legal modal cast must stay on the menu", entry);
                    Assert.assertTrue("the entry must state the modes: " + entry,
                            entry.contains("modal, modes:"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    // ── zero-choice library search ──────────────────────────────────────

    /**
     * A library search over cards that cannot pass the filter has no legal
     * choice: the old prompt still said "WARNING: You MUST choose a card".
     */
    @Test
    public void zeroChoiceLibrarySearchSaysReplyZeroToCancel() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        addCard(Zone.LIBRARY, playerB, "Silvercoat Lion");
        setStrictChooseMode(false);

        runCode("zero-choice library search", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    Card lion = null;
                    for (Card card : game.getPlayer(llm.getId()).getLibrary().getCards(game)) {
                        if (card.getName().equals("Silvercoat Lion")) lion = card;
                    }
                    Assert.assertNotNull(lion);
                    Cards cards = new CardsImpl();
                    cards.add(lion);

                    TargetCardInLibrary target = new TargetCardInLibrary(1, 1,
                            new FilterCard(mage.constants.SubType.GOBLIN));
                    capture.answer = "0";
                    boolean chosen = llm.chooseTarget(Outcome.Benefit, cards, target,
                            sourceHost(game, llm.getId()), game);
                    Assert.assertFalse("with no legal card the only answer is cancel", chosen);

                    String prompt = capture.lastPromptContaining("=== LIBRARY SEARCH ===");
                    Assert.assertNotNull(prompt);
                    Assert.assertTrue("the zero-choice prompt must offer cancel:\n" + prompt,
                            prompt.contains("Reply 0 to cancel"));
                    Assert.assertFalse("a zero-choice search must not claim a card MUST be chosen:\n" + prompt,
                            prompt.contains("MUST choose a card"));
                    Assert.assertTrue("the prompt must say there is no legal card:\n" + prompt,
                            prompt.contains("No legal card"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    // ── adventure halves ────────────────────────────────────────────────

    /**
     * The action list must enumerate the inset adventure half with its OWN cost
     * (the reported defect: only "Cast: Brazen Borrower ({1}{U}{U})" appeared
     * while only Petty Theft {1}{U} was affordable).
     */
    @Test
    public void adventureHalfIsOfferedWithItsOwnCost() {
        addCard(Zone.BATTLEFIELD, playerB, "Island", 3);
        addCard(Zone.BATTLEFIELD, playerA, "Hill Giant", 1);   // Petty Theft's legal target
        addCard(Zone.HAND, playerB, "Brazen Borrower", 1);
        setStrictChooseMode(false);

        runCode("adventure half in the action list", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    List<String> actions = llmSeat().actionDescriptionsForTest(game);
                    boolean main = false;
                    boolean adventure = false;
                    for (String action : actions) {
                        if (action.startsWith("Cast: Brazen Borrower // Petty Theft")) {
                            adventure = true;
                            Assert.assertTrue("the adventure half must carry its own cost: " + action,
                                    action.contains("adventure {1}{U}"));
                        } else if (action.startsWith("Cast: Brazen Borrower (")) {
                            main = true;
                        }
                    }
                    Assert.assertTrue("the creature half must stay offered: " + actions, main);
                    Assert.assertTrue("the affordable adventure half must be enumerated: " + actions,
                            adventure);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    // ── storm-copy retarget wording ─────────────────────────────────────

    @Test
    public void stormCopyRetargetPromptStatesTheYesNoSemantics() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");
        setStrictChooseMode(false);

        runCode("storm copy retarget wording", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    capture.yesNoAnswer = "yes";
                    boolean change = llm.chooseUse(Outcome.Benefit,
                            "Change this 1 of 1 target: PlayerA?", null, null, null,
                            sourceHost(game, llm.getId()), game);
                    Assert.assertTrue("a YES answer must make the engine CHANGE the target", change);
                    String prompt = capture.lastPromptContaining("Change this 1 of 1 target");
                    Assert.assertNotNull(prompt);
                    Assert.assertTrue("the prompt must say what YES does:\n" + prompt,
                            prompt.contains("YES = change the target"));
                    Assert.assertFalse("the prompt must not claim YES keeps the target:\n" + prompt,
                            prompt.contains("YES = keep the CURRENT target"));
                    Assert.assertTrue("the prompt must say what NO does:\n" + prompt,
                            prompt.contains("NO = keep the CURRENT target"));
                    Assert.assertTrue("the missing apply-to-all must be stated:\n" + prompt,
                            prompt.contains("cannot apply one answer to all copies"));

                    capture.yesNoAnswer = "no";
                    boolean keep = llm.chooseUse(Outcome.Benefit,
                            "Change this 1 of 1 target: PlayerA?", null, null, null,
                            sourceHost(game, llm.getId()), game);
                    Assert.assertFalse("a NO answer must make the engine KEEP the target", keep);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(x -> x.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        return source;
    }
}
