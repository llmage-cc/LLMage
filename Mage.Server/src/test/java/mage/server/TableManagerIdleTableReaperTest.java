package mage.server;

import mage.constants.TableState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static mage.constants.TableState.CONSTRUCTING;
import static mage.constants.TableState.DRAFTING;
import static mage.constants.TableState.DUELING;
import static mage.constants.TableState.FINISHED;
import static mage.constants.TableState.READY_TO_START;
import static mage.constants.TableState.SIDEBOARDING;
import static mage.constants.TableState.STARTING;
import static mage.constants.TableState.WAITING;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the idle-table reaper rule (settled contract): the server removes a
 * table only when ALL of these hold - it has been waiting at least 24 hours, nobody has
 * ever joined it, and it is in the waiting or ready-to-start state. A joined player, a
 * running game, an attached tournament or an unknown creation time always keeps it.
 *
 * <p>The rule is a pure function on purpose: the sweep itself only reads the table's
 * live state (create time, state, whether any join ever happened), so the decision can
 * be pinned here without starting a server or a manager factory.</p>
 */
class TableManagerIdleTableReaperTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);
    private static final long DAY = TimeUnit.DAYS.toMillis(1);

    @Test
    @DisplayName("a never-joined waiting table is removed once it is 24 hours old")
    void removesWaitingTableAtTheTwentyFourHourBoundary() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, NOW - DAY, NOW))
                .as("exactly 24 hours is old enough")
                .isTrue();
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, NOW - DAY - HOUR, NOW))
                .as("25 hours is old enough")
                .isTrue();
    }

    @Test
    @DisplayName("a waiting table younger than 24 hours is kept")
    void keepsWaitingTableYoungerThanTwentyFourHours() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, NOW - DAY + 1, NOW))
                .as("one millisecond short of 24 hours")
                .isFalse();
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, NOW, NOW))
                .as("brand new table")
                .isFalse();
    }

    @Test
    @DisplayName("a table whose age cannot be determined is left alone")
    void keepsTableWithUnknownCreationTime() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, null, NOW)).isFalse();
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(READY_TO_START, false, false, null, NOW)).isFalse();
    }

    @Test
    @DisplayName("a table anybody has ever joined is kept, even long past 24 hours")
    void keepsTableAnybodyEverJoined() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, true, NOW - 2 * DAY, NOW))
                .as("joined player left again - the table is waiting and empty, but it was joined")
                .isFalse();
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(READY_TO_START, false, true, NOW - 2 * DAY, NOW))
                .isFalse();
    }

    @Test
    @DisplayName("a never-joined ready-to-start table is removed after 24 hours")
    void removesNeverJoinedReadyToStartTable() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(READY_TO_START, false, false, NOW - DAY, NOW))
                .isTrue();
    }

    @Test
    @DisplayName("a table that is starting, drafting, playing or finished is never removed")
    void keepsTablesThatLeftTheWaitingStates() {
        for (TableState state : new TableState[]{STARTING, DRAFTING, CONSTRUCTING, DUELING, SIDEBOARDING, FINISHED}) {
            assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(state, false, false, NOW - 2 * DAY, NOW))
                    .as("state " + state)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("a tournament table is kept even when nobody joined it")
    void keepsTournamentTable() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, true, false, NOW - 2 * DAY, NOW))
                .isFalse();
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(READY_TO_START, true, false, NOW - 2 * DAY, NOW))
                .isFalse();
    }

    @Test
    @DisplayName("a creation time in the future (clock went backwards) is kept")
    void keepsTableFromTheFuture() {
        assertThat(TableManagerImpl.shouldRemoveNeverJoinedTable(WAITING, false, false, NOW + DAY, NOW)).isFalse();
    }
}
