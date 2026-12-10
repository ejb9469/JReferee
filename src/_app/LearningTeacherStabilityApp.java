package _app;

import agents.encoding.*;
import agents.evaluation.*;
import agents.execution.*;
import agents.generation.*;
import agents.learning.PolicyValueSearch;
import agents.search.*;
import domain.*;
import game.*;
import io.training.*;
import performance.PerformanceStats;
import phase.UnitId;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Replays saved teacher labels and measures seeded solves on their fixed pools. */
public final class LearningTeacherStabilityApp {
    private static final double TOLERANCE = 1e-12;
    private static final long RNG_MASK = (1L << 48) - 1;

    private LearningTeacherStabilityApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2)
            throw new IllegalArgumentException("Usage: LearningTeacherStabilityApp <request.json> <new-directory>");
        Path requestPath = Path.of(args[0]), output = Path.of(args[1]);
        Map<String, Object> requestPin = receipt(requestPath), request = document(requestPath);
        boolean averaging = "jreferee-teacher-average-request-v1".equals(request.get("schema"));
        require(averaging || "jreferee-teacher-stability-request-v1".equals(request.get("schema")), "Unsupported request");
        String split = averaging ? "TRAIN" : "VALIDATION";
        Path manifestPath = pinned(objectMap(request.get("manifest")));
        Map<String, Object> manifest = document(manifestPath);
        require(BootstrapDataset.SCHEMA.equals(manifest.get("schema"))
                && Boolean.TRUE.equals(manifest.get("complete"))
                && split.equals(manifest.get("split")), "Expected complete " + split + " targets");
        Map<String, Object> files = objectMap(manifest.get("files"));
        Path gamePath = manifestPath.getParent();
        verifyFiles(gamePath, files);
        BootstrapDataset.Request source = BootstrapDataset.read(gamePath.resolve("request.json"));
        require(source.split().equals(split) && source.protocol().equals(request.get("source_protocol_sha256")),
                "Source game belongs to another protocol or split");
        List<Integer> indices = integers(request.get("indices")), budgets = integers(request.get("budgets"));
        int repeats = number(request, "repeats"), base = source.search().iterations();
        require(budgets.equals(averaging ? List.of(base)
                : List.of(base, Math.multiplyExact(base, 4), Math.multiplyExact(base, 16)))
                && budgets.getLast() <= 16384 && repeats >= 2 && repeats <= 16
                && !indices.isEmpty() && indices.size() <= 8
                && new TreeSet<>(indices).stream().toList().equals(indices)
                && indices.getFirst() >= (averaging ? 0 : 1), "Invalid fixed experiment budget");
        Map<Integer, Map<String, Object>> targets = new TreeMap<>();
        try (BufferedReader reader = Files.newBufferedReader(gamePath.resolve("positions.jsonl"), StandardCharsets.UTF_8)) {
            int index = 0;
            for (String line; (line = reader.readLine()) != null; index++) {
                require(line.length() <= ValueDatasetJson.MAX_LINE_CHARACTERS, "Oversized target line");
                if (indices.contains(index)) {
                    Map<String, Object> row = ValueDatasetJson.parse(line);
                    require(number(row, "index") == index, "Target index differs");
                    targets.put(index, row);
                }
            }
        }
        require(targets.keySet().equals(new TreeSet<>(indices)), "Missing selected positions");
        List<Map<String, Object>> states = new ArrayList<>();
        for (Object raw : list(document(gamePath.resolve("history.json")).get("phases"))) {
            Map<String, Object> before = objectMap(objectMap(raw).get("before"));
            if (GamePhase.valueOf(text(objectMap(before.get("moment")), "phase")).isMovement())
                states.add(before);
        }
        require(states.size() == number(manifest, "positions"), "History and target positions differ");
        AgentModels models = AgentModels.load(source.anchor(), Optional.of(source.policy()));
        NeuralValueModel value = NeuralValueModel.load(source.value());
        require(value.bootstrap().orElseThrow().protocolSha256().equals(source.protocol()),
                "Value model belongs to another campaign");
        PolicyValueSearch search = new PolicyValueSearch(models, value, BootstrapDataset::game,
                source.gameEnder(), source.search());
        Files.createDirectory(output);
        List<Map<String, Object>> results = new ArrayList<>();
        for (int index : indices) {
            checkInterrupted();
            results.add(probe(source, value, search, restore(states.get(index)), targets.get(index), budgets, repeats));
        }
        verifyFiles(gamePath, files);
        BootstrapDataset.read(gamePath.resolve("request.json"));
        require(same(receipt(manifestPath), withoutFile(objectMap(request.get("manifest"))))
                && same(receipt(requestPath), requestPin), "Input changed during the experiment");
        Map<String, Object> result = object(
                "schema", averaging ? "jreferee-teacher-average-game-v1" : "jreferee-teacher-stability-game-v1",
                "complete", true, "request", requestPin,
                "game_seed", Long.toString(source.seed()), "protocol_sha256", request.get("protocol_sha256"),
                "source_protocol_sha256", source.protocol(), "target_tolerance", TOLERANCE,
                "budgets", budgets, "repeats", repeats, "positions", results);
        Files.writeString(output.resolve("result.pending"), SelfPlayFiles.json(result) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        document(output.resolve("result.pending"));
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static Map<String, Object> probe(
            BootstrapDataset.Request source, NeuralValueModel value, PolicyValueSearch search,
            GameState_Movement state, Map<String, Object> target, List<Integer> budgets, int repeats) throws Exception {
        int index = number(target, "index");
        require(!source.gameEnder().ended(state, source.seed())
                        && (source.split().equals("TRAIN")
                        || !(state.moment().year() == 1901 && state.moment().gamePhase() == GamePhase.SPRING_MOVEMENT)),
                "Selected position is terminal or an opening");
        NeuralValueEncoding board = new NeuralValueEncoding(state.moment(), state.board());
        require(same(target.get("board"), rows(board.board(), 4))
                && same(target.get("context"), List.of(board.phase(), board.year())), "Saved board differs");
        long decisionSeed = GameRunner.decisionSeed(source.seed(), state.moment(), Nation.ENGLAND, 0);
        PolicyValueSearch.Result original = search.search(state, decisionSeed);
        Map<Nation, Map<String, Object>> saved = new EnumMap<>(Nation.class);
        for (Object raw : list(target.get("policies"))) {
            Map<String, Object> row = objectMap(raw);
            int power = number(row, "power");
            require(power >= 1 && power <= 7, "Invalid saved power");
            Nation nation = NeuralValueEncoding.OUTPUT_NATIONS.get(power - 1);
            require(saved.put(nation, row) == null, "Duplicate saved power");
        }
        Map<Nation, List<ActionCandidate>> pools = new EnumMap<>(Nation.class);
        Map<String, Object> fixedPools = new LinkedHashMap<>();
        double maximumError = 0;
        Random generation = new Random(decisionSeed);
        Set<Nation> trainable = EnumSet.noneOf(Nation.class);
        for (Nation nation : state.aliveNations()) {
            var policy = original.policies().get(nation);
            NeuralSearchType type = source.search().profile().encoding(source.search().profile().population().sample(generation));
            generation.nextLong(); // Collection interleaves type draws and candidate-generation seeds.
            require(type.equals(policy.type()), "Collection type or random-stream derivation changed");
            List<ActionCandidate> candidates = List.copyOf(policy.distribution().candidates());
            pools.put(nation, candidates);
            MovementEncoding encoding = new MovementEncoding(state, nation);
            NeuralMovementEncoding packed = new NeuralMovementEncoding(encoding.input());
            List<List<Integer>> actions = candidates.stream().map(candidate -> encoding.encode(candidate.orders())).toList();
            List<Double> types = new ArrayList<>(List.of(type.playingLambda()));
            types.addAll(type.populationLambdas());
            types.addAll(type.populationProbabilities());
            fixedPools.put(nation.name(), object(
                    "units", packed.units(), "type_ids", List.of(type.profileId(), type.outputId()), "types", types,
                    "actions", actions, "log_priors", candidates.stream().map(candidate ->
                            Double.isFinite(candidate.logPrior()) ? (Object) candidate.logPrior() : "NEGATIVE_INFINITY").toList()));
            if (packed.units() == 0)
                continue;
            trainable.add(nation);
            Map<String, Object> row = saved.get(nation);
            List<Integer> counts = new ArrayList<>();
            var offsets = packed.optionOffsets();
            for (int unit = 0; unit < packed.units(); unit++)
                counts.add(offsets.get(unit + 1) - offsets.get(unit));
            require(row != null && same(row.get("locations"), bytes(packed.slotLocations()))
                            && same(row.get("counts"), counts) && same(row.get("options"), rows(packed.orderFields(), 5))
                            && same(row.get("actions"), actions) && same(row.get("types"), types)
                            && same(row.get("type_ids"), List.of(type.profileId(), type.outputId()))
                            && number(row, "selected") == policy.selected()
                            && Objects.equals(row.get("exploration"), policy.exploration()),
                    "Saved catalog, candidates or type differs at position " + index + " for " + nation);
            maximumError = Math.max(maximumError, distance(row.get("probabilities"), policy.distribution().probabilities()));
        }
        require(!trainable.isEmpty() && trainable.equals(saved.keySet()) && maximumError <= TOLERANCE,
                "Original collection target did not reproduce at position " + index + "; maximum error " + maximumError);
        long originalSeed = generation.nextLong(), evaluatorSeed = decisionSeed ^ 0x3C6EF372FE94F82BL;
        List<Long> seeds = new ArrayList<>(List.of(originalSeed));
        Set<Long> streams = new HashSet<>(Set.of(originalSeed & RNG_MASK));
        for (int repeat = 1; repeat < repeats; repeat++) {
            byte[] digest = digest("jreferee-teacher-stability-seed-v1:" + source.protocol() + ":"
                    + source.seed() + ":" + index + ":" + repeat);
            long seed = ByteBuffer.wrap(digest).getLong() & RNG_MASK;
            require(streams.add(seed), "Solver RNG streams collide");
            seeds.add(seed);
        }
        Game game = BootstrapDataset.game(state);
        BootstrapEvaluator bootstrap = new BootstrapEvaluator(value, BootstrapDataset::game,
                source.gameEnder(), source.search().auxiliaryCandidates(), evaluatorSeed);
        int[] repeatedEvaluations = {0};
        Evaluator evaluator = successor -> {
            checkInterrupted();
            Map<Nation, Double> values = bootstrap.evaluate(successor);
            if (repeatedEvaluations[0] < 16) {
                require(values.equals(bootstrap.evaluate(successor)), "Fixed-seed evaluator is not deterministic");
                repeatedEvaluations[0]++;
            }
            return values;
        };
        JointActionEvaluator trials = JointActionEvaluator.deterministic(game, evaluator, 8192, new PerformanceStats(false));
        String frozenInputs = hash(SelfPlayFiles.json(canonical(object(
                "state", SelfPlayRecorder.state(state), "pools", fixedPools,
                "evaluator_seed", Long.toString(evaluatorSeed), "models", source.document()))));
        List<Map<String, Object>> solves = new ArrayList<>();
        double traceError = 0;
        for (int repeat = 0; repeat < seeds.size(); repeat++) {
            checkInterrupted();
            var solver = source.search().profile().solver(evaluator, new UniformActionGenerator(),
                    source.search().candidates(), budgets.getLast(), seeds.get(repeat), PolicyOutput.AVERAGE);
            List<JointSearchResult> trace = solver.trace(game, pools, budgets, trials);
            List<Map<String, Object>> checkpoints = new ArrayList<>();
            for (int budget = 0; budget < budgets.size(); budget++) {
                JointSearchResult result = trace.get(budget), finalOutput = result.withOutput(PolicyOutput.FINAL);
                List<Map<String, Object>> policies = new ArrayList<>();
                for (Nation nation : trainable) {
                    require(result.results().get(nation).samplesPerCandidate() == budgets.get(budget)
                                    && result.policy(nation, source.search().profile().agentLambda()).candidates().equals(pools.get(nation)),
                            "Solver changed the candidate pool or iteration budget");
                    double recorded = original.policies().get(nation).type().playingLambda();
                    if (repeat == 0 && budget == 0)
                        traceError = Math.max(traceError, distance(saved.get(nation).get("probabilities"),
                                result.policy(nation, recorded).probabilities()));
                    for (double lambda : source.search().profile().population().values())
                        policies.add(object("power", nation.name(), "lambda", lambda, "recorded_lambda", recorded,
                                "units", list(saved.get(nation).get("locations")).size(), "candidates", pools.get(nation).size(),
                                "average", result.policy(nation, lambda).probabilities(),
                                "final", finalOutput.policy(nation, lambda).probabilities(),
                                "temperature", result.temperature(nation, lambda),
                                "mean_values", result.results().get(nation).meanValues()));
                }
                checkpoints.add(object("iterations", budgets.get(budget), "policies", policies));
            }
            require(traceError <= TOLERANCE, "Original trace/checkpoint or deterministic cache changed the target");
            require(game.snapshot().equals(state) && game.getSnapshot() == null && game.processorHistory().isEmpty(),
                    "Search changed its simulation root");
            solves.add(object("repeat", repeat, "solver_seed", Long.toString(seeds.get(repeat)), "checkpoints", checkpoints));
            System.out.println("Position " + index + ": completed solver stream " + (repeat + 1) + "/" + repeats);
        }
        var counts = trials.counts();
        return object("index", index, "state", SelfPlayRecorder.state(state), "fixed_pools", fixedPools,
                "decision_seed", Long.toString(decisionSeed), "evaluator_seed", Long.toString(evaluatorSeed),
                "fixed_inputs_sha256", frozenInputs, "source_target_max_error", maximumError,
                "source_trace_max_error", traceError, "repeated_evaluator_checks", repeatedEvaluations[0],
                "cache", object("requests", counts.requests(), "hits", counts.hits(), "evaluations", counts.evaluations(),
                        "failures", counts.failures(), "evictions", counts.evictions()),
                "solves", solves);
    }

    private static GameState_Movement restore(Map<String, Object> row) {
        Map<String, Object> moment = objectMap(row.get("moment")), board = objectMap(row.get("board"));
        Map<UnitId, Province> units = new LinkedHashMap<>();
        for (Object raw : list(board.get("units"))) {
            Map<String, Object> unit = objectMap(raw);
            Nation nation = Nation.valueOf(text(unit, "power"));
            UnitType type = UnitType.valueOf(text(unit, "type"));
            Province location = Province.valueOf(text(unit, "location"));
            UUID id = UUID.nameUUIDFromBytes(("teacher-stability:" + nation + ":" + type + ":" + location)
                    .getBytes(StandardCharsets.US_ASCII));
            require(units.put(new UnitId(id, nation, type, location), location) == null, "Duplicate unit");
        }
        Map<Province, Nation> centers = new EnumMap<>(Province.class);
        objectMap(board.get("centers")).forEach((location, nation) ->
                centers.put(Province.valueOf(location), Nation.valueOf((String) nation)));
        GameState_Movement state = new GameState_Movement(
                new GameMoment(number(moment, "year"), GamePhase.valueOf(text(moment, "phase"))),
                new BoardState(units, centers));
        require(same(row, SelfPlayRecorder.state(state)), "Restored movement state differs");
        return state;
    }

    private static double distance(Object saved, List<Double> actual) {
        List<?> expected = list(saved);
        require(expected.size() == actual.size(), "Policy dimensions differ");
        double maximum = 0;
        for (int index = 0; index < actual.size(); index++)
            maximum = Math.max(maximum, Math.abs(((Number) expected.get(index)).doubleValue() - actual.get(index)));
        require(Double.isFinite(maximum), "Nonfinite policy difference");
        return maximum;
    }

    private static List<Integer> bytes(ByteBuffer input) {
        List<Integer> values = new ArrayList<>();
        while (input.hasRemaining()) values.add(Byte.toUnsignedInt(input.get()));
        return values;
    }

    private static List<List<Integer>> rows(ByteBuffer input, int width) {
        List<Integer> values = bytes(input);
        List<List<Integer>> result = new ArrayList<>();
        for (int start = 0; start < values.size(); start += width)
            result.add(List.copyOf(values.subList(start, start + width)));
        return result;
    }

    private static void verifyFiles(Path root, Map<String, Object> files) throws IOException {
        require(files.keySet().equals(Set.of("request.json", "movement-specification.json", "value-specification.json",
                "positions.jsonl", "history.json")), "Unexpected source payloads");
        for (String name : files.keySet())
            require(same(receipt(root.resolve(name)), files.get(name)), "Source payload changed: " + name);
    }

    private static Path pinned(Map<String, Object> pin) throws IOException {
        Path path = Path.of(text(pin, "file"));
        require(path.isAbsolute() && same(receipt(path), withoutFile(pin)), "Pinned input changed: " + path);
        return path;
    }

    private static Map<String, Object> withoutFile(Map<String, Object> pin) {
        return object("bytes", pin.get("bytes"), "sha256", pin.get("sha256"));
    }

    private static Map<String, Object> receipt(Path path) throws IOException {
        require(Files.isRegularFile(path) && !Files.isSymbolicLink(path), "Missing regular file: " + path);
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static Map<String, Object> document(Path path) throws IOException {
        receipt(path);
        require(Files.size(path) <= 16 * 1024 * 1024, "JSON document exceeds its bound");
        return ValueDatasetJson.parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List<?> result)) throw new IllegalArgumentException("Expected JSON array");
        return result;
    }

    private static List<Integer> integers(Object value) {
        return list(value).stream().map(item ->
                Math.toIntExact(ValueDatasetJson.count(object("value", item), "value"))).toList();
    }

    private static Map<String, Object> objectMap(Object value) { return ValueDatasetJson.object(value); }
    private static String text(Map<String, Object> row, String key) { return ValueDatasetJson.text(row, key); }
    private static int number(Map<String, Object> row, String key) { return Math.toIntExact(ValueDatasetJson.count(row, key)); }
    private static boolean same(Object a, Object b) {
        return ValueDatasetJson.parse(SelfPlayFiles.json(object("value", a)))
                .equals(ValueDatasetJson.parse(SelfPlayFiles.json(object("value", b))));
    }
    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> ordered = new TreeMap<>();
            for (var entry : map.entrySet()) {
                require(entry.getKey() instanceof String, "Invalid JSON object key");
                ordered.put((String) entry.getKey(), canonical(entry.getValue()));
            }
            return ordered;
        }
        if (value instanceof List<?> values)
            return values.stream().map(LearningTeacherStabilityApp::canonical).toList();
        return value;
    }
    private static byte[] digest(String text) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }
    private static String hash(String text) throws Exception { return HexFormat.of().formatHex(digest(text)); }
    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Teacher stability check cancelled");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}