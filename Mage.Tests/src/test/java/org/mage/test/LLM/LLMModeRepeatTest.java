package org.mage.test.LLM;

import mage.abilities.Mode;
import mage.abilities.Modes;
import mage.abilities.effects.Effect;
import mage.abilities.effects.common.DestroyAllEffect;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.filter.common.FilterArtifactPermanent;
import mage.player.llm.LLMPlayer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fiery Confluence mode selection.
 *
 * <p>The defect (verified in the postgame parser analysis):
 * {@code chooseMode} filtered every
 * already-selected mode out of the menu even when the card allows repeats
 * ({@code setMayChooseSameModeMoreThanOnce(true)}, FieryConfluence.java), and
 * then auto-returned the last remaining mode without prompting. The observed
 * result: the model chose modes 2 then 1, and the spell resolved
 * {@code (mode 1) (mode 2) (mode 3)} — mode 3 was never chosen.
 *
 * <p>Encoded here: the repeatable mode stays on every prompt, the model can
 * choose mode 2 three times, and the last remaining mode is always asked for —
 * never auto-committed.
 *
 * <p>No live model calls.
 */
public class LLMModeRepeatTest extends CardTestPlayerBaseLLM {

    private ModeStubClient stub;

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            // Stub after reconnect (reconnect replaces the client wholesale).
            stub = new ModeStubClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(stub);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Casts Fiery Confluence when it is on the priority menu, answers mode
     * prompts from a pre-set queue, and picks Bonesplitter for "destroy target
     * artifact".
     */
    static class ModeStubClient extends mage.player.llm.LLMClient {
        final List<String> modePrompts = new ArrayList<>();
        private final Deque<String> modeAnswers = new ArrayDeque<>();

        ModeStubClient(mage.player.llm.LLMConfig config) { super(config); }

        void setModeAnswers(String... answers) {
            modeAnswers.clear();
            modeAnswers.addAll(Arrays.asList(answers));
        }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            if ("mode".equals(promptType)) {
                modePrompts.add(fullPrompt);
                String answer = modeAnswers.isEmpty() ? "1" : modeAnswers.poll();
                return new mage.player.llm.LLMResponse("stub", answer);
            }
            if ("priority".equals(promptType)) {
                String idx = numberedLineContaining(fullPrompt, "Cast: Fiery Confluence");
                return new mage.player.llm.LLMResponse("stub", idx != null ? idx : "0");
            }
            if ("target".equals(promptType)) {
                String idx = numberedLineContaining(fullPrompt, "Bonesplitter");
                return new mage.player.llm.LLMResponse("stub", idx != null ? idx : "1");
            }
            return new mage.player.llm.LLMResponse("stub", "0");
        }
    }

    /** Number of the first prompt line "{n}. ...needle...", or null. */
    private static String numberedLineContaining(String prompt, String needle) {
        Matcher m = Pattern.compile("(?m)^(\\d+)\\. .*" + Pattern.quote(needle) + ".*$").matcher(prompt);
        return m.find() ? m.group(1) : null;
    }

    /** Does this prompt list canonical mode {@code n} as selectable? */
    private static boolean listsMode(String prompt, int n) {
        return Pattern.compile("(?m)^" + n + "\\. ").matcher(prompt).find();
    }

    private void setUpFieryConfluenceBoard() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 4);
        addCard(Zone.BATTLEFIELD, playerA, "Bonesplitter", 1);  // mode 3 target
        addCard(Zone.HAND, playerA, "Fiery Confluence", 1);
        setStopAt(1, PhaseStep.END_TURN);
    }

    /**
     * "Choose three. You may choose the same mode more than once." — choosing
     * mode 2 three times must be possible; the menu must keep offering 2 on
     * every one of the three prompts, and the spell must deal 2 damage per
     * chosen mode (6 total).
     */
    @Test
    public void fieryConfluenceCanChooseModeTwoThreeTimes() {
        setUpFieryConfluenceBoard();
        stub.setModeAnswers("2", "2", "2");

        execute();

        Assert.assertEquals("Fiery Confluence must ask for all three modes, got prompts: " + stub.modePrompts,
                3, stub.modePrompts.size());
        for (int i = 0; i < stub.modePrompts.size(); i++) {
            Assert.assertTrue("mode 2 must stay on the menu on prompt " + (i + 1)
                            + " (mayChooseSameModeMoreThanOnce), got: " + stub.modePrompts.get(i),
                    listsMode(stub.modePrompts.get(i), 2));
        }
        assertLife(playerA, 20);
        assertLife(playerB, 20 - 2 * 3);  // mode 2 chosen three times
    }

    /**
     * The exact shape: choose mode 2, then mode 1, then the only mode
     * left is 3. Core deliberately shows the choose dialog for a single
     * remaining option; the plugin must not auto-commit mode 3. Three prompts
     * must be asked, the third one listing mode 3.
     */
    @Test
    public void lastRemainingModeIsPromptedNotAutoCommitted() {
        setUpFieryConfluenceBoard();
        stub.setModeAnswers("2", "1", "3");

        execute();

        Assert.assertEquals("every mode (including the last remaining one) must come from a prompt, got prompts: "
                + stub.modePrompts, 3, stub.modePrompts.size());
        Assert.assertTrue("the third prompt must ask for the last remaining mode 3, got: "
                + stub.modePrompts.get(2), listsMode(stub.modePrompts.get(2), 3));

        assertLife(playerB, 20 - 2);                        // mode 2
        assertPermanentCount(playerA, "Bonesplitter", 0);   // mode 3 really resolved
    }

    // ── Unit-level contract (no game fixture) ────────────────────────────

    /** Modes shaped like Fiery Confluence: 3 printed modes, choose three, repeats allowed. */
    private static Modes fieryConfluenceModes() {
        Modes modes = new Modes();
        modes.setMinModes(3);
        modes.setMaxModes(3);
        modes.setMayChooseSameModeMoreThanOnce(true);
        modes.getMode().getEffects().add(new DestroyAllEffect(new FilterArtifactPermanent("creatures")));
        modes.addMode(new Mode(effectWithText("deals 2 damage to each opponent")));
        modes.addMode(new Mode(effectWithText("destroy target artifact")));
        modes.clearSelectedModes();  // Modes.choose() clears before its choice loop
        return modes;
    }

    private static Effect effectWithText(String text) {
        return new DestroyAllEffect(new FilterArtifactPermanent(text)) {
            @Override
            public String getText(Mode mode) {
                return text;
            }
        };
    }

    private static List<Mode> modesByCanonical(Modes modes, int... positions) {
        List<Mode> all = new ArrayList<>(modes.values());
        List<Mode> res = new ArrayList<>();
        for (int pos : positions) {
            res.add(all.get(pos - 1));
        }
        return res;
    }

    /**
     * The pre-fix filter withdrew an already-selected mode even when the card
     * allows repeats. After choosing mode 2, mode 2 must still be choosable.
     */
    @Test
    public void repeatableModeStaysOnTheMenuAfterSelection() {
        Modes modes = fieryConfluenceModes();
        Mode mode2 = modesByCanonical(modes, 2).get(0);
        modes.addSelectedMode(mode2.getId());

        List<Mode> available = modes.getAvailableModes(null, null);
        List<Mode> choosable = LLMPlayer.repeatableModeChoices(modes, available);

        Assert.assertTrue("a repeatable mode must survive the already-selected filter",
                choosable.contains(mode2));
        Assert.assertEquals("all three modes stay choosable while a repeat is legal",
                3, choosable.size());

        // And choosing it again really registers a second selection.
        modes.addSelectedMode(mode2.getId());
        Assert.assertEquals("mode 2 must be selectable twice", 2, modes.getSelectedStats(mode2.getId()));
    }

    /** A non-repeatable card keeps the old filter (no duplicate modes on the menu). */
    @Test
    public void nonRepeatableModeIsStillFiltered() {
        Modes modes = new Modes();
        modes.setMinModes(2);
        modes.setMaxModes(2);
        modes.getMode().getEffects().add(effectWithText("mode one"));
        modes.addMode(new Mode(effectWithText("mode two")));
        modes.clearSelectedModes();

        Mode mode1 = modesByCanonical(modes, 1).get(0);
        modes.addSelectedMode(mode1.getId());

        List<Mode> choosable = LLMPlayer.repeatableModeChoices(modes, new ArrayList<>(modes.values()));
        Assert.assertFalse("an already-selected non-repeatable mode must stay filtered",
                choosable.contains(mode1));
        Assert.assertEquals(1, choosable.size());
    }

    /**
     * The auto-return shortcut is reserved for TRUE single-mode abilities: a
     * modal ability must be prompted even when only one mode remains.
     */
    @Test
    public void onlySingleModeAbilitiesSkipThePrompt() {
        Modes single = new Modes();  // one printed mode, no choice to make
        single.clearSelectedModes();
        Assert.assertFalse("a single-mode ability needs no prompt",
                LLMPlayer.modeChoiceNeedsPrompt(single));

        Modes modal = fieryConfluenceModes();
        modal.addSelectedMode(modesByCanonical(modal, 2).get(0).getId());
        modal.addSelectedMode(modesByCanonical(modal, 1).get(0).getId());
        Assert.assertTrue("a modal ability must prompt even with one option left",
                LLMPlayer.modeChoiceNeedsPrompt(modal));
    }
}
