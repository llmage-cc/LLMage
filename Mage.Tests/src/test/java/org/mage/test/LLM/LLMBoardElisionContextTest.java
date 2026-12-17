package org.mage.test.LLM;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import mage.player.llm.LLMGameSerializer;
import mage.player.llm.LLMPlayer;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Confirmed: a prompt must never point at state the
 * model cannot see.
 *
 * <p>Live defect: when the board cursor matched, {@code LLMGameSerializer.buildPrompt}
 * replaced the whole board with
 * {@code (Board unchanged since your last priority — see previous message for full
 * state.)} — 1,238 of 3,334 priority prompts (37%), longest consecutive run 25.
 * That "previous message" is never in context: {@code LLMClient.chatConversation}
 * stores the compact {@code hand:[…] board:N} summary as the history user turn
 * (and stores nothing at all for an empty answer), so the referenced full render
 * does not exist. Measured in-channel: "But I don't have a previous full state in
 * this conversation."
 *
 * <p>Fix pinned here: the full board (players, floating mana, stack, hand,
 * battlefield by name) is rendered on EVERY prompt, even when the cursor matches,
 * and no prompt contains the unanswerable pointer.
 */
public class LLMBoardElisionContextTest extends CardTestPlayerBaseLLM {

    /** Build the prompt exactly as the priority path does, with a MATCHING cursor. */
    private String promptWithMatchingBoardCursor() {
        LLMPlayer llm = (LLMPlayer) playerA.getComputerPlayer();
        long cursor = LLMGameSerializer.computeBoardHash(currentGame, playerA.getId());
        Assert.assertNotEquals("the board cursor must be live for the elision case to be exercised",
                0L, cursor);
        List<String> actions = Arrays.asList("Play land: Forest", "Cast: Silvercoat Lion ({1}{W})");
        Map<String, UUID> landIdMap = new HashMap<>();
        return LLMGameSerializer.buildPrompt(currentGame, playerA.getId(), llm.getLLMConfig(),
                new ArrayList<>(), 0, actions, cursor, landIdMap);
    }

    /**
     * The regression: an unchanged board (cursor == current hash) used to render
     * only the stack plus a pointer to a message that is not in the model's
     * context. The prompt must be SELF-CONTAINED instead.
     */
    @Test
    public void unchangedBoardIsRenderedInFull() {
        // Passive fixture: permanents only, no castable spell in hand, so every
        // priority window auto-passes without a provider call (same shape as
        // LLMBoardHashTest).
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 3);
        addCard(Zone.BATTLEFIELD, playerA, "Silvercoat Lion", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Mountain", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        String prompt = promptWithMatchingBoardCursor();

        Assert.assertFalse("a prompt must never point at a previous message: got\n" + prompt,
                prompt.contains("see previous message"));
        Assert.assertFalse("and must not claim the board is unchanged while omitting it: got\n" + prompt,
                prompt.contains("(Board unchanged"));

        Assert.assertTrue("--- Players --- block missing:\n" + prompt,
                prompt.contains("--- Players ---"));
        Assert.assertTrue("--- Floating Mana --- block missing:\n" + prompt,
                prompt.contains("--- Floating Mana ---"));
        Assert.assertTrue("--- Stack --- block missing:\n" + prompt,
                prompt.contains("--- Stack ---"));
        Assert.assertTrue("--- Your Hand --- block missing:\n" + prompt,
                prompt.contains("--- Your Hand ---"));
        Assert.assertTrue("--- Your Battlefield --- block missing:\n" + prompt,
                prompt.contains("--- Your Battlefield ---"));
        Assert.assertTrue("the seat's own permanent must be named:\n" + prompt,
                prompt.contains("Silvercoat Lion"));
        Assert.assertTrue("the opponent's permanent must be named:\n" + prompt,
                prompt.contains("Mountain"));
        Assert.assertTrue("the numbered action list is still printed:\n" + prompt,
                prompt.contains("=== AVAILABLE ACTIONS ==="));
    }

    /**
     * The second build over an unchanged board is precisely the case that used to
     * elide; it must carry the same full state as the first.
     */
    @Test
    public void consecutivePromptsOverAnUnchangedBoardAreBothSelfContained() {
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 3);
        addCard(Zone.BATTLEFIELD, playerA, "Silvercoat Lion", 1);
        addCard(Zone.BATTLEFIELD, playerB, "Mountain", 1);

        setStrictChooseMode(false);
        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        String first = promptWithMatchingBoardCursor();
        String second = promptWithMatchingBoardCursor();

        Assert.assertFalse("first prompt must not elide", first.contains("(Board unchanged"));
        Assert.assertFalse("second prompt must not elide either", second.contains("(Board unchanged"));
        Assert.assertTrue("the unchanged-board prompt still names the board:\n" + second,
                second.contains("Silvercoat Lion") && second.contains("--- Your Battlefield ---"));
        Assert.assertTrue("and still lists the hand section:\n" + second,
                second.contains("--- Your Hand ---"));
    }
}
