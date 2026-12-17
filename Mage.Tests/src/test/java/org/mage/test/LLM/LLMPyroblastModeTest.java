package org.mage.test.LLM;

import mage.abilities.SpellAbility;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.player.llm.LLMPlayer;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

/**
 * Pyroblast's second mode offered and rejected on the controller's own
 * turns.
 *
 * <p>The report: the action list offered
 * <pre>Cast: Pyroblast ({R}) — modal, modes: 1) Counter target spell if it's blue.
 * | 2) Destroy target permanent if it's blue.</pre>
 * on the seat's own turns 11, 13 and 15 with an empty stack and Kaito, Bane of
 * Nightmares (a blue planeswalker) on the other side, and every attempt was
 * rejected by the seat with the generic "was rejected by the game engine"
 * message and no {@code CHOOSE MODE} step
 * (turns 11, 13 and 15 of one reported game, and its server log).
 *
 * <p>Root cause (confirmed): {@code LLMPlayer.chooseAbilityForCast} filtered the
 * card's castable spell abilities with {@code a.getTargets().canChoose(...)},
 * and {@code AbilityImpl.getTargets()} returns only the CURRENT mode's targets —
 * the first printed mode for a fresh spell. Pyroblast's first mode counters a
 * spell (no legal target on an empty stack), so the only ability was dropped,
 * {@code chooseAbilityForCast} returned null and {@code PlayerImpl.playCard}
 * refused the cast before {@code CHOOSE MODE} was ever offered. The menu gate
 * ({@code hasLegalModalMode}) is mode-aware, which is why the entry was offered.
 *
 * <p>These tests pin the gate, not the card: the destroy mode's target must be
 * enough to make the card castable, and a modal spell whose every mode lacks a
 * legal target must still be refused (the Hydroblast shape). No live model
 * calls — the stub always passes priority.
 */
public class LLMPyroblastModeTest extends CardTestPlayerBaseLLM {

    /** The LLM seat's stub; created by the @Before game setup, so tests only flip its flag. */
    private static CastPyroblastClient activeCastClient = null;

    @org.junit.After
    public void resetStubChoice() {
        activeCastClient = null;
    }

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
            // One stub class for every test: the cast answer is opt-in per test
            // (the game is built in the base class's @Before, before the test
            // body runs, so the client cannot be chosen there).
            activeCastClient = new CastPyroblastClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(activeCastClient);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /**
     * Answers the numbered line that names Pyroblast on the action list and the
     * one that names Kaito on the target prompt; passes ("0") everywhere else.
     * Deterministic stand-in for the seat's decision, no network.
     */
    static class CastPyroblastClient extends mage.player.llm.LLMClient {
        /** Off by default: the class behaves as a pass-everything stub. */
        volatile boolean castEnabled = false;
        volatile boolean sawCastEntry = false;
        volatile boolean sawTargetPrompt = false;

        CastPyroblastClient(mage.player.llm.LLMConfig config) { super(config); }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            String prompt = fullPrompt == null ? "" : fullPrompt;
            if (castEnabled && prompt.contains("=== AVAILABLE ACTIONS ===")) {
                Integer index = numberedLineAfter(prompt, "=== AVAILABLE ACTIONS ===", "Cast: Pyroblast");
                if (index != null) {
                    sawCastEntry = true;
                    return new mage.player.llm.LLMResponse("stub", String.valueOf(index));
                }
            }
            if (castEnabled && prompt.contains("=== TARGET SELECTION ===")) {
                Integer index = numberedLineAfter(prompt, "Available targets:", "Kaito, Bane of Nightmares");
                if (index != null) {
                    sawTargetPrompt = true;
                    return new mage.player.llm.LLMResponse("stub", String.valueOf(index));
                }
            }
            return new mage.player.llm.LLMResponse("stub", "0");
        }

        /** The number of the first "N. ..." line after marker that contains needle. */
        private static Integer numberedLineAfter(String prompt, String marker, String needle) {
            int start = prompt.indexOf(marker);
            if (start < 0) return null;
            for (String line : prompt.substring(start + marker.length()).split("\n")) {
                String trimmed = line.trim();
                int dot = trimmed.indexOf(". ");
                if (dot <= 0) continue;
                String number = trimmed.substring(0, dot);
                if (!number.matches("\\d+")) continue;
                if (trimmed.contains(needle)) return Integer.parseInt(number);
            }
            return null;
        }
    }

    private static LLMPlayer llm(TestPlayer p) {
        return (LLMPlayer) p.getComputerPlayer();
    }

    private static Card cardInHand(Game game, LLMPlayer llmPlayer, String name) {
        for (Card card : game.getPlayer(llmPlayer.getId()).getHand().getCards(game)) {
            if (card.getName().equals(name)) {
                return card;
            }
        }
        return null;
    }

    /**
     * THE BUG: the stack is empty, so mode 1 ("counter target spell") has no
     * legal target, but mode 2 ("destroy target permanent") can take the blue
     * planeswalker. The cast gate must accept the card — otherwise the offered
     * entry is guaranteed to be rejected, which is what happened on turns 11,
     * 13 and 15 of the reproduced game.
     */
    @Test
    public void pyroblastIsCastableWhenOnlyTheSecondModeHasATarget() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.HAND, playerA, "Pyroblast", 1);
        // A blue planeswalker — mode 2's target, no spell on the stack for mode 1.
        addCard(Zone.BATTLEFIELD, playerB, "Kaito, Bane of Nightmares", 1);
        setStrictChooseMode(false);

        runCode("pyroblast second-mode castability", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Assert.assertTrue("test setup: mode 1 must have no legal target",
                            game.getStack().isEmpty());
                    LLMPlayer llmPlayer = llm(playerA);
                    Card pyroblast = cardInHand(game, llmPlayer, "Pyroblast");
                    Assert.assertNotNull("test setup: Pyroblast must be in the seat's hand", pyroblast);

                    SpellAbility cast = llmPlayer.chooseAbilityForCast(pyroblast, game, false);
                    Assert.assertNotNull("Pyroblast must be castable when its destroy mode can "
                                    + "target a permanent, even though its counter mode has no legal "
                                    + "target (turns 11/13/15 of the reproduced game: the offered "
                                    + "entry was rejected three times with no CHOOSE MODE step)",
                            cast);
                    Assert.assertEquals("the accepted cast must be the card's own spell ability",
                            "Pyroblast", cast.getCardName());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /**
     * NEGATIVE CONTROL: with no permanent and no spell anywhere, neither mode
     * can target anything, so the same gate must still refuse the card. This is
     * what keeps the fix from turning the target check off altogether (the
     * Hydroblast defect). Note that a bare
     * {@code TargetPermanent()} also accepts the caster's OWN permanents, so
     * "no mode can target" needs both battlefields empty — mode 2 is legal
     * whenever any permanent is in play, which is why that menu entry itself
     * was correct.
     */
    @Test
    public void pyroblastIsNotCastableWhenNoModeHasATarget() {
        addCard(Zone.HAND, playerA, "Pyroblast", 1);
        setStrictChooseMode(false);

        runCode("pyroblast no legal mode", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Assert.assertTrue("test setup: mode 1 must have no legal target",
                            game.getStack().isEmpty());
                    Assert.assertTrue("test setup: no permanent may be in play for either player",
                            game.getBattlefield().getAllPermanents().isEmpty());
                    LLMPlayer llmPlayer = llm(playerA);
                    Card pyroblast = cardInHand(game, llmPlayer, "Pyroblast");
                    Assert.assertNotNull("test setup: Pyroblast must be in the seat's hand", pyroblast);

                    Assert.assertNull("a modal spell with no legal mode must stay refused so it is "
                                    + "never offered and then rejected (Hydroblast)",
                            llmPlayer.chooseAbilityForCast(pyroblast, game, false));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /**
     * END TO END: with the gate fixed, the seat's chosen Pyroblast must actually
     * go through the whole cast path — the only legal mode is taken (no
     * CHOOSE MODE question, exactly as in the game), the target is chosen, and
     * the blue planeswalker dies. Before the fix the seat's action was rejected
     * on turns 11, 13 and 15 and the planeswalker survived all three.
     */
    @Test
    public void pyroblastSecondModeCastResolvesAndDestroysTheBluePlaneswalker() {
        Assert.assertNotNull("test setup: the LLM seat's stub must exist", activeCastClient);
        activeCastClient.castEnabled = true;
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.HAND, playerA, "Pyroblast", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Kaito, Bane of Nightmares", 1);
        setStrictChooseMode(false);

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Assert.assertNotNull("the casting stub must be the LLM seat's client", activeCastClient);
        Assert.assertTrue("the action list must offer the Pyroblast cast entry",
                activeCastClient.sawCastEntry);
        Assert.assertTrue("the cast must reach target selection instead of being rejected",
                activeCastClient.sawTargetPrompt);
        assertPermanentCount(playerB, "Kaito, Bane of Nightmares", 0);
        assertGraveyardCount(playerB, "Kaito, Bane of Nightmares", 1);
    }
}
