package org.mage.test.game;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import mage.game.GameState;
import mage.game.events.Listener;
import mage.game.events.TableEvent;
import mage.game.permanent.Battlefield;
import mage.game.permanent.Permanent;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Regression tests for the board-freshness seam: a battlefield change must
 * reach the clients before the next priority window.
 * <p>
 * A permanent entering/leaving the battlefield must push a table UPDATE before the next
 * priority window instead of waiting for the next turn start, stack resolution, undo or
 * rollback. The push is driven by {@link Battlefield#getChangeEpoch()}: a runtime counter that
 * must count real permanent entries/leaves only, must not be part of game-state copies and must
 * survive a state restore.
 */
public class BoardUpdateOnBattlefieldChangeTest extends CardTestPlayerBase {

    /**
     * The epoch must count battlefield membership changes only: a permanent put on the
     * battlefield counts, re-putting the same id does not, and neither does removing an id that
     * is not there.
     */
    @Test
    public void test_changeEpochCountsPermanentEntriesAndLeavesOnly() {
        addCard(Zone.BATTLEFIELD, playerA, "Grizzly Bears", 1);
        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Battlefield live = currentGame.getBattlefield();
        Assert.assertTrue("setup permanents must have bumped the epoch, was " + live.getChangeEpoch(),
                live.getChangeEpoch() > 0);
        Permanent bear = live.getAllPermanents().iterator().next();

        Battlefield probe = new Battlefield();
        Assert.assertEquals(0, probe.getChangeEpoch());

        probe.addPermanent(bear);
        Assert.assertEquals("a permanent entering must bump the epoch", 1, probe.getChangeEpoch());

        probe.addPermanent(bear);
        Assert.assertEquals("re-putting the same id is not a battlefield change", 1, probe.getChangeEpoch());

        probe.removePermanent(bear.getId());
        Assert.assertEquals("a permanent leaving must bump the epoch", 2, probe.getChangeEpoch());

        probe.removePermanent(bear.getId());
        Assert.assertEquals("removing an absent id is not a battlefield change", 2, probe.getChangeEpoch());
    }

    /**
     * The counter is runtime bookkeeping, not game state: snapshots (undo/rollback saves) must not
     * carry it, but restoring a snapshot must not rewind the live counter either — otherwise the
     * next board update would be treated as already delivered and suppressed.
     */
    @Test
    public void test_changeEpochIsRuntimeDataAndSurvivesRestore() {
        addCard(Zone.BATTLEFIELD, playerA, "Grizzly Bears", 1);
        setStopAt(1, PhaseStep.END_TURN);
        execute();

        Battlefield live = currentGame.getBattlefield();
        int liveEpoch = live.getChangeEpoch();
        Assert.assertTrue("setup permanents must have bumped the epoch, was " + liveEpoch, liveEpoch > 0);

        // GameState.copy -> Battlefield.copy must not carry the runtime counter
        Assert.assertEquals("Battlefield.copy must not copy the change epoch",
                0, live.copy().getChangeEpoch());
        Assert.assertEquals("GameState.copy must not copy the change epoch",
                0, currentGame.getState().copy().getBattlefield().getChangeEpoch());

        // restore swaps the battlefield object for a saved copy; the live counter must be kept
        GameState snapshot = currentGame.getState().copy();
        currentGame.getState().restore(snapshot, false);
        Assert.assertEquals("restore must not rewind the battlefield change epoch",
                liveEpoch, currentGame.getBattlefield().getChangeEpoch());
    }

    /**
     * End-to-end leg that the harness can run: a land play changes the battlefield; the table
     * UPDATE carrying it must arrive before the player's next priority action (here a runCode
     * probe), not at the next turn start or stack resolution.
     */
    @Test
    public void test_boardUpdatePushedBeforeNextPriorityWindow() {
        addCard(Zone.HAND, playerA, "Forest", 1);

        AtomicInteger updates = new AtomicInteger();
        runCode("listen for table UPDATE", 1, PhaseStep.UPKEEP, playerA, (info, player, game) ->
                game.addTableEventListener((Listener<TableEvent>) event -> {
                    if (event.getEventType() == TableEvent.EventType.UPDATE) {
                        updates.incrementAndGet();
                    }
                }));

        AtomicInteger updatesBeforePlay = new AtomicInteger();
        AtomicInteger epochBeforePlay = new AtomicInteger();
        runCode("remember state before the land play", 1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, player, game) -> {
            updatesBeforePlay.set(updates.get());
            epochBeforePlay.set(game.getBattlefield().getChangeEpoch());
        });

        playLand(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Forest");

        runCode("land must be pushed before the next priority", 1, PhaseStep.PRECOMBAT_MAIN, playerA, (info, player, game) -> {
            Assert.assertEquals("playing a land must bump the battlefield change epoch",
                    epochBeforePlay.get() + 1, game.getBattlefield().getChangeEpoch());
            Assert.assertEquals("a battlefield change must push a table UPDATE before the next priority window",
                    updatesBeforePlay.get() + 1, updates.get());
        });

        setStrictChooseMode(true);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();
    }
}
