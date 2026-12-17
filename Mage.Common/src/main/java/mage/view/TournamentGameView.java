

package mage.view;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import mage.game.Game;
import mage.game.GameInfo;
import mage.game.tournament.TournamentPairing;
import mage.util.DateFormat;

/**
 *
 * @author BetaSteward_at_googlemail.com
 */

public class TournamentGameView implements Serializable {
    private static final long serialVersionUID = 1L;

    private final int roundNum;
    private final UUID matchId;
    private final UUID gameId;
    private final String state;
    private final String result;
    private final String players;
    private final UUID tableId;
    // TV metadata: structured state and participants, so clients never need to parse display strings
    private String stateCode;
    private final List<UUID> playerIds = new ArrayList<>();
    private Long startTime;
    private Long endTime;

    TournamentGameView(int roundNum, TournamentPairing pair, GameInfo info) {
        this.roundNum = roundNum;
        this.matchId = info.getMatchId();
        this.gameId = info.getGameId();
        this.state = info.getState();
        this.result = info.getResult();
        this.players = info.getPlayers();
        this.tableId = info.getTableId();
        this.stateCode = "FINISHED";
        this.playerIds.add(pair.getPlayer1().getPlayer().getId());
        this.playerIds.add(pair.getPlayer2().getPlayer().getId());
        this.startTime = null;
        this.endTime = null;
    }

    TournamentGameView(int roundNum, TournamentPairing pair, Game game) {
        this.roundNum = roundNum;
        this.matchId = pair.getMatch().getId();
        this.gameId = game.getId();
        this.players = pair.getPlayer1().getPlayer().getName() + " - " + pair.getPlayer2().getPlayer().getName();
        this.playerIds.add(pair.getPlayer1().getPlayer().getId());
        this.playerIds.add(pair.getPlayer2().getPlayer().getId());
        this.startTime = game.getStartTime() == null ? null : game.getStartTime().getTime();
        this.endTime = game.getEndTime() == null ? null : game.getEndTime().getTime();
        String duelingTime = "";
        
        if (game.hasEnded()) {
            if (game.getEndTime() != null && game.getStartTime() != null) {
                duelingTime = " (" + DateFormat.getDuration((game.getEndTime().getTime() - game.getStartTime().getTime())/1000) + ')';
            }
            this.state = "Finished" + duelingTime;
            this.result = game.getWinner();
            this.stateCode = "FINISHED";
        } 
        else {
            if (game.getStartTime() != null) {
                duelingTime = " (" + DateFormat.getDuration((new Date().getTime() - game.getStartTime().getTime())/1000) + ')';
                this.stateCode = "RUNNING";
            } else {
                this.stateCode = "WAITING";
            }
            this.state = "Dueling" + duelingTime;            
            this.result = "";
        }
        this.tableId = pair.getTableId();
        
    }

    public int getRoundNum() {
        return roundNum;
    }

    public UUID getMatchId() {
        return this.matchId;
    }

    public UUID getGameId() {
        return this.gameId;
    }

    public String getState() {
        return this.state;
    }

    public String getResult() {
        return this.result;
    }

    public String getPlayers() {
        return this.players;
    }

    public UUID getTableId() {
        return tableId;
    }

    public String getStateCode() {
        return stateCode;
    }

    public List<UUID> getPlayerIds() {
        return playerIds;
    }

    public Long getStartTime() {
        return startTime;
    }

    public Long getEndTime() {
        return endTime;
    }

}
