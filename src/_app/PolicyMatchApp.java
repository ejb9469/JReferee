package _app;

import domain.Constants;

import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import domain.Nation;
import game.GameMoment;
import game.GameEnder;
import game.StandardGameFactory;
import io.json.JsonReader;
import io.training.*;
import misc.scoring.ScoringSystem;
import phase.movement.MovementProcessor;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

import static io.training.SelfPlayFiles.object;

/**
 * Paired comparisons with fixed opponents and rotating focal powers.
 * Independent policy/value comparisons and explicitly labeled joint learners.
 * Uncertainty uses complete power rotations.
 */
public final class PolicyMatchApp {


    // Schedule and statistics \\

    public static final String SCHEMA = "jreferee-policy-match-v1";
    public static final String ENDING_SCHEMA = "jreferee-policy-match-v2";
    public static final int MAX_ROTATIONS = 32;

    public enum Side { REFERENCE, CANDIDATE }
    private enum Kind { POLICY, VALUE, POLICY_VALUE, LEARNER_SNAPSHOTS }

    public record Match(int pair, int rotation, Nation power, long seed, Side side) { }

    public record Comparison(
            double referenceMean, double candidateMean, double meanDelta,
            List<Double> rotationDeltas, OptionalDouble standardError
    ) {
        public Comparison {
            rotationDeltas = List.copyOf(rotationDeltas);
            Objects.requireNonNull(standardError, "standardError");
        }
    }

    private PolicyMatchApp() { }

    public static List<Match> schedule(int rotations, long firstSeed) {

        if (rotations < 1 || rotations > MAX_ROTATIONS)
            throw new IllegalArgumentException("Rotations must be 1.." + MAX_ROTATIONS);
        Nation[] powers = Nation.values();
        int pairs = rotations * powers.length;
        Math.addExact(firstSeed, pairs - 1L);
        List<Match> result = new ArrayList<>();
        for (int pair = 0; pair < pairs; pair++)
            for (int leg = 0; leg < 2; leg++)
                result.add(new Match(pair, pair / powers.length, powers[pair % powers.length],
                        Math.addExact(firstSeed, pair),
                        (pair + leg) % 2 == 0 ? Side.REFERENCE : Side.CANDIDATE));
        return List.copyOf(result);

    }

    /**
     * Inputs contain one focal-seat score per pair, in complete rotation order.
     * Use seven powers for the overall comparison and one for a per-power series.
     */
    public static Comparison compare(
            double[] reference, double[] candidate, int powersPerRotation
    ) {

        if (powersPerRotation != 1 && powersPerRotation != Nation.values().length)
            throw new IllegalArgumentException("Expected one or seven powers per rotation");
        if (reference.length == 0 || reference.length != candidate.length
                || reference.length % powersPerRotation != 0
                || reference.length / powersPerRotation > MAX_ROTATIONS)
            throw new IllegalArgumentException("Expected complete paired rotations");
        double[] deltas = new double[reference.length / powersPerRotation];
        for (int pair = 0; pair < reference.length; pair++) {
            for (double score : new double[]{reference[pair], candidate[pair]})
                if (!Double.isFinite(score) || score < 0 || score > 1)
                    throw new IllegalArgumentException("SoS rewards must be finite and in [0,1]");
            deltas[pair / powersPerRotation] +=
                    (candidate[pair] - reference[pair]) / powersPerRotation;
        }
        return new Comparison(
                Arrays.stream(reference).average().orElseThrow(),
                Arrays.stream(candidate).average().orElseThrow(),
                Arrays.stream(deltas).average().orElseThrow(),
                Arrays.stream(deltas).boxed().toList(),
                deltas.length < 2 ? OptionalDouble.empty()
                        : OptionalDouble.of(PolicyProposalBenchmarkApp.estimate(deltas).standardError()));

    }


    // Launcher \\

    public static void main(String[] args) throws Exception {

        if (args.length == 2 && args[0].equals("--verify")) {
            print(verify(Path.of(args[1]), System.out::println));
            return;
        }
        if (args.length > 0 && args[0].equals("--pair")) {
            if (args.length != 13)
                throw new IllegalArgumentException(
                        "Usage: PolicyMatchApp --pair <pair-index> <plan-sha256> <10 policy-match arguments>");
            int pair = Integer.parseInt(args[1]);
            String hash = args[2];
            args = Arrays.copyOfRange(args, 3, args.length);
            GameRunner.Options reference = reference(args, false);
            runPair(Path.of(args[9]), reference, candidate(args, false, reference),
                    Integer.parseInt(args[8]), pair, hash, System.out::println);
            return;
        }
        boolean values = args.length > 0 && args[0].equals("--value");
        if (args.length != (values ? 11 : 10))
            throw new IllegalArgumentException(
                    "Usage: PolicyMatchApp <value-model.bin|baseline> <anchor.bin> "
                            + "<reference-gru.bin> <candidate-gru.bin> <ending-rule> "
                            + "<candidates> <iterations> <first-pair-seed> <rotations> <new-directory>"
                            + "\n   or: PolicyMatchApp --value <reference-value.bin> <candidate-value.bin> "
                            + "<anchor.bin> <shared-gru.bin> <ending-rule> "
                            + "<candidates> <iterations> <first-pair-seed> <rotations> <new-directory>"
                            + "\n   or: PolicyMatchApp --verify <directory>");
        if (values)
            args = Arrays.copyOfRange(args, 1, args.length);
        long seed = Long.parseLong(args[7]);
        int rotations = Integer.parseInt(args[8]);
        Path directory = Path.of(args[9]);
        preflight(directory, rotations, seed);
        GameRunner.Options reference = reference(args, values);
        AgentSettings base = reference.agents().get(Nation.ENGLAND);
        AgentSettings candidate = candidate(args, values, reference);

        String kind = values ? "VALUE" : "POLICY";
        System.out.println("BEGIN PAIRED " + kind + " MATCH");
        System.out.println("Reference: " + base);
        System.out.println("Candidate: " + candidate);
        System.out.println("Rotations=" + rotations + "; pairs=" + rotations * 7
                + "; games=" + rotations * 14 + "; ending=" + reference.gameEnder().specification());
        System.out.println("A year limit is an artificial cutoff, not an agreed draw.");
        System.out.println("Evaluation only: no training cache, historical TEST access or promotion.");
        long started = System.nanoTime();
        print(run(directory, reference, candidate, rotations, values, System.out::println));
        System.out.printf(Locale.ROOT, "Elapsed seconds: %.3f%n", (System.nanoTime() - started) / 1e9);
        System.out.println("END PAIRED " + kind + " MATCH");

    }

    static GameRunner.Options reference(String[] args, boolean values) throws IOException {
        return SelfPlayGameApp.options(
                args[0], Path.of(args[values ? 2 : 1]), Path.of(args[values ? 3 : 2]),
                GameEnder.parse(args[4]), Integer.parseInt(args[5]), Integer.parseInt(args[6]),
                Long.parseLong(args[7]));
    }

    static AgentSettings candidate(String[] args, boolean values, GameRunner.Options reference)
            throws IOException {
        AgentSettings base = reference.agents().get(Nation.ENGLAND);
        return values ? base.withValueModel(NeuralValueModel.load(Path.of(args[1])))
                : new AgentSettings(
                base.method(), base.candidateLimit(), base.iterations(), base.rolloutCount(),
                base.rolloutLimit(), base.output(), base.rootGenerator(), base.rolloutGenerator(),
                Optional.of(AgentModels.load(Path.of(args[1]), Optional.of(Path.of(args[3])))),
                base.valueModel());
    }

    static void print(String text) {
        Map<String, Object> report = ValueDatasetJson.parse(text);
        Map<String, Object> overall = ValueDatasetJson.object(report.get("overall"));
        System.out.println("Paired final SoS: " + SelfPlayFiles.json(overall));
        System.out.println("Endings: " + SelfPlayFiles.json(report.get("endings")));
        System.out.println("LEARNER_SNAPSHOTS".equals(report.get("comparison"))
                ? "Positive delta favors the trained snapshot against six frozen opponents."
                : "Positive delta favors the candidate against six reference agents.");
        System.out.println("Score contract: " + report.get("score_semantics") + "; no strength promotion.");
    }


    // Fixed configuration and persistent execution \\

    public static String run(
            Path directory, GameRunner.Options reference, AgentSettings candidate,
            int rotations, Consumer<String> progress
    ) throws IOException {
        return run(directory, reference, candidate, rotations, false, progress);
    }

    public static String runValue(
            Path directory, GameRunner.Options reference, AgentSettings candidate,
            int rotations, Consumer<String> progress
    ) throws IOException {
        return run(directory, reference, candidate, rotations, true, progress);
    }

    private static String run(
            Path directory, GameRunner.Options reference, AgentSettings candidate,
            int rotations, boolean values, Consumer<String> progress
    ) throws IOException {

        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(progress, "progress");
        Map<String, Object> plan = prepare(directory, reference, candidate, rotations, values);
        Map<String, Object> planReceipt = receipt(directory.resolve("plan.json"));
        List<Match> matches = schedule(rotations, reference.seed());
        List<Map<String, Object>> rows = new ArrayList<>();
        try (BufferedWriter journal = Files.newBufferedWriter(directory.resolve("games.jsonl"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            for (Match match : matches) {
                Map<String, Object> row = play(directory, reference, reference.agents().get(Nation.ENGLAND),
                        candidate, plan, match,
                        rows.size(), matches.size(), progress);
                rows.add(row);
                journal.write(SelfPlayFiles.json(row) + "\n");
                journal.flush();
                verified(match, row, rows.size(), matches.size(), progress);
            }
        }
        return publish(directory, pending(directory, plan, rows, planReceipt, progress));

    }

    static Map<String, Object> prepare(
            Path directory, GameRunner.Options reference, AgentSettings candidate, int rotations, boolean values
    ) throws IOException {
        preflight(directory, rotations, reference.seed());
        Map<String, Object> plan = plan(reference, candidate, rotations, values);
        Files.createDirectory(directory);
        Files.createDirectory(directory.resolve("archives"));
        write(directory.resolve("plan.json"), plan);
        return plan;
    }

    static Map<String, Object> prepareJoint(
            Path directory, GameRunner.Options reference, AgentSettings candidate, int rotations
    ) throws IOException {
        return prepareLearning(directory, reference, reference.agents().get(Nation.ENGLAND),
                candidate, rotations, Kind.POLICY_VALUE);
    }

    static Map<String, Object> prepareComparison(
            Path directory, GameRunner.Options opponents, AgentSettings initial, AgentSettings trained, int rotations
    ) throws IOException {
        return prepareLearning(directory, opponents, initial, trained, rotations, Kind.LEARNER_SNAPSHOTS);
    }

    private static Map<String, Object> prepareLearning(
            Path directory, GameRunner.Options opponents, AgentSettings reference, AgentSettings candidate,
            int rotations, Kind kind
    ) throws IOException {
        preflight(directory, rotations, opponents.seed());
        Map<String, Object> plan = plan(opponents, reference, candidate, rotations, kind);
        Files.createDirectory(directory);
        Files.createDirectory(directory.resolve("archives"));
        Files.createDirectory(directory.resolve("workers"));
        write(directory.resolve("plan.json"), plan);
        return plan;
    }

    private static Map<String, Object> plan(
            GameRunner.Options reference, AgentSettings candidate, int rotations, boolean values
    ) {
        return plan(reference, candidate, rotations, values ? Kind.VALUE : Kind.POLICY);
    }

    private static Map<String, Object> plan(
            GameRunner.Options reference, AgentSettings candidate, int rotations, Kind kind
    ) {
        return plan(reference, reference.agents().get(Nation.ENGLAND), candidate, rotations, kind);
    }

    private static Map<String, Object> plan(
            GameRunner.Options reference, AgentSettings focalReference, AgentSettings candidate,
            int rotations, Kind kind
    ) {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(focalReference, "focalReference");
        Objects.requireNonNull(candidate, "candidate");
        AgentSettings base = reference.agents().get(Nation.ENGLAND);
        if (reference.scoring() != ScoringSystem.SUM_OF_SQUARES
                || reference.movementPolicy() != MovementProcessor.Policy.JUDGE
                || reference.agents().values().stream().anyMatch(seat -> !seat.equals(base)))
            throw new IllegalArgumentException("The control must have seven identical SoS/JUDGE agents");
        if (kind == Kind.LEARNER_SNAPSHOTS)
            checkSeats(SelfPlayRecorder.settings(base), SelfPlayRecorder.settings(focalReference), Kind.POLICY_VALUE);
        else if (!focalReference.equals(base))
            throw new IllegalArgumentException("The reference seat must match the control");
        checkSeats(SelfPlayRecorder.settings(focalReference), SelfPlayRecorder.settings(candidate), kind);
        base.createEvaluator(reference, 0);
        focalReference.createEvaluator(reference, 0);
        candidate.createEvaluator(reference, 0);
        List<Match> matches = schedule(rotations, reference.seed());
        Map<String, Object> plan = object(
                "schema", reference.gameEnder().stochastic() ? ENDING_SCHEMA : SCHEMA, "evaluation_only", true,
                "design", kind == Kind.LEARNER_SNAPSHOTS
                        ? "PAIRED_INITIAL_VS_TRAINED_WITH_SIX_FROZEN_OPPONENTS"
                        : "PAIRED_ONE_CANDIDATE_VS_SIX_REFERENCE",
                "rotations", rotations, "first_pair_seed", Long.toString(reference.seed()),
                "scoring", reference.scoring().name(),
                "movement_policy", reference.movementPolicy().name(),
                "adjudication_trials", reference.adjudicationTrials(),
                "adjudication_seed", Long.toString(reference.adjudicationSeed()),
                "ruleset_id", reference.rulesetId(),
                "initial_state", SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot()),
                "reference_seat", SelfPlayRecorder.settings(focalReference),
                "candidate_seat", SelfPlayRecorder.settings(candidate));
        if (kind == Kind.LEARNER_SNAPSHOTS)
            plan.put("opponent_seat", SelfPlayRecorder.settings(base));
        plan.putAll(reference.gameEnder().fields());
        if (kind != Kind.POLICY)
            plan.put("comparison", kind.name());
        plan.put("schedule", matches.stream().map(match -> scheduled(plan, match)).toList());
        return plan;
    }

    private static Map<String, Object> play(
            Path directory, GameRunner.Options reference, AgentSettings focalReference, AgentSettings candidate,
            Map<String, Object> plan, Match match, int index, int count, Consumer<String> progress
    ) throws IOException {
        Map<String, Object> scheduled = scheduled(plan, match);
        Path archive = directory.resolve(ValueDatasetJson.text(scheduled, "directory"));
        Map<Nation, AgentSettings> seats = new EnumMap<>(reference.agents());
        seats.put(match.power(), match.side() == Side.CANDIDATE ? candidate : focalReference);
        GameRunner.Options options = new GameRunner.Options(
                reference.gameEnder(), match.seed(), reference.scoring(), reference.movementPolicy(),
                reference.adjudicationTrials(), reference.adjudicationSeed(), seats);
        String label = label(match, index + 1, count);
        progress.accept(label + " seed=" + match.seed());
        GameMoment[] moment = {null};
        SelfPlayRecorder.run(archive, UUID.fromString(ValueDatasetJson.text(scheduled, "game_id")),
                StandardGameFactory.create1901().snapshot(), options, decision -> {
                    if (!decision.state().moment().equals(moment[0])) {
                        moment[0] = decision.state().moment();
                        progress.accept(label + ": " + moment[0]);
                    }
                });
        return audit(directory, plan, match);
    }

    private static String label(Match match, int ordinal, int count) {
        return "Game " + ordinal + "/" + count + " pair=" + match.pair()
                + " power=" + match.power() + " side=" + match.side();
    }

    private static void verified(
            Match match, Map<String, Object> row, int ordinal, int count, Consumer<String> progress
    ) {
        progress.accept("Replay verified: " + label(match, ordinal, count)
                + " ending=" + row.get("termination") + " focal_sos=" + row.get("focal_sos"));
    }


    // Pair jobs use the complete experiment's schedule and role identities. \\

    static Path pairDirectory(Path directory, int pair) {
        if (pair < 0 || pair >= MAX_ROTATIONS * Nation.values().length)
            throw new IllegalArgumentException("Invalid pair index: " + pair);
        return directory.resolve(String.format(Locale.ROOT, "workers/pair-%05d", pair));
    }

    static void runPair(
            Path directory, GameRunner.Options reference, AgentSettings candidate,
            int rotations, int pair, String planHash, Consumer<String> progress
    ) throws IOException {
        runPair(directory, reference, candidate, rotations, pair, planHash, progress, false);
    }

    static void runPair(
            Path directory, GameRunner.Options reference, AgentSettings candidate,
            int rotations, int pair, String planHash, Consumer<String> progress, boolean joint
    ) throws IOException {
        runPair(directory, reference, reference.agents().get(Nation.ENGLAND), candidate,
                rotations, pair, planHash, progress, joint ? Kind.POLICY_VALUE : Kind.POLICY);
    }

    static void runComparisonPair(
            Path directory, GameRunner.Options opponents, AgentSettings initial, AgentSettings trained,
            int rotations, int pair, String planHash, Consumer<String> progress
    ) throws IOException {
        runPair(directory, opponents, initial, trained, rotations, pair, planHash, progress, Kind.LEARNER_SNAPSHOTS);
    }

    private static void runPair(
            Path directory, GameRunner.Options reference, AgentSettings focalReference, AgentSettings candidate,
            int rotations, int pair, String planHash, Consumer<String> progress, Kind kind
    ) throws IOException {
        Objects.requireNonNull(progress, "progress");
        Map<String, Object> expected = plan(reference, focalReference, candidate, rotations, kind);
        List<Match> matches = schedule(rotations, reference.seed());
        if (pair < 0 || pair >= matches.size() / 2)
            throw new IllegalArgumentException("Pair is outside the planned schedule");
        Map<String, Object> plan = pinnedPlan(directory, planHash);
        if (!same(plan, expected))
            throw new IOException("Pair inputs differ from the fixed match plan");
        Path worker = pairDirectory(directory, pair);
        if (!Files.isDirectory(worker) || !Files.isDirectory(directory.resolve("archives")))
            throw new NoSuchFileException("Pair output parents are missing: " + worker);
        if (Files.exists(worker.resolve("pair.json"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(worker.resolve("pair.pending"), LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(worker.toString());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int index = pair * 2; index < pair * 2 + 2; index++) {
            Match match = matches.get(index);
            Map<String, Object> row = play(directory, reference, focalReference, candidate, plan, match,
                    index, matches.size(), progress);
            rows.add(row);
            verified(match, row, index + 1, matches.size(), progress);
        }
        pinnedPlan(directory, planHash);
        write(worker.resolve("pair.pending"), pairReport(pair, planHash, rows));
        Files.move(worker.resolve("pair.pending"), worker.resolve("pair.json"),
                StandardCopyOption.ATOMIC_MOVE);
        progress.accept("Completed pair " + pair);
    }

    private static Map<String, Object> pinnedPlan(Path directory, String hash) throws IOException {
        if (hash == null || !hash.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Expected a plan SHA-256");
        return ValueDatasetJson.parse(read(directory, "plan.json", object(
                "plan.json", object("bytes", Files.size(directory.resolve("plan.json")), "sha256", hash))));
    }

    private static Map<String, Object> pairReport(int pair, String hash, List<Map<String, Object>> rows) {
        return object("schema", "jreferee-policy-match-pair-v1", "complete", true,
                "pair", pair, "plan_sha256", hash, "games", rows);
    }

    static List<Map<String, Object>> pairRows(
            byte[] bytes, Map<String, Object> plan, int pair, String planHash
    ) throws IOException {
        Map<String, Object> result = ValueDatasetJson.parse(text(bytes));
        if (!(result.get("games") instanceof List<?> games) || games.size() != 2)
            throw new IOException("Expected two completed games for pair " + pair);
        List<Map<String, Object>> rows = games.stream().map(ValueDatasetJson::object).toList();
        if (!same(result, pairReport(pair, planHash, rows)))
            throw new IOException("Pair completion receipt differs: " + pair);
        List<Match> matches = schedule(Math.toIntExact(ValueDatasetJson.count(plan, "rotations")),
                Long.parseLong(ValueDatasetJson.text(plan, "first_pair_seed")));
        if (pair < 0 || pair >= matches.size() / 2)
            throw new IOException("Pair is outside the fixed schedule");
        for (int leg = 0; leg < 2; leg++) {
            Map<String, Object> row = rows.get(leg);
            for (var field : scheduled(plan, matches.get(pair * 2 + leg)).entrySet())
                if (!same(row.get(field.getKey()), field.getValue()))
                    throw new IOException("Pair game differs from planned " + field.getKey());
        }
        return rows;
    }

    static Map<String, Object> pending(
            Path directory, Map<String, Object> plan, List<Map<String, Object>> rows,
            Map<String, Object> planReceipt, Consumer<String> progress
    ) throws IOException {
        Map<String, Object> files = object(
                "plan.json", planReceipt, "games.jsonl", receipt(directory.resolve("games.jsonl")));
        Map<String, Object> report = report(plan, rows, files);
        write(directory.resolve("manifest.pending"), report);
        progress.accept("Checking the complete plan, journal and replay receipts before publication.");
        check(directory, report, progress);
        return report;
    }

    static String publish(Path directory, Map<String, Object> report) throws IOException {
        if (!same(report, ValueDatasetJson.parse(text(bytes(directory.resolve("manifest.pending"))))))
            throw new IOException("Pending completion marker changed during readback");
        Files.move(directory.resolve("manifest.pending"), directory.resolve("manifest.json"),
                StandardCopyOption.ATOMIC_MOVE);
        return SelfPlayFiles.json(report);

    }

    private static void preflight(Path directory, int rotations, long seed) throws IOException {
        Objects.requireNonNull(directory, "directory");
        schedule(rotations, seed);
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(directory.toString());
        Path parent = directory.toAbsolutePath().normalize().getParent();
        if (parent == null || !Files.isDirectory(parent))
            throw new NoSuchFileException("Output parent must already exist: " + parent);
    }

    private static Kind comparison(Map<String, Object> plan) {
        if (!plan.containsKey("comparison"))
            return Kind.POLICY;
        Kind kind = Kind.valueOf(ValueDatasetJson.text(plan, "comparison"));
        if (kind == Kind.POLICY)
            throw new IllegalArgumentException("Unknown match comparison");
        return kind;
    }

    private static void checkSeats(
            Map<String, Object> reference, Map<String, Object> candidate, Kind kind
    ) {

        Map<String, Object> left = new LinkedHashMap<>(reference);
        Map<String, Object> right = new LinkedHashMap<>(candidate);
        if (kind == Kind.POLICY_VALUE || kind == Kind.LEARNER_SNAPSHOTS) {
            for (Map<String, Object> seat : List.of(left, right)) {
                Object auxiliary = seat.remove("adjustment_policy");
                if (auxiliary != null) {
                    var identity = ValueDatasetJson.object(auxiliary);
                    if (!identity.keySet().equals(Set.of("schema", "sha256", "sampling"))
                            || !agents.policy.AdjustmentPolicy.SCHEMA.equals(identity.get("schema"))
                            || !agents.policy.AdjustmentPolicy.SAMPLING.equals(identity.get("sampling"))
                            || !ValueDatasetJson.text(identity, "sha256").matches("[0-9a-f]{64}")
                            || !agents.evaluation.BootstrapEvaluator.GUIDED_NAME.equals(seat.get("evaluator")))
                        throw new IllegalArgumentException("Invalid guided adjustment seat");
                    seat.put("evaluator", agents.evaluation.BootstrapEvaluator.NAME);
                }
            }
        }
        boolean values = kind == Kind.VALUE;
        if (kind == Kind.LEARNER_SNAPSHOTS
                && !agents.evaluation.BootstrapEvaluator.NAME.equals(left.get("evaluator")))
            throw new IllegalArgumentException("Both learner snapshots must use the bootstrap evaluator");
        if (kind == Kind.POLICY_VALUE || kind == Kind.LEARNER_SNAPSHOTS) {
            if (left.remove("value_model") == null || right.remove("value_model") == null
                    || !Set.of("NEURAL_YEAR_END_WITH_EXACT_SOLO_CUTOFF",
                    agents.evaluation.BootstrapEvaluator.NAME).contains(left.remove("evaluator"))
                    || !agents.evaluation.BootstrapEvaluator.NAME.equals(right.remove("evaluator")))
                throw new IllegalArgumentException("Joint learning comparisons require an explicit bootstrap candidate");
        }
        String field = values ? "value_model" : "movement_models";
        if (values && (left.get(field) == null || right.get(field) == null))
            throw new IllegalArgumentException("Value comparisons require two neural models");
        Map<String, Object> a = ValueDatasetJson.object(left.remove(field));
        Map<String, Object> b = ValueDatasetJson.object(right.remove(field));
        if (!"DIL_PIKL".equals(reference.get("method")) || !same(left, right))
            throw new IllegalArgumentException(values
                    ? "Only the neural value may differ; keep movement artifacts and budgets fixed"
                    : "Only the proposal may differ; keep anchor, value and budgets fixed");
        if (values) {
            Set<String> keys = Set.of("model_sha256", "checkpoint_sha256", "dataset_fingerprint");
            if (!"NEURAL_YEAR_END_WITH_EXACT_SOLO_CUTOFF".equals(reference.get("evaluator"))
                    || !a.keySet().equals(keys) || !b.keySet().equals(keys)
                    || List.of(a, b).stream().flatMap(model -> model.values().stream())
                    .anyMatch(value -> !(value instanceof String hash) || !hash.matches("[0-9a-f]{64}")))
                throw new IllegalArgumentException("Value comparisons require two loaded neural model identities");
            return;
        }
        if (!a.keySet().equals(b.keySet()) || !Objects.equals(a.get("anchor"), b.get("anchor")))
            throw new IllegalArgumentException("Only the proposal may differ; keep anchor, value and budgets fixed");
        if (!a.isEmpty() && (!a.keySet().equals(Set.of("anchor", "gru", "checkpoint", "dataset"))
                || !"COHERENT_GRU_HYBRID".equals(reference.get("root_generator"))))
            throw new IllegalArgumentException("Learned comparisons require loaded GRU artifact identities");

    }

    private static Map<String, Object> header(Map<String, Object> plan, Match match) {
        Map<String, Object> seats = new LinkedHashMap<>();
        for (Nation power : Nation.values())
            seats.put(power.name(), power == match.power()
                    ? plan.get(match.side() == Side.CANDIDATE ? "candidate_seat" : "reference_seat")
                    : plan.getOrDefault("opponent_seat", plan.get("reference_seat")));
        Map<String, Object> result = object("seats", seats, "initial_state", plan.get("initial_state"),
                "game_seed", Long.toString(match.seed()));
        GameEnder gameEnder = GameEnder.fromFields(plan);
        for (String key : List.of(gameEnder.stochastic() ? "game_ender" : "last_year", "scoring", "movement_policy",
                "adjudication_trials", "adjudication_seed", "ruleset_id"))
            result.put(key, plan.get(key));
        Kind kind = comparison(plan);
        String domain = plan.get("schema") + (kind == Kind.POLICY ? "" : ":" + kind.name());
        UUID id = UUID.nameUUIDFromBytes((domain + ":" + match.power() + ":" + match.side()
                + ":" + SelfPlayFiles.json(result)).getBytes(StandardCharsets.UTF_8));
        result.put("game_id", id.toString());
        return result;
    }

    private static Map<String, Object> scheduled(Map<String, Object> plan, Match match) {
        return object("pair", match.pair(), "rotation", match.rotation(), "power", match.power().name(),
                "game_seed", Long.toString(match.seed()), "side", match.side().name(),
                "game_id", header(plan, match).get("game_id"),
                "directory", String.format(Locale.ROOT, "archives/pair-%05d-%s",
                        match.pair(), match.side().name().toLowerCase(Locale.ROOT)));
    }


    // Replay and report readback \\

    private static Map<String, Object> audit(
            Path directory, Map<String, Object> plan, Match match
    ) throws IOException {

        Map<String, Object> row = scheduled(plan, match);
        Path archive = directory.resolve(ValueDatasetJson.text(row, "directory"));
        SelfPlayFiles.Snapshot snapshot = SelfPlayFiles.snapshot(archive);
        SelfPlayDataset.GameExample game = SelfPlayDataset.open(archive);
        if (!snapshot.fingerprint().equals(game.fingerprint()))
            throw new IOException("Archive changed during replay: " + archive);
        Map<String, Object> recorded = ValueDatasetJson.parse(snapshot.run());
        for (var expected : header(plan, match).entrySet())
            if (!same(expected.getValue(), recorded.get(expected.getKey())))
                throw new IOException("Archive differs from planned " + expected.getKey() + ": " + archive);
        Map<Nation, Integer> centers = game.outcome().centerCounts();
        Optional<Nation> winner = Optional.ofNullable(GameRunner.solo(game.finalState()));
        row.putAll(object("archive_sha256", game.fingerprint(), "logical_key", game.logicalKey(),
                "phases", game.phases().size(), "final_year", game.finalState().moment().year(),
                "final_phase", game.finalState().moment().gamePhase().name(),
                "termination", game.outcome().termination().name(),
                "winner", winner.map(Enum::name).orElse(null),
                "focal_centers", centers.get(match.power()),
                "focal_sos", ScoringSystem.SUM_OF_SQUARES.rewards(centers).get(match.power())));
        return row;

    }

    public static String verify(Path directory, Consumer<String> progress) throws IOException {
        Objects.requireNonNull(progress, "progress");
        Map<String, Object> manifest = ValueDatasetJson.parse(
                text(bytes(directory.resolve("manifest.json"))));
        check(directory, manifest, progress);
        return SelfPlayFiles.json(manifest);
    }

    private static void check(
            Path directory, Map<String, Object> manifest, Consumer<String> progress
    ) throws IOException {

        Map<String, Object> files = ValueDatasetJson.object(manifest.get("files"));
        if (!files.keySet().equals(Set.of("plan.json", "games.jsonl")))
            throw new IOException("Unexpected match payloads");
        Map<String, Object> plan = ValueDatasetJson.parse(read(directory, "plan.json", files));
        Kind kind = comparison(plan);
        if (!(GameEnder.fromFields(plan).stochastic() ? ENDING_SCHEMA : SCHEMA).equals(plan.get("schema"))
                || !Boolean.TRUE.equals(plan.get("evaluation_only"))
                || !(kind == Kind.LEARNER_SNAPSHOTS
                ? "PAIRED_INITIAL_VS_TRAINED_WITH_SIX_FROZEN_OPPONENTS"
                : "PAIRED_ONE_CANDIDATE_VS_SIX_REFERENCE").equals(plan.get("design"))
                || plan.containsKey("opponent_seat") != (kind == Kind.LEARNER_SNAPSHOTS)
                || !"SUM_OF_SQUARES".equals(plan.get("scoring")) || !"JUDGE".equals(plan.get("movement_policy"))
                || !same(plan.get("initial_state"),
                SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot())))
            throw new IOException("Unsupported match plan");
        checkSeats(ValueDatasetJson.object(plan.get("reference_seat")),
                ValueDatasetJson.object(plan.get("candidate_seat")), kind);
        if (kind == Kind.LEARNER_SNAPSHOTS)
            checkSeats(ValueDatasetJson.object(plan.get("opponent_seat")),
                    ValueDatasetJson.object(plan.get("reference_seat")), Kind.POLICY_VALUE);
        int rotations = Math.toIntExact(ValueDatasetJson.count(plan, "rotations"));
        List<Match> matches = schedule(rotations, Long.parseLong(ValueDatasetJson.text(plan, "first_pair_seed")));
        if (!same(plan.get("schedule"), matches.stream().map(match -> scheduled(plan, match)).toList()))
            throw new IOException("Incomplete or changed power rotation");
        String journal = read(directory, "games.jsonl", files);
        if (!journal.endsWith("\n"))
            throw new IOException("Truncated match journal");
        List<Map<String, Object>> rows = journal.lines().map(ValueDatasetJson::parse).toList();
        if (rows.size() != matches.size())
            throw new IOException("Missing or extra matched games");
        for (int index = 0; index < matches.size(); index++) {
            Map<String, Object> actual = audit(directory, plan, matches.get(index));
            if (!same(rows.get(index), actual))
                throw new IOException("Game changed after its recorded replay: " + matches.get(index));
            progress.accept("Readback verified: " + actual.get("directory"));
        }
        if (!same(manifest, report(plan, rows, files)))
            throw new IOException("Match summary differs from the paired game results");

    }

    private static Map<String, Object> report(
            Map<String, Object> plan, List<Map<String, Object>> rows, Map<String, Object> files
    ) {

        int pairs = rows.size() / 2;
        int rotations = Math.toIntExact(ValueDatasetJson.count(plan, "rotations"));
        double[] reference = new double[pairs], candidate = new double[pairs];
        List<Map<String, Object>> comparisons = new ArrayList<>();
        for (int pair = 0; pair < pairs; pair++) {
            Map<String, Object> first = rows.get(pair * 2), second = rows.get(pair * 2 + 1);
            boolean controlFirst = Side.REFERENCE.name().equals(first.get("side"));
            Map<String, Object> a = controlFirst ? first : second, b = controlFirst ? second : first;
            reference[pair] = number(a, "focal_sos");
            candidate[pair] = number(b, "focal_sos");
            comparisons.add(object("pair", pair, "rotation", pair / 7, "power", a.get("power"),
                    "game_seed", a.get("game_seed"), "reference_sos", reference[pair],
                    "candidate_sos", candidate[pair], "delta_sos", candidate[pair] - reference[pair],
                    "reference_termination", a.get("termination"), "candidate_termination", b.get("termination")));
        }
        Map<String, Object> powers = new LinkedHashMap<>();
        for (Nation power : Nation.values()) {
            double[] a = new double[rotations], b = new double[rotations];
            for (int rotation = 0; rotation < rotations; rotation++) {
                a[rotation] = reference[rotation * 7 + power.ordinal()];
                b[rotation] = candidate[rotation * 7 + power.ordinal()];
            }
            powers.put(power.name(), summary(compare(a, b, 1)));
        }
        Map<String, Object> endings = new LinkedHashMap<>();
        for (Side side : Side.values()) {
            List<Map<String, Object>> games = rows.stream().filter(row -> side.name().equals(row.get("side"))).toList();
            endings.put(side.name(), object("games", games.size(),
                    "solo_games", games.stream().filter(row -> "SOLO".equals(row.get("termination"))).count(),
                    "cutoff_games", games.stream().filter(row -> "ARTIFICIAL_CUTOFF".equals(row.get("termination"))).count(),
                    "focal_solo_wins", games.stream().filter(row -> row.get("power").equals(row.get("winner"))).count()));
            if (GameEnder.fromFields(plan).stochastic())
                ValueDatasetJson.object(endings.get(side.name())).put("stochastic_games",
                        games.stream().filter(row -> "RULE_LIMIT".equals(row.get("termination"))).count());
            if (comparison(plan) == Kind.LEARNER_SNAPSHOTS)
                ValueDatasetJson.object(endings.get(side.name())).put("opponent_solo_wins",
                        games.stream().filter(row -> row.get("winner") != null
                                && !row.get("power").equals(row.get("winner"))).count());
        }
        Map<String, Object> result = object("schema", plan.get("schema"), "complete", true, "evaluation_only", true,
                "rotations", rotations, "pairs", pairs, "games", rows.size(),
                "score_semantics", GameEnder.fromFields(plan).stochastic()
                        ? "FINAL_SOS_UNDER_" + GameEnder.fromFields(plan).specification().get("rule")
                        : "FINAL_SOS_INCLUDING_EXPLICIT_YEAR_LIMIT_CUTOFFS",
                "uncertainty_unit", "COMPLETE_SEVEN_POWER_ROTATION",
                "overall", summary(compare(reference, candidate, 7)), "by_power", powers,
                "endings", endings, "comparisons", comparisons, "files", files,
                "training_performed", false, "test_opened", false,
                "cache_created", false, "promotion_performed", false);
        if (comparison(plan) != Kind.POLICY)
            result.put("comparison", comparison(plan).name());
        return result;

    }

    private static Map<String, Object> summary(Comparison comparison) {
        return object("reference_mean", comparison.referenceMean(), "candidate_mean", comparison.candidateMean(),
                "mean_delta", comparison.meanDelta(), "rotation_deltas", comparison.rotationDeltas(),
                "standard_error", comparison.standardError().isPresent()
                        ? comparison.standardError().getAsDouble() : null);
    }


    // Small-file handoff \\

    static boolean same(Object a, Object b) {
        return Objects.equals(JsonReader.read(SelfPlayFiles.json(a)), JsonReader.read(SelfPlayFiles.json(b)));
    }

    private static double number(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof Number value) || !Double.isFinite(value.doubleValue()))
            throw new IllegalArgumentException("Expected finite number: " + key);
        return value.doubleValue();
    }

    static Map<String, Object> receipt(Path path) throws IOException {
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static String read(Path directory, String name, Map<String, Object> files) throws IOException {
        byte[] bytes = bytes(directory.resolve(name));
        Map<String, Object> expected = ValueDatasetJson.object(files.get(name));
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (bytes.length != ValueDatasetJson.count(expected, "bytes")
                    || !hash.equals(ValueDatasetJson.text(expected, "sha256")))
                throw new IOException("Match payload changed: " + name);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
        return text(bytes);
    }

    static byte[] bytes(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(4 * 1024 * 1024 + 1);
            if (bytes.length > 4 * 1024 * 1024)
                throw new IOException("Match metadata exceeds 4 MiB: " + path);
            return bytes;
        }
    }

    static String text(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    static void write(Path path, Map<String, Object> value) throws IOException {
        Files.writeString(path, SelfPlayFiles.json(value) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

}