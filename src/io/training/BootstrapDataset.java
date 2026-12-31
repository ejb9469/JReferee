package io.training;

import adjudication.Justice;
import agents.encoding.*;
import agents.evaluation.*;
import agents.execution.*;
import agents.generation.ActionCandidate;
import agents.learning.PolicyValueSearch;
import agents.search.TrainingSearchProfile;
import agents.policy.AdjustmentPolicy;
import agents.policy.AuxiliaryPolicy;
import agents.simulation.Simulator;
import domain.Nation;
import game.*;
import phase.adjustments.AdjustmentProcessor;
import phase.movement.MovementProcessor;
import phase.retreats.RetreatProcessor;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

import static io.training.SelfPlayFiles.object;

/**
 * A complete fresh game with explicit movement bootstrap targets and producer receipts.
 */
public final class BootstrapDataset {

    public static final String SCHEMA           = "jreferee-bootstrap-game-v2";
    public static final String REQUEST_SCHEMA   = "jreferee-bootstrap-game-request-v2";
    public static final String ADJUSTMENT_SCHEMA = "jreferee-bootstrap-game-adjustments-v1";
    public static final String ADJUSTMENT_REQUEST_SCHEMA = "jreferee-bootstrap-game-request-adjustments-v1";

    private BootstrapDataset() { }

    public record Request(Map<String, Object> document, long seed, String split, int round,
                          String protocol, GameEnder gameEnder, PolicyValueSearch.Settings search,
                          Path anchor, Path policy, Path value) {
        public Request {
            document = Map.copyOf(document);
            Objects.requireNonNull(gameEnder, "gameEnder");
            if (seed < 0 || round < 1 || !Set.of("TRAIN", "VALIDATION").contains(split)
                    || !protocol.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid learning game identity");
        }
    }

    public static Request read(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || Files.size(path) > 65536)
            throw new IOException("Invalid learning request file");
        Map<String, Object> row = ValueDatasetJson.parse(Files.readString(path, StandardCharsets.UTF_8));
        Set<String> fields = new HashSet<>(Set.of("schema", "seed", "split", "round", "protocol_sha256",
                "game_ender", "candidates", "iterations", "value_samples", "auxiliary_candidates",
                "exploration", "profile", "anchor", "policy", "value"));
        boolean guided = ADJUSTMENT_REQUEST_SCHEMA.equals(row.get("schema"));
        if (guided) { fields.add("adjustment_policy"); pinned(row, "adjustment_policy"); }
        if (!row.keySet().equals(fields) || !(guided || REQUEST_SCHEMA.equals(row.get("schema"))))
            throw new IOException("Unsupported learning game request");
        double exploration = Double.parseDouble(Objects.toString(row.get("exploration")));
        PolicyValueSearch.Settings settings = new PolicyValueSearch.Settings(
                number(row, "candidates"), number(row, "iterations"), number(row, "value_samples"),
                number(row, "auxiliary_candidates"), exploration,
                TrainingSearchProfile.valueOf(ValueDatasetJson.text(row, "profile")));
        return new Request(row, Long.parseLong(ValueDatasetJson.text(row, "seed")),
                ValueDatasetJson.text(row, "split"), number(row, "round"),
                ValueDatasetJson.text(row, "protocol_sha256"),
                GameEnder.from(ValueDatasetJson.object(row.get("game_ender"))), settings,
                pinned(row, "anchor"), pinned(row, "policy"), pinned(row, "value"));
    }

    private static int number(Map<String, Object> row, String key) {
        return Math.toIntExact(ValueDatasetJson.count(row, key));
    }

    private static Path pinned(Map<String, Object> request, String name) throws IOException {
        var pin = ValueDatasetJson.object(request.get(name));
        if (!pin.keySet().equals(Set.of("file", "bytes", "sha256")))
            throw new IOException("Invalid model receipt: " + name);
        Path file = Path.of(ValueDatasetJson.text(pin, "file"));
        if (!file.isAbsolute() || Files.isSymbolicLink(file) || !Files.isRegularFile(file)
                || Files.size(file) != ValueDatasetJson.count(pin, "bytes")
                || !ValueDatasetJson.hash(file).equals(ValueDatasetJson.text(pin, "sha256")))
            throw new IOException("Learning producer changed: " + file);
        return file;
    }

    public static Game game(GameState state) {
        return Game.fromState(state,
                new MovementProcessor(MovementProcessor.Policy.JUDGE, 1, Justice.SHUFFLE_SEED_DEFAULT),
                new RetreatProcessor(), new AdjustmentProcessor());
    }

    private record Step(GameState before, Map<Nation, ActionCandidate> actions, GameState after) { }

    public static void write(Request request, Path output, Consumer<String> progress) throws IOException {
        AgentModels movement = AgentModels.load(request.anchor(), Optional.of(request.policy()));
        NeuralValueModel value = NeuralValueModel.load(request.value());
        Map<Nation, AdjustmentPolicy> adjustments = request.document().containsKey("adjustment_policy")
                ? AuxiliaryPolicy.all(AdjustmentPolicy.load(pinned(request.document(), "adjustment_policy"))) : Map.of();
        if (!value.bootstrap().orElseThrow(() ->
                        new IllegalArgumentException("Learning requires a bootstrap value snapshot"))
                .protocolSha256().equals(request.protocol()))
            throw new IllegalArgumentException("Value snapshot belongs to another learning protocol");
        PolicyValueSearch search = new PolicyValueSearch(
                movement, value, BootstrapDataset::game, request.gameEnder(), request.search(), adjustments);
        Files.createDirectory(output);
        writeJson(output.resolve("request.json"), request.document());
        Files.writeString(output.resolve("movement-specification.json"), NeuralMovementSpec.toJson(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        Files.writeString(output.resolve("value-specification.json"), NeuralValueEncoding.specificationJson(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        GameState initial = StandardGameFactory.create1901().snapshot();
        Game game = game(initial);
        Simulator simulator = new Simulator();
        List<Step> steps = new ArrayList<>();
        int positions = 0, policies = 0;
        try (BufferedWriter records = Files.newBufferedWriter(output.resolve("positions.jsonl"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            while (!request.gameEnder().ended(game.snapshot(), request.seed())) {
                GameWorkerTasks.checkInterrupted();
                GameState root = game.snapshot();
                request.gameEnder().checkYear(root.moment().year());
                Map<Nation, ActionCandidate> actions;
                long seed = GameRunner.decisionSeed(request.seed(), root.moment(), Nation.ENGLAND, 0);
                if (root instanceof GameState_Movement state) {
                    PolicyValueSearch.Result result = search.search(state, seed);
                    var record = position(positions, state, result);
                    policies += ((List<?>) record.get("policies")).size();
                    records.write(SelfPlayFiles.json(record));
                    records.newLine();
                    records.flush();
                    positions++;
                    actions = result.actions();
                    progress.accept(root.moment() + " positions=" + positions + " policy_roots=" + policies);
                } else {
                    actions = AuxiliaryPolicy.sample(root, request.search().auxiliaryCandidates(),
                            new Random(seed), adjustments);
                }
                GameState next = simulator.advance(game, actions);
                steps.add(new Step(root, Map.copyOf(actions), next));
            }
        }
        Game replay = game(initial);
        for (Step step : steps) {
            GameWorkerTasks.checkInterrupted();
            if (request.gameEnder().ended(replay.snapshot(), request.seed())
                    || !sameState(replay.snapshot(), step.before())
                    || !sameState(simulator.advance(replay, step.actions()), step.after()))
                throw new IOException("Learning game failed replay at " + step.before().moment());
        }
        if (!sameState(replay.snapshot(), game.snapshot())
                || !request.gameEnder().ended(replay.snapshot(), request.seed()) || positions == 0 || policies == 0)
            throw new IOException("Learning game has incomplete targets or replay");
        List<Map<String, Object>> history = steps.stream().map(step -> object(
                "before", SelfPlayRecorder.state(step.before()),
                "orders", step.actions().values().stream().flatMap(action -> action.orders().stream())
                        .map(order -> SelfPlayRecorder.order(step.before(), order)).toList(),
                "after", SelfPlayRecorder.state(step.after()))).toList();
        writeJson(output.resolve("history.json"), object("phases", history,
                "final_state", SelfPlayRecorder.state(game.snapshot())));
        for (String name : List.of("anchor", "policy", "value"))
            pinned(request.document(), name);
        if (!adjustments.isEmpty()) pinned(request.document(), "adjustment_policy");
        Map<String, Object> files = new LinkedHashMap<>();
        for (String name : List.of("request.json", "movement-specification.json",
                "value-specification.json", "positions.jsonl", "history.json"))
            files.put(name, receipt(output.resolve(name)));
        writeJson(output.resolve("manifest.pending"), object(
                "schema", adjustments.isEmpty() ? SCHEMA : ADJUSTMENT_SCHEMA,
                "complete", true, "target_contract", BootstrapEvaluator.ENDING_CONTRACT,
                "discount", 1, "value_estimator", "FRESH_PRODUCT_POPULATION_SAMPLES",
                "policy_target", "SAMPLED_LAMBDA_AVERAGE_SEARCH_POLICY",
                "split", request.split(), "seed", Long.toString(request.seed()), "round", request.round(),
                "protocol_sha256", request.protocol(), "positions", positions, "policy_roots", policies,
                "replay_verified", true, "historical_payloads_opened", false, "evaluation_only", false,
                "game_ender", request.gameEnder().specification(),
                "termination", GameRunner.solo(game.snapshot()) != null ? "SOLO"
                        : request.gameEnder().stochastic() ? "STOCHASTIC_END" : "HORIZON",
                "files", files));
        Files.move(output.resolve("manifest.pending"), output.resolve("manifest.json"),
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static Map<String, Object> position(
            int index, GameState_Movement state, PolicyValueSearch.Result result) {
        var input = new NeuralValueEncoding(state.moment(), state.board());
        List<Map<String, Object>> policies = new ArrayList<>();
        for (Nation nation : NeuralValueEncoding.OUTPUT_NATIONS) {
            PolicyValueSearch.Policy policy = result.policies().get(nation);
            if (policy == null)
                continue;
            MovementEncoding encoding = new MovementEncoding(state, nation);
            NeuralMovementEncoding packed = new NeuralMovementEncoding(encoding.input());
            if (packed.units() == 0)
                continue;
            List<Integer> counts = new ArrayList<>();
            var offsets = packed.optionOffsets();
            for (int unit = 0; unit < packed.units(); unit++)
                counts.add(offsets.get(unit + 1) - offsets.get(unit));
            List<Double> types = new ArrayList<>(List.of(policy.type().playingLambda()));
            types.addAll(policy.type().populationLambdas());
            types.addAll(policy.type().populationProbabilities());
            policies.add(object(
                    "power", packed.power(), "locations", bytes(packed.slotLocations()),
                    "counts", counts, "options", rows(packed.orderFields(), 5),
                    "actions", policy.distribution().candidates().stream()
                            .map(candidate -> encoding.encode(candidate.orders())).toList(),
                    "probabilities", policy.distribution().probabilities(),
                    "type_ids", List.of(policy.type().profileId(), policy.type().outputId()), "types", types,
                    "selected", policy.selected(), "exploration", policy.exploration()));
        }
        List<Map<String, Object>> samples = result.samples().stream().map(sample -> {
            var next = sample.observation();
            var encoded = new NeuralValueEncoding(next.state().moment(), next.state().board());
            Map<String, Object> actions = new TreeMap<>();
            sample.actions().forEach((nation, action) -> actions.put(nation.name(), action));
            return object("actions", actions, "board", rows(encoded.board(), 4),
                    "context", List.of(encoded.phase(), encoded.year()),
                    "termination", next.termination(), "values", values(next.values()),
                    "stopping_weight", next.stoppingWeight(),
                    "continuation", next.continuation().isEmpty() ? List.of() : values(next.continuation()));
        }).toList();
        return object("index", index, "board", rows(input.board(), 4),
                "context", List.of(input.phase(), input.year()), "policies", policies,
                "value_target", values(result.values()), "samples", samples);
    }

    private static List<Double> values(Map<Nation, Double> values) {
        return NeuralValueEncoding.OUTPUT_NATIONS.stream().map(values::get).toList();
    }

    private static List<Integer> bytes(ByteBuffer input) {
        List<Integer> values = new ArrayList<>();
        while (input.hasRemaining())
            values.add(Byte.toUnsignedInt(input.get()));
        return values;
    }

    private static List<List<Integer>> rows(ByteBuffer input, int width) {
        List<Integer> values = bytes(input);
        List<List<Integer>> rows = new ArrayList<>();
        for (int start = 0; start < values.size(); start += width)
            rows.add(List.copyOf(values.subList(start, start + width)));
        return rows;
    }

    private static Map<String, Object> receipt(Path path) throws IOException {
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static boolean sameState(GameState left, GameState right) {
        // Auxiliary states contain processor result objects with identity equality.
        return SelfPlayRecorder.state(left).equals(SelfPlayRecorder.state(right));
    }

    private static void writeJson(Path path, Object value) throws IOException {
        Files.writeString(path, SelfPlayFiles.json(value) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW);
    }

}