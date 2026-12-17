package mage.server.game;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import mage.game.Game;
import mage.game.Seat;
import mage.game.Table;
import mage.game.match.Match;
import mage.game.match.MatchOptions;
import mage.game.match.MatchPlayer;
import mage.players.Player;
import mage.players.PlayerType;
import mage.players.net.UserData;
import org.apache.log4j.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes {@code saved/<gameId>.json} — the searchable metadata sidecar for the
 * web client's replay browser.
 *
 * WHY A SIDECAR: the web proxy lists the server's saved/ directory and can read
 * its files, but a .game save is a multi-megabyte Java-serialized object graph
 * that only the SERVER can deserialize (doing so per listed row would take
 * seconds each). The browser therefore cannot extract player names, deck names,
 * or the result from the saves it lists — so the metadata is captured at save
 * time, while the match and its decks are still in memory, into a plain JSON
 * file the proxy can serve and the frontend can search/sort.
 *
 * The serialized Game itself does NOT carry MatchPlayer.getDeck() (out of scope
 * of what saveGame writes), so deck names would be unrecoverable after a server
 * restart — this is the only point they can be recorded.
 *
 * LIFECYCLE: saveGame runs twice per game (endGameWithResult, then again after
 * match.endGame() in endGameAndStartNextGame — where the win/draw bookkeeping
 * is final), so the LAST write carries the final scores. Writes are atomic
 * (tmp + rename) so a listing never sees a torn JSON.
 *
 * FAILURE POLICY (deliberate, not a silent fallback): a sidecar failure is
 * logged and swallowed — the .game replay is the primary artifact and is
 * already on disk at this point; failing the save call over a missing
 * convenience index would corrupt the thing this class exists to decorate.
 *
 * Tournament sub-table saves pass a null table (no reachable Match), so their
 * sidecars carry only game-level fields; their browser rows still get
 * names/dates from MatchView (finished-matches list) instead.
 *
 * EXTRA FILTER FIELDS (additive): the match block also carries
 * playerTypes, ratings, timeLimitMin and private when the values are known at
 * save time. They exist for the replay browser/TV filters; old sidecar files are
 * never rewritten and consumers treat a missing field as unknown. playerTypes
 * and ratings are aligned to the "players" array by seat, never by position in
 * MatchOptions, because Match.addPlayer order follows join order and can differ
 * from seat order. A value that cannot be stated for every player is omitted
 * rather than guessed.
 */
public final class ReplayMetadata {

    private static final Logger logger = Logger.getLogger(ReplayMetadata.class);

    /** Same directory GameReplay.loadGame / GameController.saveGame use. */
    private static final String SAVED_DIR = "saved";

    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    private ReplayMetadata() {
    }

    /**
     * Write the sidecar for a game that was just saved. Called from
     * GameController.saveGame AFTER the .game write succeeded — a sidecar
     * without its .game would be a phantom row.
     *
     * @param game  the ended game (never null)
     * @param table the game's table (carries the match with players + decks);
     *              null when not reachable — the match block is then omitted
     */
    public static void write(Game game, Table table) {
        write(game, table, new File(SAVED_DIR));
    }

    /**
     * Package-private seam for tests: same write into an explicit directory, so
     * a test never touches the server's real saved/ folder.
     */
    static void write(Game game, Table table, File dir) {
        if (game == null || game.getId() == null) {
            throw new IllegalArgumentException("ReplayMetadata.write called with null game/gameId");
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("gameId", game.getId().toString());
        meta.put("startTime", iso(game.getStartTime()));
        meta.put("endTime", iso(game.getEndTime()));
        meta.put("winner", game.hasEnded() ? game.getWinner() : null);
        meta.put("turns", game.getState() != null ? game.getState().getTurnNum() : null);
        meta.put("savedAt", iso(new Date()));

        Match match = table != null ? table.getMatch() : null;
        if (table != null && match != null) {
            meta.put("tableId", table.getId() != null ? table.getId().toString() : null);
            meta.put("tableName", table.getName());
            meta.put("gameType", match.getOptions() != null ? match.getOptions().getGameType() : null);
            meta.put("deckType", match.getOptions() != null ? match.getOptions().getDeckType() : null);
            List<MatchPlayer> matchPlayers = match.getPlayers();
            List<Map<String, Object>> players = new ArrayList<>();
            for (MatchPlayer mp : matchPlayers) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("name", mp.getName());
                p.put("wins", mp.getWins());
                p.put("quit", mp.hasQuit());
                p.put("deck", mp.getDeck() != null ? mp.getDeck().getName() : null);
                players.add(p);
            }
            meta.put("players", players);

            MatchOptions options = match.getOptions();
            addPlayerTypes(meta, table, matchPlayers);
            addRatings(meta, options, matchPlayers);
            if (options != null) {
                int timeLimitSecs = options.getMatchTimeLimit() != null
                        ? options.getMatchTimeLimit().getPrioritySecs() : 0;
                // minutes per player for this table; null (written as JSON null) when unlimited
                meta.put("timeLimitMin", timeLimitSecs > 0 ? timeLimitSecs / 60 : null);
                // true only for a password-protected table; an open table is explicitly false
                meta.put("private", options.getPassword() != null && !options.getPassword().isEmpty());
            }
        }

        File out = sidecarFile(dir, game.getId());
        File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
        try {
            out.getParentFile().mkdirs();
            try (OutputStream os = new FileOutputStream(tmp);
                 Writer w = new OutputStreamWriter(os, StandardCharsets.UTF_8)) {
                w.write(GSON.toJson(meta));
            }
            if (!tmp.renameTo(out)) {
                throw new IOException("rename " + tmp + " -> " + out + " returned false");
            }
        } catch (IOException e) {
            logger.error("ReplayMetadata: cannot write " + out
                    + " — the replay browser row will show legacy data", e);
        }
    }

    /** Sidecar path for a saved game: saved/<gameId>.json. */
    public static File sidecarFile(UUID gameId) {
        return sidecarFile(new File(SAVED_DIR), gameId);
    }

    static File sidecarFile(File dir, UUID gameId) {
        return new File(dir, gameId.toString() + ".json");
    }

    /**
     * playerTypes in the same order as the sidecar's players array. The type is
     * read from the seat each player occupies; MatchOptions' list is in seat
     * order, but Match.getPlayers() is in join order, so indexing one by the
     * other would label the wrong player on a mixed-type table. Omitted when any
     * player has no seat (never guess a type).
     */
    private static void addPlayerTypes(Map<String, Object> meta, Table table, List<MatchPlayer> matchPlayers) {
        if (matchPlayers.isEmpty()) {
            return;
        }
        Map<UUID, PlayerType> typeByPlayerId = new HashMap<>();
        Seat[] seats = table.getSeats();
        if (seats != null) {
            for (Seat seat : seats) {
                if (seat != null && seat.getPlayer() != null) {
                    typeByPlayerId.put(seat.getPlayer().getId(), seat.getPlayerType());
                }
            }
        }
        List<String> playerTypes = new ArrayList<>(matchPlayers.size());
        for (MatchPlayer mp : matchPlayers) {
            Player player = mp.getPlayer();
            PlayerType type = player != null ? typeByPlayerId.get(player.getId()) : null;
            if (type == null) {
                return;
            }
            playerTypes.add(type.name());
        }
        meta.put("playerTypes", playerTypes);
    }

    /**
     * The rating each player had at save time, in players order. The server
     * keeps it in the seat's UserData (the same value the lobby shows and the
     * join rating gate uses): limited rating for a limited table, constructed
     * otherwise. Omitted as a whole when a player has no UserData, because the
     * contract is an array of numbers aligned with the players array.
     */
    private static void addRatings(Map<String, Object> meta, MatchOptions options, List<MatchPlayer> matchPlayers) {
        if (options == null || matchPlayers.isEmpty()) {
            return;
        }
        List<Integer> ratings = new ArrayList<>(matchPlayers.size());
        for (MatchPlayer mp : matchPlayers) {
            Player player = mp.getPlayer();
            UserData userData = player != null ? player.getUserData() : null;
            if (userData == null) {
                return;
            }
            ratings.add(options.isLimited() ? userData.getLimitedRating() : userData.getConstructedRating());
        }
        meta.put("ratings", ratings);
    }

    private static String iso(Date d) {
        return d == null ? null : java.time.Instant.ofEpochMilli(d.getTime()).toString();
    }
}
