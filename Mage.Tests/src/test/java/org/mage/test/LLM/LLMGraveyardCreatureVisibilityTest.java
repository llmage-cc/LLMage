package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMGameSerializer;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The prompt used to truncate BOTH graveyards to a fixed five-name window, so
 * the cards a graveyard interaction can target — creature cards for Persist,
 * Unearth, Regrowth/Emeria recursion, and similar effects — could be invisible.
 *
 * <p>The contract pinned here: every CREATURE card in a graveyard is listed by
 * name (own and opponent), and the non-creature tail stays capped but is
 * COUNTED explicitly — never a bare ellipsis.
 *
 * <p>No live model calls: buildPrompt is driven directly via reflection (the
 * established LLMCardTextOnceTest pattern) and the stub answers "0" to every
 * prompt that does occur.
 */
public class LLMGraveyardCreatureVisibilityTest extends CardTestPlayerBaseLLM {

    @BeforeClass
    public static void checkLLMAvailable() {
        org.junit.Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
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
            // Stub AFTER reconnect (reconnect replaces the client wholesale).
            llmPlayer.injectTestClient(new PassClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /** Answers "0" (pass priority) to everything — no network. */
    static class PassClient extends mage.player.llm.LLMClient {
        PassClient(LLMConfig config) { super(config); }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            return new mage.player.llm.LLMResponse("stub", "0");
        }

        @Override
        public mage.player.llm.LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                                     String promptType, Integer turn, String phaseStep,
                                                                     String effortOverride, String stopSequence) {
            return new mage.player.llm.LLMResponse("stub", "0");
        }
    }

    private static String buildPriorityPrompt(TestPlayer viewingPlayer) throws Exception {
        Method m = LLMGameSerializer.class.getDeclaredMethod(
                "buildPrompt",
                mage.game.Game.class, UUID.class, LLMConfig.class,
                List.class, int.class, List.class, long.class, Map.class);
        m.setAccessible(true);
        return (String) m.invoke(null,
                currentGame, viewingPlayer.getId(),
                new LLMConfig(),
                new ArrayList<String>(),   // selfLog
                0,                          // lastShownLogSize
                new ArrayList<String>(),    // actionDescriptions
                0L,                         // boardCursor (0 = force full render)
                new HashMap<String, UUID>()); // landIdMap
    }

    private static String buildPriorityPromptUnchecked(TestPlayer viewingPlayer) {
        try {
            return buildPriorityPrompt(viewingPlayer);
        } catch (Exception e) {
            throw new RuntimeException("buildPrompt reflection call failed", e);
        }
    }

    /** The "--- Players ---" block only (it holds both graveyard lines). */
    private static String playersSection(String prompt) {
        int start = prompt.indexOf("--- Players ---");
        Assert.assertTrue("prompt should contain the players block, got:\n" + prompt, start >= 0);
        int end = prompt.indexOf("--- Floating Mana ---", start);
        return end > start ? prompt.substring(start, end) : prompt.substring(start);
    }

    /** The graveyard line of the "NAME (YOU)" / "NAME" block for one seat. */
    private static String graveyardLine(String playersBlock, String seatName) {
        int idx = playersBlock.indexOf("  " + seatName);
        Assert.assertTrue("players block should mention seat " + seatName + ", got:\n" + playersBlock,
                idx >= 0);
        int gy = playersBlock.indexOf("Graveyard:", idx);
        Assert.assertTrue("seat " + seatName + " should have a graveyard line, got:\n" + playersBlock,
                gy >= 0);
        int eol = playersBlock.indexOf("\n", gy);
        return eol > gy ? playersBlock.substring(gy, eol) : playersBlock.substring(gy);
    }

    // ── own graveyard: every creature is named ─────────────────────────────

    /**
     * Six creatures in the owner's graveyard: the old five-name window dropped
     * the sixth no matter what order the zone iterates in, so any of the six
     * could be an unreachable Persist/Unearth/recursion target.
     */
    @Test
    public void ownGraveyardListsEveryCreatureCard() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.GRAVEYARD, playerA, "Silvercoat Lion", 1);
        addCard(Zone.GRAVEYARD, playerA, "Grizzly Bears", 1);
        addCard(Zone.GRAVEYARD, playerA, "Hill Giant", 1);
        addCard(Zone.GRAVEYARD, playerA, "Savannah Lions", 1);
        addCard(Zone.GRAVEYARD, playerA, "Elite Vanguard", 1);
        addCard(Zone.GRAVEYARD, playerA, "Gray Ogre", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        String block = playersSection(buildPriorityPromptUnchecked(playerA));
        String gy = graveyardLine(block, "PlayerA");
        for (String creature : new String[]{"Silvercoat Lion", "Grizzly Bears", "Hill Giant",
                "Savannah Lions", "Elite Vanguard", "Gray Ogre"}) {
            Assert.assertTrue("own graveyard line must name creature '" + creature
                    + "' (a legal graveyard-interaction target), got: " + gy, gy.contains(creature));
        }
        Assert.assertTrue("own graveyard line must still carry the total count, got: " + gy,
                gy.contains("6 cards"));
    }

    // ── opponent graveyard: same rule ──────────────────────────────────────

    /**
     * The opponent-graveyard formatter is a separate code path (formatPlayer is
     * rendered for both seats) and truncated identically; a Reanimate/Unearth
     * decision is made against the OPPONENT's graveyard too.
     */
    @Test
    public void opponentGraveyardListsEveryCreatureCard() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.GRAVEYARD, playerB, "Silvercoat Lion", 1);
        addCard(Zone.GRAVEYARD, playerB, "Grizzly Bears", 1);
        addCard(Zone.GRAVEYARD, playerB, "Hill Giant", 1);
        addCard(Zone.GRAVEYARD, playerB, "Savannah Lions", 1);
        addCard(Zone.GRAVEYARD, playerB, "Elite Vanguard", 1);
        addCard(Zone.GRAVEYARD, playerB, "Gray Ogre", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        String block = playersSection(buildPriorityPromptUnchecked(playerA));
        String gy = graveyardLine(block, "PlayerB");
        for (String creature : new String[]{"Silvercoat Lion", "Grizzly Bears", "Hill Giant",
                "Savannah Lions", "Elite Vanguard", "Gray Ogre"}) {
            Assert.assertTrue("opponent graveyard line must name creature '" + creature
                    + "', got: " + gy, gy.contains(creature));
        }
    }

    // ── non-creature tail stays bounded, but is counted, never "..." ───────

    /**
     * A wide mixed graveyard: non-creature cards stay capped (prompt budget)
     * but the dropped tail is COUNTED, so the model knows the list is
     * incomplete for non-creatures and complete for creatures.
     */
    @Test
    public void nonCreatureOverflowIsCountedNotSilentlyElided() {
        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 1);
        addCard(Zone.GRAVEYARD, playerA, "Lightning Bolt", 1);
        addCard(Zone.GRAVEYARD, playerA, "Shock", 1);
        addCard(Zone.GRAVEYARD, playerA, "Duress", 1);
        addCard(Zone.GRAVEYARD, playerA, "Counterspell", 1);
        addCard(Zone.GRAVEYARD, playerA, "Dark Ritual", 1);
        addCard(Zone.GRAVEYARD, playerA, "Ponder", 1);
        addCard(Zone.GRAVEYARD, playerA, "Preordain", 1);
        addCard(Zone.GRAVEYARD, playerA, "Gitaxian Probe", 1);
        addCard(Zone.GRAVEYARD, playerA, "Silvercoat Lion", 1);
        addCard(Zone.GRAVEYARD, playerA, "Grizzly Bears", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        String gy = graveyardLine(playersSection(buildPriorityPromptUnchecked(playerA)), "PlayerA");
        Assert.assertTrue("creature at the END of a wide graveyard must still be named, got: " + gy,
                gy.contains("Silvercoat Lion") && gy.contains("Grizzly Bears"));
        Assert.assertTrue("dropped non-creature cards must be counted explicitly"
                        + " (no bare ', ...'), got: " + gy,
                gy.contains("more non-creature"));
    }
}
