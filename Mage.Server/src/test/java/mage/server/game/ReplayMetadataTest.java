package mage.server.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.constants.MatchTimeLimit;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.Seat;
import mage.game.Table;
import mage.game.match.Match;
import mage.game.match.MatchOptions;
import mage.game.match.MatchPlayer;
import mage.player.ai.ComputerPlayer;
import mage.players.Player;
import mage.players.PlayerType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the additive replay-sidecar fields the replay browser/TV filters read:
 * playerTypes, ratings, timeLimitMin and private.
 *
 * <p>The metadata is written at save time and cannot be reconstructed from the
 * serialized game afterwards, so these tests drive the real writer with a small
 * stubbed match table and parse the JSON it puts on disk. The players are added
 * to the match in reverse seat order on purpose: playerTypes and ratings must
 * line up with the sidecar's players array, which is join order.</p>
 */
class ReplayMetadataTest {

    @Test
    @DisplayName("sidecar adds playerTypes, ratings, timeLimitMin and private, aligned to the players array")
    void writesExtraFieldsForMatchTable(@TempDir Path dir) throws IOException {
        MatchOptions options = new MatchOptions("test", "Two Player Duel", false);
        options.setWinsNeeded(1);
        options.setMatchTimeLimit(MatchTimeLimit.MIN__25);
        options.setPassword("secret");
        options.getPlayerTypes().add(PlayerType.HUMAN);
        options.getPlayerTypes().add(PlayerType.COMPUTER_LLM);

        ComputerPlayer human = new ComputerPlayer("Alice", RangeOfInfluence.ALL);
        human.getUserData().setConstructedRating(1500);
        human.getUserData().setLimitedRating(1600);
        ComputerPlayer ai = new ComputerPlayer("Bot", RangeOfInfluence.ALL);
        ai.getUserData().setConstructedRating(1480);

        // Seat order is [HUMAN, COMPUTER_LLM]; join order (the players array) is reversed.
        Table table = table(options,
                Arrays.asList(PlayerType.HUMAN, PlayerType.COMPUTER_LLM),
                Arrays.asList(human, ai),
                Arrays.asList(ai, human));

        UUID gameId = UUID.randomUUID();
        ReplayMetadata.write(gameStub(gameId), table, dir.toFile());

        JsonObject json = readJson(dir.resolve(gameId + ".json"));
        assertThat(strings(json.getAsJsonArray("playerTypes")))
                .containsExactly("COMPUTER_LLM", "HUMAN");
        assertThat(ints(json.getAsJsonArray("ratings")))
                .containsExactly(1480, 1500);
        assertThat(json.get("timeLimitMin").getAsInt()).isEqualTo(25);
        assertThat(json.get("private").getAsBoolean()).isTrue();
        // The pre-existing block keeps its shape.
        assertThat(json.getAsJsonArray("players")).hasSize(2);
    }

    @Test
    @DisplayName("an open unlimited table writes private=false and timeLimitMin=null")
    void writesNullAndFalseForOpenUnlimitedTable(@TempDir Path dir) throws IOException {
        MatchOptions options = new MatchOptions("open", "Two Player Duel", false);
        options.setWinsNeeded(1);
        // Defaults: password "" (open) and MatchTimeLimit.NONE (unlimited).

        ComputerPlayer one = new ComputerPlayer("One", RangeOfInfluence.ALL);
        one.getUserData().setConstructedRating(1400);
        ComputerPlayer two = new ComputerPlayer("Two", RangeOfInfluence.ALL);
        two.getUserData().setConstructedRating(1420);

        Table table = table(options,
                Arrays.asList(PlayerType.HUMAN, PlayerType.HUMAN),
                Arrays.asList(one, two),
                Arrays.asList(one, two));

        UUID gameId = UUID.randomUUID();
        ReplayMetadata.write(gameStub(gameId), table, dir.toFile());

        JsonObject json = readJson(dir.resolve(gameId + ".json"));
        assertThat(json.has("timeLimitMin")).isTrue();
        assertThat(json.get("timeLimitMin").isJsonNull()).isTrue();
        assertThat(json.get("private").getAsBoolean()).isFalse();
        assertThat(strings(json.getAsJsonArray("playerTypes")))
                .containsExactly("HUMAN", "HUMAN");
        assertThat(ints(json.getAsJsonArray("ratings")))
                .containsExactly(1400, 1420);
    }

    private static Table table(MatchOptions options,
                               List<PlayerType> seatTypes,
                               List<Player> seatPlayers,
                               List<Player> joinOrder) {
        List<MatchPlayer> players = new ArrayList<>();
        Match match = matchStub(options, players);
        for (Player player : joinOrder) {
            players.add(new MatchPlayer(player, null, match));
        }
        Table table = new Table(UUID.randomUUID(), options.getGameType(), "test table", "owner", null,
                seatTypes, t -> {
        }, match, Collections.emptySet(), false);
        Seat[] seats = table.getSeats();
        for (int i = 0; i < seatPlayers.size(); i++) {
            seats[i].setPlayer(seatPlayers.get(i));
        }
        return table;
    }

    private static Match matchStub(MatchOptions options, List<MatchPlayer> players) {
        return (Match) Proxy.newProxyInstance(Match.class.getClassLoader(), new Class<?>[]{Match.class},
                new StubHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "getOptions":
                                return options;
                            case "getPlayers":
                                return players;
                            case "getWinsNeeded":
                                return 1;
                            default:
                                return super.invoke(proxy, method, args);
                        }
                    }
                });
    }

    private static Game gameStub(UUID gameId) {
        return (Game) Proxy.newProxyInstance(Game.class.getClassLoader(), new Class<?>[]{Game.class},
                new StubHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "getId":
                                return gameId;
                            case "getStartTime":
                                return new Date(1000L);
                            case "getEndTime":
                                return new Date(2000L);
                            case "hasEnded":
                                return true;
                            case "getWinner":
                                return "Alice";
                            case "getState":
                                return null;
                            default:
                                return super.invoke(proxy, method, args);
                        }
                    }
                });
    }

    /** Object methods + primitive defaults for everything the writer does not read. */
    private static class StubHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "toString":
                    return "stub:" + proxy.getClass().getInterfaces()[0].getSimpleName();
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == short.class) {
                return (short) 0;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == char.class) {
                return (char) 0;
            }
            return null;
        }
    }

    private static JsonObject readJson(Path path) throws IOException {
        String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static List<String> strings(JsonElement element) {
        List<String> values = new ArrayList<>();
        for (JsonElement entry : element.getAsJsonArray()) {
            values.add(entry.getAsString());
        }
        return values;
    }

    private static List<Integer> ints(JsonElement element) {
        List<Integer> values = new ArrayList<>();
        for (JsonElement entry : element.getAsJsonArray()) {
            values.add(entry.getAsInt());
        }
        return values;
    }
}
