package ui;

import contracts.OrderForms;
import domain.*;
import game.*;
import game.record.GameHistory.Submission;
import io.training.ValueDatasetJson;
import phase.BoardRules;
import phase.UnitId;
import phase.adjustments.Balance;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

import static io.training.SelfPlayFiles.object;
import static io.training.ValueDatasetJson.*;

/** Receipt-checked display snapshots from completed bootstrap games. */
final class TrainingReplayArchive {

    static final String SCHEMA = "jreferee-bootstrap-game-v2";
    static final String ADJUSTMENT_SCHEMA = "jreferee-bootstrap-game-adjustments-v1";
    private static final String CAMPAIGN = "jreferee-policy-value-learning-v2";
    private static final Set<String> PAYLOADS = Set.of(
            "request.json", "history.json", "positions.jsonl",
            "movement-specification.json", "value-specification.json");
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    private TrainingReplayArchive() { }

    record Pin(Path path, Map<String, Object> receipt) {
        Document read() throws IOException {
            return document(path, receipt);
        }
    }

    private record Document(Map<String, Object> value, Pin pin) { }

    record Catalog(List<Game> games, Map<String, Object> overview) { }

    record Game(Path directory, Map<String, Object> manifest,
                Map<String, Object> request, List<Pin> pins) {
        Map<String, Object> description(int id) {
            return object("id", id, "power", Nation.ENGLAND.name(), "seed", request.get("seed"),
                    "round", request.get("round"), "split", request.get("split"), "termination", manifest.get("termination"));
        }

        Map<String, Object> display() throws IOException {
            for (Pin pin : pins) pin.read();
            var files = ValueDatasetJson.object(manifest.get("files"));
            var history = document(relative(directory, "history.json"), ValueDatasetJson.object(files.get("history.json"))).value();
            List<?> phases = list(history.get("phases"));
            require(!phases.isEmpty() && phases.size() <= 500, "Invalid training history length");
            GameEnder ending = GameEnder.from(ValueDatasetJson.object(manifest.get("game_ender")));
            long seed = seed(request);
            List<Map<String, Object>> frames = new ArrayList<>();
            Map<String, Object> previous = null;
            int movements = 0;
            for (Object raw : phases) {
                var phase = ValueDatasetJson.object(raw);
                var before = ValueDatasetJson.object(phase.get("before"));
                var after = ValueDatasetJson.object(phase.get("after"));
                require(previous == null || previous.equals(before), "Training history has a broken state chain");
                State state = state(before, ending), next = state(after, ending);
                require(next.moment().compareTo(state.moment()) > 0 && termination(state, ending, seed) == null,
                        "Training history has unordered or post-ending phases");
                List<Submission> orders = list(phase.get("orders")).stream()
                        .map(ValueDatasetJson::object).map(row -> submission(row, state)).toList();
                frames.add(frame(state, orders, false));
                if (state.moment().gamePhase().isMovement()) movements++;
                previous = after;
            }
            var finalRaw = ValueDatasetJson.object(history.get("final_state"));
            require(finalRaw.equals(previous) && movements == count(manifest, "positions"),
                    "Training history endpoint or movement count differs");
            State last = state(finalRaw, ending);
            require(text(manifest, "termination").equals(termination(last, ending, seed)),
                    "Training history ending differs from its manifest");
            frames.add(frame(last, List.of(), true));
            Map<String, Object> models = object("anchor", request.get("anchor"), "policy", request.get("policy"),
                    "value", request.get("value"));
            if (request.containsKey("adjustment_policy")) models.put("adjustment_policy", request.get("adjustment_policy"));
            return object("label", text(request, "split"), "id", text(request, "protocol_sha256") + ":" + seed,
                    "archiveSha256", pins.getLast().receipt().get("sha256"),
                    "seed", Long.toString(seed), "round", request.get("round"), "split", request.get("split"),
                    "lastYear", ending.lastYear(), "gameEnder", ending.specification(),
                    "termination", manifest.get("termination"), "winner", winner(last),
                    "models", models,
                    "verification", "MANIFEST_REQUEST_HISTORY_RECEIPTS",
                    "replayVerifiedAtCollection", true, "frames", frames);
        }
    }

    static Catalog open(Path root, Integer selectedRound, Long selectedSeed, Consumer<String> progress)
            throws IOException {
        return open(root, selectedRound, selectedSeed, progress, false);
    }

    static Catalog open(Path root, Integer selectedRound, Long selectedSeed, Consumer<String> progress,
                        boolean includeValidation) throws IOException {
        Set<String> splits = includeValidation ? Set.of("TRAIN", "VALIDATION") : Set.of("TRAIN");
        String splitLabel = includeValidation ? "TRAIN/VALIDATION" : "TRAIN";
        require(selectedRound == null || selectedRound >= 1 && selectedRound <= 1000, "Round must be 1..1000");
        require(selectedSeed == null || selectedSeed >= 0, "Seed must be nonnegative");
        List<Game> games = new ArrayList<>();
        GameEnder ending;
        int pending = 0;
        Path protocolPath = relative(root, "protocol.json");
        boolean campaign = !Files.notExists(protocolPath, LinkOption.NOFOLLOW_LINKS);
        if (campaign) {
            progress.accept("Reading published " + splitLabel + " game metadata; histories load when selected.");
            Document identity = document(relative(root, "identity.json"), null);
            Document protocol = document(protocolPath, ValueDatasetJson.object(identity.value().get("protocol")));
            var plan = protocol.value();
            require(CAMPAIGN.equals(plan.get("schema")) && CAMPAIGN.equals(identity.value().get("schema"))
                    && text(plan, "run_id").equals(text(identity.value(), "run_id")), "Training campaign identity differs");
            ending = GameEnder.from(ValueDatasetJson.object(plan.get("game_ender")));
            var rounds = list(plan.get("rounds"));
            require(!rounds.isEmpty() && rounds.size() <= 1000, "Invalid training round schedule");
            Set<Long> seeds = new HashSet<>();
            int expectedRound = 1;
            for (Object rawRound : rounds) {
                var round = ValueDatasetJson.object(rawRound);
                int number = Math.toIntExact(count(round, "round"));
                require(number == expectedRound++, "Training round schedule is not consecutive");
                var scheduled = list(round.get("games"));
                require(!scheduled.isEmpty() && scheduled.size() <= 1024, "Invalid training game schedule");
                for (Object rawGame : scheduled) {
                    var assigned = ValueDatasetJson.object(rawGame);
                    long seed = seed(assigned);
                    String split = text(assigned, "split");
                    require(seeds.add(seed) && Set.of("TRAIN", "VALIDATION").contains(split),
                            "Duplicate seed or invalid training split");
                    if (!splits.contains(split) || selectedRound != null && selectedRound != number
                            || selectedSeed != null && selectedSeed != seed)
                        continue;
                    Path container = relative(root, String.format(Locale.ROOT, "rounds/%04d/games/%d", number, seed));
                    Path marker = relative(container, "complete.json");
                    if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                        pending++;
                        continue;
                    }
                    Document publication = document(marker, null);
                    String name = text(publication.value(), "file");
                    require(name.matches("attempt-[0-9]{4,}/cache/manifest\\.json"),
                            "Unexpected training game publication path");
                    Path manifest = relative(container, name);
                    Game game = game(manifest.getParent(), ValueDatasetJson.object(publication.value().get("receipt")),
                            List.of(identity.pin(), protocol.pin(), publication.pin()), splits);
                    require(number == count(game.request(), "round") && seed == seed(game.request())
                                    && split.equals(game.request().get("split"))
                                    && protocol.pin().receipt().get("sha256").equals(game.request().get("protocol_sha256"))
                                    && ending.equals(GameEnder.from(ValueDatasetJson.object(game.request().get("game_ender")))),
                            "Published game differs from its assigned campaign, round, seed, split or ending");
                    games.add(game);
                }
            }
        } else {
            Game game = game(root, null, List.of(), splits);
            require((selectedRound == null || selectedRound == count(game.request(), "round"))
                    && (selectedSeed == null || selectedSeed == seed(game.request())), "Game does not match the selected round or seed");
            ending = GameEnder.from(ValueDatasetJson.object(game.request().get("game_ender")));
            games.add(game);
        }
        require(!games.isEmpty(), "No published " + splitLabel + " games match this selection; finish collection or choose another round/seed");
        progress.accept("Available " + splitLabel + " games: " + games.size() + "; unpublished selected games: " + pending);
        String catalogSplit = String.join("/", games.stream()
                .map(game -> text(game.request(), "split")).distinct().sorted().toList());
        return new Catalog(List.copyOf(games), object("mode", "TRAINING", "split", catalogSplit,
                "games", games.size(), "pendingGames", pending, "campaign", campaign,
                "lastYear", ending.lastYear(), "gameEnder", ending.specification(),
                "verification", "MANIFEST_REQUEST_HISTORY_RECEIPTS", "catalogRefresh", "RESTART_VIEWER"));
    }

    private static Game game(Path directory, Object expected, List<Pin> provenance, Set<String> splits)
            throws IOException {
        Document manifest = document(relative(directory, "manifest.json"), expected);
        var row = manifest.value();
        boolean guided = ADJUSTMENT_SCHEMA.equals(row.get("schema"));
        require((guided || SCHEMA.equals(row.get("schema"))) && Boolean.TRUE.equals(row.get("complete"))
                        && Boolean.TRUE.equals(row.get("replay_verified")) && Boolean.FALSE.equals(row.get("evaluation_only"))
                        && "jreferee-movement-bootstrap-sos-v2".equals(row.get("target_contract"))
                        && Set.of("SOLO", "HORIZON", "STOCHASTIC_END").contains(row.get("termination")),
                "Expected a completed, replay-verified bootstrap game with evaluation_only=false");
        require(splits.contains(text(row, "split")),
                "Unsupported bootstrap split: " + row.get("split") + "; expected " + String.join("/", new TreeSet<>(splits)));
        var files = ValueDatasetJson.object(row.get("files"));
        require(files.keySet().equals(PAYLOADS), "Unexpected training payload inventory");
        Document request = document(relative(directory, "request.json"), ValueDatasetJson.object(files.get("request.json")));
        require((guided ? "jreferee-bootstrap-game-request-adjustments-v1"
                        : "jreferee-bootstrap-game-request-v2").equals(request.value().get("schema"))
                        && request.value().containsKey("adjustment_policy") == guided,
                "Unsupported training request");
        for (String key : List.of("seed", "round", "split", "protocol_sha256", "game_ender"))
            require(Objects.equals(row.get(key), request.value().get(key)), "Training request differs: " + key);
        require(count(row, "round") >= 1 && count(row, "round") <= 1000
                && text(row, "protocol_sha256").matches("[0-9a-f]{64}"), "Invalid training identity");
        seed(row);
        for (String name : guided ? List.of("anchor", "policy", "value", "adjustment_policy")
                : List.of("anchor", "policy", "value")) {
            var producer = ValueDatasetJson.object(request.value().get(name));
            require(!text(producer, "file").isBlank() && count(producer, "bytes") > 0
                    && text(producer, "sha256").matches("[0-9a-f]{64}"), "Invalid producer receipt: " + name);
        }
        List<Pin> pins = new ArrayList<>(provenance);
        pins.add(request.pin());
        pins.add(manifest.pin());
        return new Game(directory, row, request.value(), List.copyOf(pins));
    }

    private record State(GameMoment moment, BoardState board, Map<UnitId, Province> dislodged, Set<Nation> alive) { }

    private static State state(Map<String, Object> raw, GameEnder ending) {
        var moment = ValueDatasetJson.object(raw.get("moment"));
        int year = Math.toIntExact(count(moment, "year"));
        ending.checkYear(year);
        GamePhase phase = GamePhase.valueOf(text(moment, "phase"));
        var board = ValueDatasetJson.object(raw.get("board"));
        var units = units(list(board.get("units")));
        Map<Province, Nation> centers = new EnumMap<>(Province.class);
        ValueDatasetJson.object(board.get("centers")).forEach((name, owner) -> {
            Province province = Province.valueOf(name);
            require(province.parent == null && province.supplyCenter && owner instanceof String, "Invalid recorded center");
            centers.put(province, Nation.valueOf((String) owner));
        });
        require(!centers.isEmpty(), "Recorded board has no owned centers");
        List<Object> displaced = new ArrayList<>();
        for (Object entry : list(raw.get("dislodged")))
            displaced.add(ValueDatasetJson.object(entry).get("unit"));
        var dislodged = units(displaced);
        require(phase.isRetreat() || dislodged.isEmpty(), "Dislodged units outside a retreat phase");
        Set<Nation> alive = EnumSet.noneOf(Nation.class);
        for (Object name : list(raw.get("alive_powers"))) {
            require(name instanceof String && alive.add(Nation.valueOf((String) name)), "Invalid recorded living power");
        }
        Set<Nation> expected = EnumSet.noneOf(Nation.class);
        expected.addAll(centers.values());
        units.keySet().forEach(unit -> expected.add(unit.owner()));
        dislodged.keySet().forEach(unit -> expected.add(unit.owner()));
        require(expected.equals(alive), "Recorded living powers differ from the board");
        return new State(new GameMoment(year, phase), new BoardState(units, centers), dislodged, Set.copyOf(alive));
    }

    private static Map<UnitId, Province> units(List<?> entries) {
        require(entries.size() <= 34, "Too many recorded units");
        Map<UnitId, Province> result = new LinkedHashMap<>();
        for (Object entry : entries) {
            var row = ValueDatasetJson.object(entry);
            Nation power = Nation.valueOf(text(row, "power"));
            UnitType type = UnitType.valueOf(text(row, "type"));
            Province location = Province.valueOf(text(row, "location"));
            require(OrderForms.isValidUnitLocation(type, location), "Invalid recorded unit location");
            UUID id = UUID.nameUUIDFromBytes((power + ":" + type + ":" + location.name()).getBytes(StandardCharsets.UTF_8));
            require(result.putIfAbsent(new UnitId(id, power, type, location), location) == null, "Duplicate recorded unit");
        }
        return BoardRules.unitLocations(result, "recorded units");
    }

    private static Submission submission(Map<String, Object> row, State state) {
        OrderType type = OrderType.valueOf(text(row, "type"));
        Nation nation = Nation.valueOf(text(row, "power"));
        UnitType unit = row.get("unit_type") == null ? null : UnitType.valueOf(text(row, "unit_type"));
        Submission order = new Submission(nation, unit, province(row, "origin"), type,
                province(row, "target"), province(row, "auxiliary_target"), null);
        GamePhase phase = state.moment().gamePhase();
        require(state.alive().contains(nation)
                        && (phase.isMovement() ? Set.of(OrderType.MOVE, OrderType.HOLD, OrderType.SUPPORT, OrderType.CONVOY).contains(type)
                        : phase.isRetreat() ? type == OrderType.RETREAT : Set.of(OrderType.BUILD, OrderType.DESTROY, OrderType.WAIVE).contains(type)),
                "Recorded submission belongs to another phase or power");
        if (type == OrderType.WAIVE) {
            require(unit == null && order.origin() == null && order.target() == null && order.auxiliaryTarget() == null,
                    "Recorded waive contains unit fields");
        } else if (type == OrderType.BUILD) {
            require(OrderForms.isValidUnitLocation(unit, order.origin()), "Invalid recorded build location");
        } else {
            var units = phase.isRetreat() ? state.dislodged() : state.board().locations();
            require(units.entrySet().stream().anyMatch(entry -> entry.getValue() == order.origin()
                            && entry.getKey().owner() == nation && entry.getKey().unitType() == unit),
                    "Recorded order has no matching unit");
        }
        return order;
    }

    private static Province province(Map<String, Object> row, String key) {
        require(row.containsKey(key), "Missing order field: " + key);
        return row.get(key) == null ? null : Province.valueOf(text(row, key));
    }

    private static Map<String, Object> frame(State state, List<Submission> orders, boolean terminal) {
        List<Map<String, Object>> displaced = state.dislodged().entrySet().stream().map(entry ->
                object("nation", entry.getKey().owner().name(), "type", entry.getKey().unitType().name(),
                        "province", entry.getValue().name())).toList();
        var frame = ArchiveReplayServer.frame(state.moment(), state.board(), displaced, terminal);
        List<Map<String, Object>> shown = new ArrayList<>();
        for (Submission order : orders)
            shown.add(ArchiveReplayServer.submission(order, order.origin()));
        if (!terminal) {
            if (state.moment().gamePhase().isRetreat())
                state.dislodged().forEach((unit, location) -> {
                    if (orders.stream().noneMatch(order -> order.origin() == location && order.owner() == unit.owner()))
                        shown.add(object("nation", unit.owner().name(), "type", "DESTROY",
                                "unitType", unit.unitType().name(), "origin", location.name(), "target", null,
                                "auxiliaryTarget", null, "implicit", true,
                                "text", unit.unitType() + " " + location + ": omitted retreat; disbanded"));
                });
            if (state.moment().gamePhase().isAdjustment())
                for (Nation nation : Nation.values()) {
                    int centers = (int) state.board().owners().values().stream().filter(owner -> owner == nation).count();
                    int units = (int) state.board().locations().keySet().stream().filter(unit -> unit.owner() == nation).count();
                    long used = orders.stream().filter(order -> order.owner() == nation
                            && (order.orderType() == OrderType.BUILD || order.orderType() == OrderType.WAIVE)).count();
                    long unused = new Balance(nation, centers, units).availableBuilds() - used;
                    if (unused > 0)
                        shown.add(object("nation", nation.name(), "type", "WAIVE", "unitType", null, "origin", null,
                                "target", null, "auxiliaryTarget", null, "implicit", true,
                                "text", unused + " unused build(s), omitted"));
                }
            frame.put("emptyActions", Arrays.stream(Nation.values()).filter(state.alive()::contains)
                    .filter(nation -> orders.stream().noneMatch(order -> order.owner() == nation)).map(Enum::name).toList());
        }
        frame.put("orders", shown);
        return frame;
    }

    private static String winner(State state) {
        for (Nation nation : Nation.values())
            if (state.board().owners().values().stream().filter(owner -> owner == nation).count() >= 18)
                return nation.name();
        return null;
    }

    private static String termination(State state, GameEnder ending, long seed) {
        if (!state.moment().gamePhase().isRetreat() && winner(state) != null) return "SOLO";
        if (!ending.stochastic() && state.moment().gamePhase().isAdjustment()
                && state.moment().year() == ending.fixedYear()) return "HORIZON";
        if (ending.stochastic() && state.moment().gamePhase() == GamePhase.SPRING_MOVEMENT
                && GameEnder.draw(seed, state.moment().year()) < ending.stoppingWeight(state.moment()))
            return "STOCHASTIC_END";
        return null;
    }

    private static long seed(Map<String, Object> row) {
        String text = text(row, "seed");
        require(text.matches("0|[1-9][0-9]{0,18}"), "Invalid recorded seed");
        return Long.parseLong(text);
    }

    private static List<?> list(Object value) {
        require(value instanceof List<?>, "Expected recorded array");
        return (List<?>) value;
    }

    private static Path relative(Path root, String name) throws IOException {
        require(!name.isEmpty() && !name.contains("\\") && !name.contains(":"), "Invalid recorded artifact path");
        Path relative = Path.of(name);
        require(!relative.isAbsolute(), "Recorded artifact path must be relative");
        Path result = root;
        for (Path part : relative) {
            require(!part.toString().isEmpty() && !Set.of(".", "..").contains(part.toString()), "Artifact path escapes its directory");
            result = result.resolve(part);
            if (Files.isSymbolicLink(result)) throw new IOException("Symlinked recorded artifact: " + result);
        }
        return result;
    }

    private static Document document(Path path, Object expected) throws IOException {
        for (Path parent = path; parent != null; parent = parent.getParent())
            if (Files.isSymbolicLink(parent)) throw new IOException("Symlinked recorded artifact: " + parent);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing regular recorded artifact: " + path);
        byte[] bytes;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("Recorded JSON exceeds 16 MiB: " + path);
        try {
            Map<String, Object> pin = object("bytes", (long) bytes.length,
                    "sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            require(expected == null || pin.equals(ValueDatasetJson.object(expected)), "Recorded artifact receipt differs: " + path);
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return new Document(parse(json), new Pin(path, pin));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

}