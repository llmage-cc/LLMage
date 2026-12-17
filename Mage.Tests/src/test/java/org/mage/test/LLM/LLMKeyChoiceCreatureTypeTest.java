package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.GainLifeEffect;
import mage.choices.ChoiceCreatureType;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMPlayer;
import mage.player.llm.LLMResponse;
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
 * Regression for the creature-type KEY-CHOICE defect.
 *
 * <p><b>Defect.</b> {@code ChoiceCreatureType} fills {@code keyChoices} only;
 * its {@code getChoices()} value set stays empty. {@code LLMPlayer.choose} read
 * {@code getChoices()}, saw nothing and delegated to
 * {@code ComputerPlayer.choose} → {@code ChoiceImpl.setRandomChoice}, which
 * picked a RANDOM key. Cavern of Souls / Secluded Courtyard therefore named
 * Tentacle, Calamari, Jem'Hadar … with no prompt and no answer (5 of 8 seats in
 * one bracket).
 *
 * <p><b>Settled contract.</b> Key-choice dialogs go to the
 * model: {@code onChooseStart} before rendering, {@code onChooseEnd} after the
 * selection, the result stored with {@code setChoiceByKey} (the canonical key).
 * Creature types show a bounded, relevance-sorted suggestion list and accept
 * ANY legal type by exact name, case-insensitively; no random and no heuristic
 * substitution.
 *
 * <p>Fixture: PlayerB is the LLM seat with a prompt-capturing stub (no network);
 * the test drives the real {@code ChoiceCreatureType} through
 * {@code LLMPlayer.choose}.
 */
public class LLMKeyChoiceCreatureTypeTest extends CardTestPlayerBaseLLM {

    /** Records every prompt and answers the creature-type dialog from the test. */
    static class CapturingClient extends LLMClient {
        final List<String> prompts = new ArrayList<>();
        volatile String answer = "Eldrazi";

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
            if (fullPrompt != null && fullPrompt.contains("=== CHOOSE CREATURE TYPE ===")) {
                return new LLMResponse("stub thinking", answer);
            }
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", "0");
        }

        String creatureTypePrompt() {
            for (String prompt : prompts) {
                if (prompt != null && prompt.contains("=== CHOOSE CREATURE TYPE ===")) {
                    return prompt;
                }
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
        // PlayerB = LLM seat: no priority on PlayerA's turn, so the only
        // decision under test is the direct choose() call.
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

    /**
     * The dialog's source host. A Mountain is used instead of Cavern of Souls on
     * purpose: Cavern's own ETB choice would fire when the card is put onto the
     * battlefield, so the dialog under test is constructed explicitly against a
     * plain permanent (the ChoiceCreatureType shape is what is under test).
     */
    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        return source;
    }

    private void setUpBoard() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");          // source host
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion");   // Cat (me)
        addCard(Zone.BATTLEFIELD, playerA, "Grizzly Bears");     // Bear (opponent)
        setStrictChooseMode(false);
    }

    /**
     * THE BUG: a key-only dialog must be PROMPTED and its answer must select the
     * canonical key. Pre-fix no prompt is captured (random ComputerPlayer pick).
     */
    @Test
    public void creatureTypeDialogIsPromptedAndSelectsTheCanonicalKey() {
        setUpBoard();
        capture.answer = "eldrazi";  // mixed case, not in the suggestion list

        runCode("answer a creature-type dialog on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    ChoiceCreatureType choice = new ChoiceCreatureType(game,
                            sourceHost(game, llm.getId()), true, "Choose a creature type");

                    boolean chosen = llm.choose(Outcome.Benefit, choice, game);
                    Assert.assertTrue("the key-choice dialog must be answered", chosen);
                    Assert.assertEquals("the canonical key must be selected (case-insensitive exact name)",
                            "Eldrazi", choice.getChoiceKey());
                    Assert.assertEquals("setChoiceByKey must also store the value", "Eldrazi",
                            choice.getChoiceValue());

                    String prompt = capture.creatureTypePrompt();
                    Assert.assertNotNull("a key-choice dialog must reach the model (no random fallback)", prompt);
                    Assert.assertTrue("creature-type header expected:\n" + prompt,
                            prompt.contains("=== CHOOSE CREATURE TYPE ==="));
                    Assert.assertTrue("the source must be named:\n" + prompt,
                            prompt.contains("Source: Mountain"));
                    Assert.assertTrue("the prompt must allow any legal type:\n" + prompt,
                            prompt.contains("You may choose any legal creature type"));
                    Assert.assertTrue("the answer grammar must be an exact name:\n" + prompt,
                            prompt.contains("Reply with ONLY its exact name"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Suggestions are relevance-sorted with (me)/(opponent) and never a filter. */
    @Test
    public void suggestionsAreAnnotatedAndUnlistedTypesRemainLegal() {
        setUpBoard();
        capture.answer = "Brushwagg";  // legal type, visible nowhere on the board

        runCode("choose an unlisted but legal creature type", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    ChoiceCreatureType choice = new ChoiceCreatureType(game,
                            sourceHost(game, llm.getId()), true, "Choose a creature type");

                    Assert.assertTrue(llm.choose(Outcome.Benefit, choice, game));
                    Assert.assertEquals("an unlisted legal type is still a legal answer",
                            "Brushwagg", choice.getChoiceKey());

                    String prompt = capture.creatureTypePrompt();
                    Assert.assertNotNull(prompt);
                    Assert.assertTrue("own visible type must be suggested and annotated:\n" + prompt,
                            prompt.contains("Cat (me)"));
                    Assert.assertTrue("opponent-visible type must be annotated:\n" + prompt,
                            prompt.contains("Bear (opponent)"));
                    Assert.assertFalse("suggestions are not a whitelist — the answer was accepted anyway",
                            prompt.contains("ONLY from the list"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** An unknown type cannot select anything: bounded correction, then a throw. */
    @Test
    public void unknownTypeNeverSelectsAHeuristicChoice() {
        setUpBoard();
        capture.answer = "Definitely Not A Creature Type";

        runCode("reject an unknown creature type", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    ChoiceCreatureType choice = new ChoiceCreatureType(game,
                            sourceHost(game, llm.getId()), true, "Choose a creature type");
                    try {
                        llm.choose(Outcome.Benefit, choice, game);
                        Assert.fail("an unknown type must never be substituted with a heuristic choice");
                    } catch (RuntimeException expected) {
                        Assert.assertTrue("the failure must mention the creature type contract: "
                                        + expected.getMessage(),
                                expected.getMessage().contains("not a legal creature type"));
                        Assert.assertNull("no key may be selected on failure", choice.getChoiceKey());
                    }
                    Assert.assertNotNull("the dialog was prompted at least once",
                            capture.creatureTypePrompt());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Static resolution unit: decorated suggestion values map back to bare keys. */
    @Test
    public void decoratedSuggestionValuesResolveToTheCanonicalKey() {
        ChoiceCreatureType choice = new ChoiceCreatureType(
                new mage.game.TwoPlayerDuel(mage.constants.MultiplayerAttackOption.LEFT,
                        RangeOfInfluence.ONE,
                        mage.game.mulligan.MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7),
                null, true, "Choose a creature type");
        choice.getKeyChoices().put("Eldrazi", "Eldrazi (me)");
        Assert.assertEquals("Eldrazi", LLMPlayer.resolveCreatureTypeKey(choice, "Eldrazi"));
        Assert.assertEquals("Eldrazi", LLMPlayer.resolveCreatureTypeKey(choice, "eldrazi"));
        Assert.assertEquals("Eldrazi", LLMPlayer.resolveCreatureTypeKey(choice, "Eldrazi (me)"));
        Assert.assertNull(LLMPlayer.resolveCreatureTypeKey(choice, "Eldra"));
        Assert.assertNull(LLMPlayer.resolveCreatureTypeKey(choice, "Eldrazi and Construct"));
    }

    /** The suggestion list is bounded and only carries annotated (visible) types. */
    @Test
    public void suggestionListIsBoundedAndRelevanceFiltered() {
        ChoiceCreatureType choice = new ChoiceCreatureType(
                new mage.game.TwoPlayerDuel(mage.constants.MultiplayerAttackOption.LEFT,
                        RangeOfInfluence.ONE,
                        mage.game.mulligan.MulliganType.GAME_DEFAULT.getMulligan(0), 60, 20, 7),
                null, true, "Choose a creature type");
        // No annotations → no suggestions (never guess a "relevant" type).
        Assert.assertTrue(LLMPlayer.suggestedCreatureTypeKeys(choice).isEmpty());
        choice.getKeyChoices().put("Eldrazi", "Eldrazi (me)");
        choice.getKeyChoices().put("Construct", "Construct (me, opponent)");
        choice.getKeyChoices().put("Brushwagg", "Brushwagg");
        // Relevance order comes from the dialog's own sortData: my types first.
        choice.getSortData().put("Eldrazi", -100);
        choice.getSortData().put("Construct", -110);
        List<String> suggestions = LLMPlayer.suggestedCreatureTypeKeys(choice);
        Assert.assertEquals(Arrays.asList("Construct", "Eldrazi"), suggestions);
        Assert.assertTrue("the suggestion list must be bounded",
                suggestions.size() <= LLMPlayer.CREATURE_TYPE_SUGGESTION_LIMIT);
    }
}
