
package mage.view;

import java.io.Serializable;
import java.util.UUID;
import mage.game.tournament.TournamentPlayer;
import mage.players.PlayerType;
import mage.players.net.UserData;

/**
 *
 * @author BetaSteward_at_googlemail.com
 */
public class TournamentPlayerView implements Serializable, Comparable {

    private static final long serialVersionUID = 1L;

    private final String flagName;
    private final String name;
    private final String state;
    private final String results;
    private final String history;
    private final int points;
    private final boolean quit;
    // TV metadata: stable participant identity, type, ratings and elimination state
    private final UUID playerId;
    private final PlayerType playerType;
    private final int generalRating;
    private final int constructedRating;
    private final int limitedRating;
    private final boolean eliminated;

    TournamentPlayerView(TournamentPlayer tournamentPlayer) {
        this.name = tournamentPlayer.getPlayer().getName();
        StringBuilder sb = new StringBuilder(tournamentPlayer.getState().toString());
        String stateInfo = tournamentPlayer.getStateInfo();
        if (!stateInfo.isEmpty()) {
            sb.append(" (").append(stateInfo).append(')');
        }
        sb.append(tournamentPlayer.getDisconnectInfo());
        this.state = sb.toString();
        this.points = tournamentPlayer.getPoints();
        this.results = tournamentPlayer.getResults();
        this.quit = !tournamentPlayer.isInTournament();
        this.playerId = tournamentPlayer.getPlayer().getId();
        this.playerType = tournamentPlayer.getPlayerType();
        this.eliminated = tournamentPlayer.isEliminated();
        if (tournamentPlayer.getPlayer().getUserData() == null) {
            this.history = "";
            this.flagName = UserData.getDefaultFlagName();
            this.generalRating = 0;
            this.constructedRating = 0;
            this.limitedRating = 0;
        } else {
            this.history = tournamentPlayer.getPlayer().getUserData().getHistory();
            this.flagName = tournamentPlayer.getPlayer().getUserData().getFlagName();
            this.generalRating = tournamentPlayer.getPlayer().getUserData().getGeneralRating();
            this.constructedRating = tournamentPlayer.getPlayer().getUserData().getConstructedRating();
            this.limitedRating = tournamentPlayer.getPlayer().getUserData().getLimitedRating();
        }
    }

    public String getName() {
        return this.name;
    }

    public String getState() {
        return state;
    }

    public int getPoints() {
        return this.points;
    }

    public String getResults() {
        return results;
    }

    public boolean hasQuit() {
        return quit;
    }

    @Override
    public int compareTo(Object t) {
        return ((TournamentPlayerView) t).getPoints() - this.getPoints();
    }

    public String getFlagName() {
        return flagName;
    }

    public String getHistory() {
        return history;
    }

    public UUID getPlayerId() {
        return playerId;
    }

    public PlayerType getPlayerType() {
        return playerType;
    }

    public int getGeneralRating() {
        return generalRating;
    }

    public int getConstructedRating() {
        return constructedRating;
    }

    public int getLimitedRating() {
        return limitedRating;
    }

    public boolean isEliminated() {
        return eliminated;
    }

}
