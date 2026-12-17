package mage.server;

import mage.MageException;
import mage.cards.decks.DeckCardLists;
import mage.constants.TableState;
import mage.game.Game;
import mage.game.GameException;
import mage.game.Table;
import mage.game.draft.Draft;
import mage.game.match.Match;
import mage.game.match.MatchOptions;
import mage.game.tournament.Tournament;
import mage.game.tournament.TournamentOptions;
import mage.game.tournament.TournamentPlayer;
import mage.players.PlayerType;
import mage.server.game.GameController;
import mage.server.managers.ManagerFactory;
import mage.server.managers.TableManager;
import org.apache.log4j.Logger;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * @author BetaSteward_at_googlemail.com
 */
public class TableManagerImpl implements TableManager {

    /**
     * How long a table that nobody has ever joined may sit in WAITING before the health
     * check removes it (settled contract).
     */
    static final long NEVER_JOINED_TABLE_MAX_AGE_MS = 24L * 60 * 60 * 1000; // 24 hours

    private final ManagerFactory managerFactory;
    private final Logger logger = Logger.getLogger(TableManagerImpl.class);
    private final DateFormat formatter = new SimpleDateFormat("HH:mm:ss");

    private final ConcurrentHashMap<UUID, TableController> controllers = new ConcurrentHashMap<>();
    private final ReadWriteLock controllersLock = new ReentrantReadWriteLock();

    private final ConcurrentHashMap<UUID, Table> tables = new ConcurrentHashMap<>();
    private final ReadWriteLock tablesLock = new ReentrantReadWriteLock();

    public TableManagerImpl(ManagerFactory managerFactory) {
        this.managerFactory = managerFactory;
    }

    public void init() {
    }

    @Override
    public Table createTable(UUID roomId, UUID userId, MatchOptions options) {
        TableController tableController = new TableController(managerFactory, roomId, userId, options);
        putControllers(tableController.getTable().getId(), tableController);
        putTables(tableController.getTable().getId(), tableController.getTable());
        return tableController.getTable();
    }

    @Override
    public Table createTable(UUID roomId, MatchOptions options) {
        TableController tableController = new TableController(managerFactory, roomId, null, options);
        putControllers(tableController.getTable().getId(), tableController);
        putTables(tableController.getTable().getId(), tableController.getTable());
        return tableController.getTable();
    }

    @Override
    public Table createTournamentMatchTable(UUID roomId, UUID llmSeatOwnerUserId, MatchOptions options) {
        // userId stays null: a sub-table has no owner for permissions/teardown. The
        // tournament creator rides along as the LLM-seat owner only (client-key routing).
        TableController tableController = new TableController(managerFactory, roomId, null, llmSeatOwnerUserId, options);
        putControllers(tableController.getTable().getId(), tableController);
        putTables(tableController.getTable().getId(), tableController.getTable());
        return tableController.getTable();
    }

    @Override
    public Table createTournamentTable(UUID roomId, UUID userId, TournamentOptions options) {
        TableController tableController = new TableController(managerFactory, roomId, userId, options);
        putControllers(tableController.getTable().getId(), tableController);
        putTables(tableController.getTable().getId(), tableController.getTable());
        return tableController.getTable();
    }

    private void putTables(UUID tableId, Table table) {
        final Lock w = tablesLock.writeLock();
        w.lock();
        try {
            tables.put(tableId, table);
        } finally {
            w.unlock();
        }
    }

    private void putControllers(UUID controllerId, TableController tableController) {
        final Lock w = controllersLock.writeLock();
        w.lock();
        try {
            controllers.put(controllerId, tableController);
        } finally {
            w.unlock();
        }
    }

    @Override
    public Table getTable(UUID tableId) {
        return tables.get(tableId);
    }

    @Override
    public Optional<Match> getMatch(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            return Optional.of(controllers.get(tableId).getMatch());
        }
        return Optional.empty();
    }

    @Override
    public Collection<Table> getTables() {
        Collection<Table> newTables = new ArrayList<>();
        final Lock r = tablesLock.readLock();
        r.lock();
        try {
            newTables.addAll(tables.values());
        } finally {
            r.unlock();
        }
        return newTables;
    }

    @Override
    public Collection<TableController> getControllers() {
        Collection<TableController> newControllers = new ArrayList<>();
        final Lock r = controllersLock.readLock();
        r.lock();
        try {
            newControllers.addAll(controllers.values());
        } finally {
            r.unlock();
        }
        return newControllers;
    }

    @Override
    public Optional<TableController> getController(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            return Optional.of(controllers.get(tableId));
        }
        return Optional.empty();
    }

    @Override
    public boolean joinTable(UUID userId, UUID tableId, String name, PlayerType playerType, int skill, DeckCardLists deckList, String password) throws MageException {
        if (controllers.containsKey(tableId)) {
            return controllers.get(tableId).joinTable(userId, name, playerType, skill, deckList, password);
        }
        return false;
    }

    @Override
    public boolean joinTournament(UUID userId, UUID tableId, String name, PlayerType playerType, int skill, DeckCardLists deckList, String password) throws GameException {
        if (controllers.containsKey(tableId)) {
            return controllers.get(tableId).joinTournament(userId, name, playerType, skill, deckList, password);
        }
        return false;
    }

    @Override
    public boolean submitDeck(UUID userId, UUID tableId, DeckCardLists deckList) throws MageException {
        if (controllers.containsKey(tableId)) {
            return controllers.get(tableId).submitDeck(userId, deckList);
        }
        managerFactory.userManager().getUser(userId).ifPresent(user -> {
            user.removeSideboarding(tableId);
            user.showUserMessage("Submit deck", "Table no longer active");

        });
        // return true so the panel closes
        return true;
    }

    @Override
    public void updateDeck(UUID userId, UUID tableId, DeckCardLists deckList) throws MageException {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).updateDeck(userId, deckList);
        }
    }

    // removeUserFromAllTablesAndChat user from all tournament sub tables
    @Override
    public void userQuitTournamentSubTables(UUID userId) {
        for (TableController controller : getControllers()) {
            if (controller.getTable() != null) {
                if (controller.getTable().isTournamentSubTable()) {
                    controller.leaveTable(userId);
                }
            } else {
                logger.error("TableManagerImpl.userQuitTournamentSubTables table == null - userId " + userId);
            }
        }
    }

    // removeUserFromAllTablesAndChat user from all sub tables of a tournament
    @Override
    public void userQuitTournamentSubTables(UUID tournamentId, UUID userId) {
        for (TableController controller : getControllers()) {
            if (controller.getTable().isTournamentSubTable() && controller.getTable().getTournament().getId().equals(tournamentId)) {
                if (controller.hasPlayer(userId)) {
                    controller.leaveTable(userId);
                }
            }
        }
    }

    /**
     * UUID-only on purpose. This predicate also gates {@link #swapSeats} and the client-visible
     * {@code tableIsOwner} RPC (which drives the Start / Move-seats controls), so widening it
     * would hand a reconnected creator seat and start control as well. The deletion rule that
     * additionally accepts the creator account NAME lives in {@link #canRemoveTable(UUID, UUID)}.
     */
    @Override
    public boolean isTableOwner(UUID tableId, UUID userId) {
        if (controllers.containsKey(tableId)) {
            return controllers.get(tableId).isOwner(userId);
        }
        return false;
    }

    @Override
    public boolean removeTable(UUID userId, UUID tableId) {
        if (canRemoveTable(tableId, userId) || managerFactory.userManager().isAdmin(userId)) {
            logger.debug("Table remove request - userId: " + userId + " tableId: " + tableId);
            TableController tableController = controllers.get(tableId);
            if (tableController != null) {
                tableController.leaveTableAll();
                managerFactory.chatManager().destroyChatSession(tableController.getChatId());
                removeTable(tableId);
            }
            return true;
        }
        return false;
    }

    /**
     * May this user DELETE this table?
     *
     * <p>Two ways to own it for deletion only: the creator's own session user id (the unchanged
     * {@link #isTableOwner} rule), or - when a reconnect minted a NEW user id for the same
     * account - the account name the table was created under
     * ({@link Table#getControllerName()}), which is exactly what the lobby's can-remove hint
     * already compares.
     *
     * <p>Deliberately NOT {@link #isTableOwner}: see that method for why this must stay out of it.
     * Account names are unique on the server ({@code UserManagerImpl.createUser} refuses a
     * duplicate), so the name leg can only ever identify the account that created the table.
     */
    private boolean canRemoveTable(UUID tableId, UUID userId) {
        TableController controller = controllers.get(tableId);
        if (controller == null) {
            return false;
        }
        UUID creatorUserId = controller.getCreatorUserId();
        if (userId == null || creatorUserId == null || userId.equals(creatorUserId)) {
            // No name can decide these: no session user at all, a creatorless table (a
            // sub-table's "System" display name is not an account), or the creator's own
            // session. Answer without touching the user manager.
            return canRemoveTable(creatorUserId, null, userId, null);
        }
        // Only the account name can still save this request (a reconnect minted a new user id),
        // so pay for the lookup only here. An unknown user answers empty -> no name -> no match.
        // A lookup that THROWS is not swallowed: the request fails loudly instead of quietly
        // denying the delete.
        String requesterName = managerFactory.userManager().getUser(userId)
                .map(User::getName)
                .orElse(null);
        Table table = controller.getTable();
        return canRemoveTable(creatorUserId, table == null ? null : table.getControllerName(),
                userId, requesterName);
    }

    /**
     * The pure form of {@link #canRemoveTable(UUID, UUID)}: no manager lookup, so the exact rule
     * the deletion path applies is testable on its own.
     *
     * <p>Fail-fast rules: a null requesting user id never matches; a table with no creator user
     * (tournament sub-table, anonymous table) has no ACCOUNT behind its display name - "System"
     * must never authorize a delete - so the name leg needs a real creator id; a null or blank
     * name on either side never matches.
     */
    static boolean canRemoveTable(UUID creatorUserId, String creatorName, UUID userId, String requesterName) {
        if (userId == null) {
            return false;
        }
        if (userId.equals(creatorUserId)) {
            return true; // the creator's own session, unchanged
        }
        if (creatorUserId == null) {
            return false; // ownerless table: a display name is not an account
        }
        if (isBlank(creatorName) || isBlank(requesterName)) {
            return false;
        }
        return creatorName.equals(requesterName);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    @Override
    public void leaveTable(UUID userId, UUID tableId) {
        TableController tableController = controllers.get(tableId);
        if (tableController != null) {
            tableController.leaveTable(userId);
        }
    }

    @Override
    public Optional<UUID> getChatId(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            return Optional.of(controllers.get(tableId).getChatId());
        }
        return Optional.empty();
    }

    /**
     * Starts the Match from a non tournament table
     *
     * @param userId  table owner
     * @param roomId
     * @param tableId
     */
    @Override
    public void startMatch(UUID userId, UUID roomId, UUID tableId) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).startMatch(userId);
            // chat of start dialog can be killed
            managerFactory.chatManager().destroyChatSession(controllers.get(tableId).getChatId());
        }
    }

    /**
     * Used from tournament to start the sub matches from tournament
     *
     * @param roomId
     * @param tableId
     */
    @Override
    public void startTournamentSubMatch(UUID roomId, UUID tableId) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).startMatch();
        }
    }

    @Override
    public void startTournament(UUID userId, UUID roomId, UUID tableId) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).startTournament(userId);
            managerFactory.chatManager().destroyChatSession(controllers.get(tableId).getChatId());
        }
    }

    @Override
    public void startDraft(UUID tableId, Draft draft) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).startDraft(draft);
        }
    }

    @Override
    public boolean watchTable(UUID userId, UUID tableId) {
        if (controllers.containsKey(tableId)) {
            return controllers.get(tableId).watchTable(userId);
        }
        return false;
    }

    @Override
    public void endGame(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            if (controllers.get(tableId).endGameAndStartNextGame()) {
                removeTable(tableId);
            }
        }
    }

    @Override
    public void endDraft(UUID tableId, Draft draft) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).endDraft(draft);
        }
    }

    @Override
    public void endTournament(UUID tableId, Tournament tournament) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).endTournament(tournament);
        }
    }

    @Override
    public void swapSeats(UUID tableId, UUID userId, int seatNum1, int seatNum2) {
        if (controllers.containsKey(tableId) && isTableOwner(tableId, userId)) {
            controllers.get(tableId).swapSeats(seatNum1, seatNum2);
        }
    }

    @Override
    public void construct(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).construct();
        }
    }

    @Override
    public void initTournament(UUID tableId) {
        if (controllers.containsKey(tableId)) {
            controllers.get(tableId).initTournament();
        }
    }

    @Override
    public void addPlayer(UUID userId, UUID tableId, TournamentPlayer player) throws GameException {
        if (controllers.containsKey(tableId)) {
            // For LLM players, create a fresh copy so conversation history from
            // previous rounds doesn't carry over and cause stale context issues.
            mage.players.Player p = player.getPlayer();
            p = LLMPlayerHelper.copyIfNeeded(p);
            // Copy the deck so sideboarding in this sub-table doesn't modify the
            // TournamentPlayer's original deck (needed for round 2+ to start fresh).
            mage.cards.decks.Deck deckCopy = player.getDeck() != null ? player.getDeck().copy() : null;
            controllers.get(tableId).addPlayer(userId, p, player.getPlayerType(), deckCopy);
        }
    }

    @Override
    public void removeTable(UUID tableId) {
        TableController tableController = controllers.get(tableId);
        if (tableController != null) {
            Lock w = controllersLock.writeLock();
            w.lock();
            try {
                controllers.remove(tableId);
            } finally {
                w.unlock();
            }
            tableController.cleanUp();  // deletes the table chat and references to users

            Table table = tables.get(tableId);
            w = tablesLock.writeLock();
            w.lock();
            try {
                tables.remove(tableId);
            } finally {
                w.unlock();
            }

            Match match = table.getMatch();
            Game game = null;
            if (match != null) {
                game = match.getGame();
                if (game != null && !game.hasEnded()) {
                    game.end();
                }
            }

            // If table is not finished, the table has to be removed completly because it's not a normal state (if finished it will be removed in GamesRoomImpl.Update())
            if (table.getState() != TableState.FINISHED) {
                if (game != null) {
                    managerFactory.gameManager().removeGame(game.getId());
                    // something goes wrong, so don't add it to ended stats
                }
                managerFactory.gamesRoomManager().removeTable(tableId);
            }

        }
    }

    @Override
    public void debugServerState() {
        logger.debug("--- Server state ----------------------------------------------");
        Collection<User> users = managerFactory.userManager().getUsers();
        logger.debug("--------User: " + users.size() + " [userId | since | lock | name -----------------------");
        for (User user : users) {
            Optional<Session> session = managerFactory.sessionManager().getSession(user.getSessionId());
            String sessionState = "N";
            if (session.isPresent()) {
                if (session.get().isLocked()) {
                    sessionState = "L";
                } else {
                    sessionState = "+";
                }
            }
            logger.debug(user.getId()
                    + " | " + formatter.format(user.getConnectionTime())
                    + " | " + sessionState
                    + " | " + user.getName() + " (" + user.getUserState().toString() + " - " + user.getPingInfo() + ')');
        }
        List<ChatSession> chatSessions = managerFactory.chatManager().getChatSessions();
        logger.debug("------- ChatSessions: " + chatSessions.size() + " ----------------------------------");
        for (ChatSession chatSession : chatSessions) {
            logger.debug(chatSession.getChatId() + " " + formatter.format(chatSession.getCreateTime()) + ' ' + chatSession.getInfo() + ' ' + chatSession.getUsers().values().toString());
        }
        logger.debug("------- Games: " + managerFactory.gameManager().getNumberActiveGames() + " --------------------------------------------");
        logger.debug(" Active Game Worker: " + managerFactory.threadExecutor().getActiveThreads(managerFactory.threadExecutor().getGameExecutor()));
        for (Entry<UUID, GameController> entry : managerFactory.gameManager().getGameController().entrySet()) {
            logger.debug(entry.getKey() + entry.getValue().getPlayerNameList());
        }
        logger.debug("--- Server state END ------------------------------------------");
    }

    private void removeOutdatedTables() {
        // TODO: need research and check - is it actual code or not, 2023-12-06
        if (logger.isDebugEnabled()) {
            debugServerState();
        }
        logger.debug("TABLE HEALTH CHECK");
        for (Table table : getTables()) {
            try {
                if (table.getState() != TableState.FINISHED
                        && ((System.currentTimeMillis() - table.getStartTime().getTime()) / 1000) > 30) { // removeUserFromAllTablesAndChat only if table started longer than 30 seconds ago
                    // removeUserFromAllTablesAndChat tables and games not valid anymore
                    logger.debug(table.getId() + " [" + table.getName() + "] " + formatter.format(table.getStartTime() != null ? table.getStartTime() : table.getCreateTime()) + " (" + table.getState().toString() + ") " + (table.isTournament() ? "- Tournament" : ""));
                    getController(table.getId()).ifPresent(tableController -> {
                        if ((table.isTournament() && !tableController.isTournamentStillValid())
                                || (!table.isTournament() && !tableController.isMatchTableStillValid())) {
                            try {
                                logger.warn("Removing unhealthy tableId " + table.getId());
                                removeTable(table.getId());
                            } catch (Exception e) {
                                logger.error(e);
                            }
                        }
                    });
                }
            } catch (Exception ex) {
                logger.debug("Table Health check error tableId: " + table.getId());
                logger.debug(Arrays.toString(ex.getStackTrace()));
            }
        }
        logger.debug("TABLE HEALTH CHECK - END");
    }

    /**
     * The pinned idle-table removal rule, as a pure function so it is testable without a
     * server. A table may be removed only when it is still waiting (WAITING or
     * READY_TO_START), nobody has ever joined it, no tournament is attached to it, and its
     * creation time says it has been waiting for at least
     * {@link #NEVER_JOINED_TABLE_MAX_AGE_MS}.
     *
     * <p>Everything else keeps the table: a starting/playing/finished table has left the
     * waiting states; a joined player may have left again, and that trace is gone from the
     * seats and the match (hence {@link TableController#hasEverJoined()}); a null creation
     * time means the age cannot be determined, so the table is left alone. A creation time
     * in the future (clock went backwards) is younger than the limit, never older.
     */
    static boolean shouldRemoveNeverJoinedTable(TableState state, boolean tournamentAttached,
                                                boolean anybodyEverJoined, Long createdAtMillis, long nowMillis) {
        if (state != TableState.WAITING && state != TableState.READY_TO_START) {
            return false;
        }
        if (tournamentAttached || anybodyEverJoined) {
            return false;
        }
        if (createdAtMillis == null) {
            return false;
        }
        return nowMillis - createdAtMillis >= NEVER_JOINED_TABLE_MAX_AGE_MS;
    }

    /**
     * Sweeps tables that nobody has ever joined and that have been waiting for at least
     * {@link #NEVER_JOINED_TABLE_MAX_AGE_MS}. Runs from the existing server health check
     * ({@link #checkHealth()}, every SERVER_HEALTH_CHECK_TIMEOUT_MINS minutes) - there is no
     * second scheduler. Removal goes through {@link #removeTable(UUID)}, so the chat session,
     * user references and the room listing are torn down exactly as on a manual delete.
     */
    private void removeIdleNeverJoinedTables() {
        long now = System.currentTimeMillis();
        for (Table table : getTables()) {
            getController(table.getId()).ifPresent(controller -> removeTableIfIdle(table, controller, now));
        }
    }

    private void removeTableIfIdle(Table table, TableController controller, long now) {
        // Joins are synchronized on the controller (joinTable/joinTournament), so checking and
        // removing under this monitor is atomic against a player joining in between. Lock order
        // is the existing one: controller monitor -> manager locks (same as leaveTable).
        synchronized (controller) {
            Date createTime = table.getCreateTime();
            Long createdAtMillis = createTime == null ? null : createTime.getTime();
            if (!shouldRemoveNeverJoinedTable(table.getState(), table.isTournament() || table.isTournamentSubTable(),
                    controller.hasEverJoined(), createdAtMillis, now)) {
                return;
            }
            try {
                logger.info("Removing idle table nobody ever joined: '" + table.getName() + "' (id "
                        + table.getId() + ", created " + formatter.format(createTime) + ")");
                removeTable(table.getId());
            } catch (Exception e) {
                logger.error("Failed to remove idle table '" + table.getName() + "' (id " + table.getId() + ")", e);
            }
        }
    }

    @Override
    public void checkHealth() {
        //logger.info("Checking tables...");
        // TODO: add memory reports
        // TODO: add broken tables check and report (without seats, without gamecontroller, without active players, too long playing, etc)
        removeOutdatedTables();
        removeIdleNeverJoinedTables();
    }
}
