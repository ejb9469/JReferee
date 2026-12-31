package ui;

import domain.*;
import game.*;
import game.record.GameHistory;
import phase.UnitId;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

import static io.training.ValueDatasetJson.*;

/** Typed desktop access to receipt-checked TRAIN and VALIDATION snapshots. */
public final class TrainingReplayLibrary {

    public static final String SCHEMA = TrainingReplayArchive.SCHEMA;
    public static final String ADJUSTMENT_SCHEMA = TrainingReplayArchive.ADJUSTMENT_SCHEMA;
    public static final String STATUS = "RECEIPT CHECKED";

    private final List<Game> games;
    private final long pendingGames;

    public TrainingReplayLibrary(Path root, Integer round, Long seed, Consumer<String> progress)
            throws IOException {
        var catalog = TrainingReplayArchive.open(root, round, seed, progress, true);
        games = catalog.games().stream().map(Game::new).toList();
        pendingGames = count(catalog.overview(), "pendingGames");
    }

    public List<Game> games() { return games; }
    public long pendingGames() { return pendingGames; }

    public static final class Game {
        private final TrainingReplayArchive.Game source;

        private Game(TrainingReplayArchive.Game source) {
            this.source = source;
        }

        public String title() {
            return "Round " + count(source.request(), "round") + " / " + text(source.request(), "split") + " / seed "
                    + text(source.request(), "seed") + " / " + text(source.manifest(), "termination");
        }

        public Path directory() { return source.directory(); }

        public String fingerprint() {
            return text(source.pins().getLast().receipt(), "sha256");
        }

        public GameHistory history() throws IOException {
            // display() rechecks pinned provenance and validates the selected history.
            var display = source.display();
            String replayStatus = text(display, "split") + " - " + STATUS;
            List<GameHistory.Position> positions = new ArrayList<>();
            for (Object raw : list(display.get("frames"))) {
                var frame = object(raw);
                GameMoment moment = new GameMoment(Math.toIntExact(count(frame, "year")),
                        GamePhase.valueOf(text(frame, "phase")));
                var snapshot = object(frame.get("board"));
                Map<Province, Nation> owners = new EnumMap<>(Province.class);
                var centers = object(snapshot.get("supplyCenterOwners"));
                centers.forEach((province, owner) ->
                        owners.put(Province.valueOf(province), Nation.valueOf(text(centers, province))));
                BoardState board = new BoardState(units(snapshot.get("units")), owners);
                List<GameHistory.Submission> orders = new ArrayList<>();
                List<GameHistory.Annotation> notes = new ArrayList<>();
                for (Object entry : list(frame.get("orders"))) {
                    var order = object(entry);
                    Nation power = Nation.valueOf(text(order, "nation"));
                    Province origin = province(order, "origin");
                    if (Boolean.TRUE.equals(order.get("implicit"))) {
                        notes.add(new GameHistory.Annotation(power, origin,
                                moment.gamePhase().isRetreat(), null, text(order, "text")));
                    } else {
                        orders.add(new GameHistory.Submission(power,
                                order.get("unitType") == null ? null
                                        : UnitType.valueOf(text(order, "unitType")),
                                origin, OrderType.valueOf(text(order, "type")),
                                province(order, "target"), province(order, "auxiliaryTarget"), null));
                    }
                }
                for (Object power : list(frame.get("emptyActions"))) {
                    if (!(power instanceof String name))
                        throw new IllegalArgumentException("Expected an empty-action power name");
                    notes.add(new GameHistory.Annotation(Nation.valueOf(name), null, false,
                            null, "No orders selected for this power."));
                }
                boolean terminal = Boolean.TRUE.equals(frame.get("final"));
                String status = terminal
                        ? "FINAL - " + text(display, "termination") + " / " + replayStatus : replayStatus;
                positions.add(new GameHistory.Position(null, status, moment, board, orders, notes,
                        units(frame.get("dislodged")), true, true, terminal));
            }
            return new GameHistory(null, positions);
        }
    }

    private static Map<UnitId, Province> units(Object value) {
        Map<UnitId, Province> result = new LinkedHashMap<>();
        for (Object entry : list(value)) {
            var unit = object(entry);
            Nation power = Nation.valueOf(text(unit, "nation"));
            UnitType type = UnitType.valueOf(text(unit, "type"));
            Province location = Province.valueOf(text(unit, "province"));
            UUID id = UUID.nameUUIDFromBytes(
                    (power + ":" + type + ":" + location.name()).getBytes(StandardCharsets.UTF_8));
            if (result.putIfAbsent(new UnitId(id, power, type, location), location) != null)
                throw new IllegalArgumentException("Duplicate training snapshot unit");
        }
        return result;
    }

    private static Province province(Map<String, Object> row, String key) {
        return row.get(key) == null ? null : Province.valueOf(text(row, key));
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List<?> entries))
            throw new IllegalArgumentException("Expected a training snapshot array");
        return entries;
    }

}