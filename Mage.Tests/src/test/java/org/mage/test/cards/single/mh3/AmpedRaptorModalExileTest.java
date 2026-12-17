package org.mage.test.cards.single.mh3;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import mage.counters.CounterType;
import mage.players.Player;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

/**
 * The reported Amped Raptor case: the Amped Raptor trigger exiled Pyroblast,
 * the seat answered the yes/no, and "no cast, no energy spent and no error"
 * followed.
 * <p>
 * Pyroblast is modal ("counter target spell if it's blue" / "destroy target
 * permanent if it's blue"). Its targets are deliberately unfiltered (the
 * project's ruling on the Hydroblast shape: the modes are legal whenever any
 * spell / any permanent exists; the effect fizzles on a non-blue target), so
 * with an empty stack and a permanent in play the destroy mode is legal and a
 * {@code yes} must produce a real cast.
 * <p>
 * This class pins the card path with a deterministic player. The seat path is
 * pinned by {@code org.mage.test.LLM.AmpedRaptorExileCastLLMTest}.
 */
public class AmpedRaptorModalExileTest extends CardTestPlayerBase {

    private static final String raptor = "Amped Raptor";

    private static void checkEnergyCount(String message, Player player, int expected) {
        Assert.assertEquals(message, expected, player.getCountersCount(CounterType.ENERGY));
    }

    /**
     * The reported case with a legal target: Amped Raptor exiles Pyroblast, the
     * player answers yes, the only legal mode (destroy target permanent) must be
     * cast, its energy cost (mana value 1) paid, and the blue permanent
     * destroyed.
     */
    @Test
    public void test_ExilesPyroblast_CastDestroyMode() {
        setStrictChooseMode(true);
        skipInitShuffling();

        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        addCard(Zone.HAND, playerA, raptor);
        addCard(Zone.LIBRARY, playerA, "Pyroblast");
        addCard(Zone.BATTLEFIELD, playerB, "Merfolk of the Pearl Trident"); // blue 1/1

        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, raptor);
        setChoice(playerA, true); // yes to "you may cast"
        setModeChoice(playerA, "2"); // printed mode 2: destroy target permanent (mode 1 has no spell to counter)
        addTarget(playerA, "Merfolk of the Pearl Trident");

        runCode("1 energy spent", 1, PhaseStep.BEGIN_COMBAT, playerA,
                (info, player, game) -> checkEnergyCount(info, player, 2 - 1));

        setStopAt(1, PhaseStep.POSTCOMBAT_MAIN);
        execute();

        assertGraveyardCount(playerB, "Merfolk of the Pearl Trident", 1);
        assertGraveyardCount(playerA, "Pyroblast", 1); // cast, so it left exile for the graveyard
        assertExileCount(playerA, 0);
    }
}
