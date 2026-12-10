package _app;

import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import agents.policy.GruMovementPolicy;
import domain.Nation;
import game.*;
import io.training.*;
import misc.scoring.ScoringSystem;
import performance.AgentPerformance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Checks fixed deployment pools and plays a paired search-iteration comparison. */
public final class LearningIterationMatchApp {
    private static final List<String> ARMS = List.of("BASE", "MORE");
    private static final List<String> MODELS = List.of("anchor", "policy", "value", "opponent_policy", "opponent_value");
    private static final List<String> PAYLOADS = List.of("manifest.json", "run.json", "phases.jsonl", "outcome.json");
    private static final String PAIR = "jreferee-iteration-match-pair-v1";
    private static final double TOLERANCE = 1e-12;

    private LearningIterationMatchApp() { }

    private record Request(Path path, Map<String, Object> row, int pair, Nation power, long seed,
                           GameEnder ending, int candidates, Map<String, Integer> iterations,
                           Map<String, Path> models) { }

    public static void main(String[] args) throws Exception {
        require(args.length == 3 && Set.of("--probe", "--pair", "--verify").contains(args[0]),
                "Usage: LearningIterationMatchApp --probe|--pair|--verify <request.json> <directory>");
        boolean probe = args[0].equals("--probe");
        Request request = read(Path.of(args[1]), probe);
        Path output = Path.of(args[2]);
        Map<String, GameRunner.Options> options = options(request);
        if (probe) {
            probe(request, output, options);
            return;
        }
        if (args[0].equals("--verify")) {
            verify(request, output, "result.json", options);
            System.out.println("Verified iteration pair " + request.pair());
            return;
        }
        Files.createDirectory(output);
        for (String arm : order(request.pair())) {
            GameMoment[] moment = {null};
            SelfPlayRecorder.run(output.resolve(arm), gameId(request, arm),
                    StandardGameFactory.create1901().snapshot(), options.get(arm), decision -> {
                        if (!decision.state().moment().equals(moment[0])) {
                            moment[0] = decision.state().moment();
                            System.out.println(arm + " " + request.power() + " " + moment[0]);
                        }
                    });
        }
        List<Map<String, Object>> games = new ArrayList<>();
        Map<String, Object> files = new LinkedHashMap<>();
        for (String arm : ARMS) {
            games.add(audit(request, output, arm, options.get(arm)));
            for (String name : PAYLOADS)
                files.put(arm + "/" + name, PolicyMatchApp.receipt(output.resolve(arm).resolve(name)));
        }
        Map<String, Object> result = identity(request, PAIR);
        result.putAll(object("replay_verified", true, "seat_contract", contract(options),
                "arm_order", order(request.pair()), "games", games, "files", files));
        PolicyMatchApp.write(output.resolve("result.pending"), result);
        verify(request, output, "result.pending", options);
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static Request read(Path path, boolean probe) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 65536,
                "Invalid iteration request file");
        Map<String, Object> row = ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(path)));
        Set<String> fields = new HashSet<>(List.of("schema", "evaluation_only", "protocol_sha256",
                "source_protocol_sha256", "pair", "rotations", "power", "game_seed", "game_ender",
                "candidates", "iterations", "anchor", "policy", "value", "opponent_policy", "opponent_value"));
        if (probe) fields.add("archive");
        require(row.keySet().equals(fields) && Boolean.TRUE.equals(row.get("evaluation_only"))
                && (probe ? "jreferee-iteration-probe-request-v1" : "jreferee-iteration-match-request-v1")
                .equals(row.get("schema")), "Invalid iteration request");
        for (String key : List.of("protocol_sha256", "source_protocol_sha256"))
            require(ValueDatasetJson.text(row, key).matches("[0-9a-f]{64}"), "Invalid protocol hash");
        int pair = number(row, "pair"), rotations = number(row, "rotations"), candidates = number(row, "candidates");
        long seed = Long.parseLong(ValueDatasetJson.text(row, "game_seed"));
        Nation power = Nation.valueOf(ValueDatasetJson.text(row, "power"));
        require(rotations >= 2 && rotations <= 32 && pair >= 0 && pair < rotations * 7
                && (!probe || pair < 14) && power == Nation.values()[pair % 7]
                && seed >= 0 && candidates >= 2 && candidates <= 256, "Invalid iteration schedule");
        Map<String, Object> budgets = ValueDatasetJson.object(row.get("iterations"));
        require(budgets.keySet().equals(new HashSet<>(ARMS)), "Missing iteration arm");
        Map<String, Integer> iterations = new LinkedHashMap<>();
        for (String arm : ARMS) {
            int budget = number(budgets, arm);
            require(budget >= 2 && budget <= 10000, "Invalid iteration budget");
            iterations.put(arm, budget);
        }
        require(iterations.get("MORE") >= iterations.get("BASE"), "Longer-search budget decreased");
        Map<String, Path> models = new LinkedHashMap<>();
        for (String role : MODELS)
            models.put(role, pinned(row.get(role)));
        return new Request(path, row, pair, power, seed,
                GameEnder.from(ValueDatasetJson.object(row.get("game_ender"))),
                candidates, Map.copyOf(iterations), Map.copyOf(models));
    }

    private static Path pinned(Object raw) throws IOException {
        Map<String, Object> pin = ValueDatasetJson.object(raw);
        require(pin.keySet().equals(Set.of("file", "bytes", "sha256")), "Invalid model receipt");
        Path file = Path.of(ValueDatasetJson.text(pin, "file"));
        require(file.isAbsolute() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && Files.size(file) <= 64L * 1024 * 1024, "Invalid model path");
        require(PolicyMatchApp.same(PolicyMatchApp.receipt(file),
                object("bytes", pin.get("bytes"), "sha256", pin.get("sha256"))), "Frozen model changed: " + file);
        return file;
    }

    private static Map<String, GameRunner.Options> options(Request request) throws IOException {
        Map<String, Path> paths = request.models();
        GameRunner.Options opponents = SelfPlayGameApp.options(paths.get("opponent_value").toString(),
                paths.get("anchor"), paths.get("opponent_policy"), request.ending(),
                request.candidates(), request.iterations().get("BASE"), request.seed());
        AgentModels models = AgentModels.load(paths.get("anchor"), Optional.of(paths.get("policy")));
        require(models.proposal().orElseThrow() instanceof GruMovementPolicy policy && policy.typeConditioned(),
                "Expected a type-conditioned focal policy");
        NeuralValueModel value = NeuralValueModel.load(paths.get("value"));
        require(value.bootstrap().isPresent() && value.bootstrap().orElseThrow().protocolSha256()
                .equals(request.row().get("source_protocol_sha256")), "Value belongs to another campaign");
        AgentSettings base = opponents.agents().get(Nation.ENGLAND);
        Map<String, GameRunner.Options> result = new LinkedHashMap<>();
        for (String arm : ARMS) {
            AgentSettings focal = new AgentSettings(base.method(), base.candidateLimit(), request.iterations().get(arm),
                    base.rolloutCount(), base.rolloutLimit(), base.output(), base.rootGenerator(), base.rolloutGenerator(),
                    Optional.of(models), Optional.of(value));
            Map<Nation, AgentSettings> seats = new EnumMap<>(opponents.agents());
            seats.put(request.power(), focal);
            GameRunner.Options options = new GameRunner.Options(opponents.gameEnder(), opponents.seed(), opponents.scoring(),
                    opponents.movementPolicy(), opponents.adjudicationTrials(), opponents.adjudicationSeed(), seats);
            focal.createEvaluator(options, 0);
            result.put(arm, options);
        }
        return result;
    }

    private static void probe(Request request, Path output, Map<String, GameRunner.Options> options) throws Exception {
        Map<String, Object> pin = ValueDatasetJson.object(request.row().get("archive"));
        Path archive = Path.of(ValueDatasetJson.text(pin, "directory"));
        require(archive.isAbsolute() && Files.isDirectory(archive, LinkOption.NOFOLLOW_LINKS),
                "Invalid probe archive directory");
        checkArchive(archive, pin);
        SelfPlayDataset.GameExample saved = SelfPlayDataset.open(archive);
        require(saved.fingerprint().equals(pin.get("archive_sha256")) && saved.logicalKey().equals(pin.get("logical_key"))
                        && saved.id().toString().equals(pin.get("game_id"))
                        && saved.configuration().equals(SelfPlayDataset.configuration(options.get("BASE")))
                        && PolicyMatchApp.same(SelfPlayRecorder.state(saved.initial()),
                        SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot())),
                "Probe archive differs from the frozen baseline");
        List<Integer> nonopening = new ArrayList<>();
        for (int index = 1; index < saved.phases().size(); index++) {
            GameState state = saved.phases().get(index).state();
            if (state instanceof GameState_Movement && state.aliveNations().contains(request.power()))
                nonopening.add(index);
        }
        require(!nonopening.isEmpty(), "Probe archive has no living non-opening movement");
        Set<Integer> selected = new LinkedHashSet<>(List.of(0, nonopening.getFirst(), nonopening.getLast()));
        List<Map<String, Object>> positions = new ArrayList<>();
        for (int index : selected) {
            SelfPlayDataset.Phase phase = saved.phases().get(index);
            GameState state = phase.state();
            List<SelfPlayDataset.Decision> recorded = phase.decisions().stream()
                    .filter(decision -> decision.power() == request.power()).toList();
            require(recorded.size() == 1, "Missing or duplicate focal probe decision");
            SelfPlayDataset.Decision original = recorded.getFirst();
            Map<String, AgentDecision> decisions = new LinkedHashMap<>();
            for (String arm : ARMS) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Iteration probe cancelled");
                GameRunner.Options config = options.get(arm);
                Game game = config.createGame(state);
                long search = GameRunner.decisionSeed(request.seed(), state.moment(), request.power(), 0);
                long rollout = GameRunner.decisionSeed(request.seed(), state.moment(), request.power(), 1);
                long selection = GameRunner.decisionSeed(request.seed(), state.moment(), request.power(), 2);
                require(original.searchSeed() == search && original.rolloutSeed() == rollout
                        && original.selectionSeed() == selection, "Probe random streams differ");
                AgentDecision decision = config.agents().get(request.power()).decide(
                        game, request.power(), config, search, rollout, selection, AgentPerformance.disabled());
                require(game.snapshot().equals(state) && game.getSnapshot() == null && game.processorHistory().isEmpty(),
                        "Probe search changed its simulation root");
                require(decision.searchResult().orElseThrow().samplesPerCandidate() == request.iterations().get(arm),
                        "Probe search used a different iteration budget");
                decisions.put(arm, decision);
            }
            AgentDecision base = decisions.get("BASE"), more = decisions.get("MORE");
            require(base.pools().equals(original.pools()) && base.pools().equals(more.pools()),
                    "Candidate actions, order, sources or anchor priors changed");
            double error = Math.max(distance(base.distribution().probabilities(), original.policy().probabilities()),
                    distance(base.searchResult().orElseThrow().meanValues(), original.search().orElseThrow().meanValues()));
            require(error <= TOLERANCE && base.selectedIndex() == original.selectedIndex(),
                    "Recorded baseline decision did not reproduce; error=" + error);
            Map<String, Object> left = SelfPlayRecorder.decision(base), right = SelfPlayRecorder.decision(more);
            require(PolicyMatchApp.same(left.get("type"), right.get("type")), "Deployment conditioning changed");
            Map<String, Object> counts = new LinkedHashMap<>();
            for (Nation power : Nation.values())
                if (base.pools().containsKey(power)) counts.put(power.name(), base.pools().get(power).size());
            double tv = 0;
            for (int action = 0; action < base.distribution().probabilities().size(); action++)
                tv += Math.abs(base.distribution().probabilities().get(action) - more.distribution().probabilities().get(action)) / 2;
            positions.add(object("phase_index", index, "state", SelfPlayRecorder.state(state), "type", left.get("type"),
                    "pools_sha256", hash(left.get("pools")), "candidate_counts", counts,
                    "candidate_pools_identical", true, "source_max_error", error,
                    "search_seed", left.get("search_seed"), "rollout_seed", left.get("rollout_seed"),
                    "selection_seed", left.get("selection_seed"), "base_policy", left.get("policy"),
                    "more_policy", right.get("policy"), "base_selected", base.selectedIndex(),
                    "more_selected", more.selectedIndex(), "policy_tv", tv,
                    "samples_per_candidate", request.iterations()));
            System.out.println("Probe " + request.pair() + " " + request.power() + " " + state.moment());
        }
        checkArchive(archive, pin);
        read(request.path(), true);
        Map<String, Object> result = identity(request, "jreferee-iteration-probe-v1");
        result.putAll(object("archive", pin, "source_replay_verified", true, "baseline_reproduced", true,
                "candidate_pools_identical", true, "tolerance", TOLERANCE,
                "selection", "OPENING_AND_FIRST_LAST_ALIVE_NONOPENING_MOVEMENTS", "positions", positions));
        Files.createDirectory(output);
        PolicyMatchApp.write(output.resolve("result.pending"), result);
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static void checkArchive(Path path, Map<String, Object> pin) throws IOException {
        require(pin.keySet().equals(Set.of("directory", "files", "archive_sha256", "logical_key", "game_id")),
                "Invalid probe archive receipt");
        Map<String, Object> files = ValueDatasetJson.object(pin.get("files"));
        require(files.keySet().equals(new HashSet<>(PAYLOADS)), "Unexpected probe archive payloads");
        for (String name : PAYLOADS)
            require(PolicyMatchApp.same(files.get(name), PolicyMatchApp.receipt(path.resolve(name))),
                    "Probe archive changed: " + name);
    }

    private static double distance(List<Double> left, List<Double> right) {
        require(left.size() == right.size(), "Probe policy or values have different sizes");
        double result = 0;
        for (int index = 0; index < left.size(); index++)
            result = Math.max(result, Math.abs(left.get(index) - right.get(index)));
        return result;
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            map.forEach((key, item) -> result.put((String) key, canonical(item)));
            return result;
        }
        return value instanceof List<?> list ? list.stream().map(LearningIterationMatchApp::canonical).toList() : value;
    }

    private static String hash(Object value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(SelfPlayFiles.json(canonical(value)).getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, Object> identity(Request request, String schema) throws IOException {
        return object("schema", schema, "complete", true, "evaluation_only", true,
                "protocol_sha256", request.row().get("protocol_sha256"), "pair", request.pair(),
                "rotation", request.pair() / 7, "power", request.power().name(), "game_seed", Long.toString(request.seed()),
                "request", PolicyMatchApp.receipt(request.path()));
    }

    private static List<String> order(int pair) {
        return pair % 2 == 0 ? ARMS : ARMS.reversed();
    }

    private static Map<String, Object> seats(GameRunner.Options options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Nation power : Nation.values())
            result.put(power.name(), SelfPlayRecorder.settings(options.agents().get(power)));
        return result;
    }

    private static Map<String, Object> contract(Map<String, GameRunner.Options> options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String arm : ARMS) result.put(arm, seats(options.get(arm)));
        return result;
    }

    private static UUID gameId(Request request, String arm) {
        return UUID.nameUUIDFromBytes((PAIR + ":" + request.row().get("protocol_sha256")
                + ":" + request.pair() + ":" + arm).getBytes(StandardCharsets.US_ASCII));
    }

    private static Map<String, Object> audit(Request request, Path output, String arm, GameRunner.Options options)
            throws IOException {
        Path path = output.resolve(arm);
        SelfPlayFiles.Snapshot snapshot = SelfPlayFiles.snapshot(path);
        SelfPlayDataset.GameExample game = SelfPlayDataset.open(path);
        require(snapshot.fingerprint().equals(game.fingerprint()), "Archive changed during replay");
        Map<String, Object> expected = object("game_id", gameId(request, arm).toString(),
                "game_seed", Long.toString(request.seed()), "seats", seats(options),
                "initial_state", SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot()),
                "scoring", options.scoring().name(), "movement_policy", options.movementPolicy().name(),
                "adjudication_trials", options.adjudicationTrials(), "adjudication_seed", Long.toString(options.adjudicationSeed()),
                "ruleset_id", options.rulesetId(), "type_assignment", "PAPER_PROFILE_BY_ROOT_PHASE",
                "seed_derivation", "GameRunner-v1:search=0,rollout=1,selection=2");
        expected.putAll(options.gameEnder().fields());
        Map<String, Object> recorded = ValueDatasetJson.parse(snapshot.run());
        for (var entry : expected.entrySet())
            require(PolicyMatchApp.same(entry.getValue(), recorded.get(entry.getKey())),
                    "Archive differs from assigned " + entry.getKey());
        Map<Nation, Integer> centers = game.outcome().centerCounts();
        Nation winner = GameRunner.solo(game.finalState());
        return object("arm", arm, "archive_sha256", game.fingerprint(), "logical_key", game.logicalKey(),
                "phases", game.phases().size(), "final_year", game.finalState().moment().year(),
                "final_phase", game.finalState().moment().gamePhase().name(),
                "termination", game.outcome().termination().name(), "winner", winner == null ? null : winner.name(),
                "focal_centers", centers.get(request.power()),
                "focal_sos", ScoringSystem.SUM_OF_SQUARES.rewards(centers).get(request.power()));
    }

    private static void verify(Request request, Path output, String filename, Map<String, GameRunner.Options> options)
            throws IOException {
        Map<String, Object> result = ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(output.resolve(filename))));
        for (var entry : identity(request, PAIR).entrySet())
            require(PolicyMatchApp.same(entry.getValue(), result.get(entry.getKey())), "Pair identity differs");
        require(Boolean.TRUE.equals(result.get("replay_verified"))
                && PolicyMatchApp.same(result.get("seat_contract"), contract(options))
                && PolicyMatchApp.same(result.get("arm_order"), order(request.pair())), "Pair seats or order differ");
        Map<String, Object> files = ValueDatasetJson.object(result.get("files"));
        require(files.size() == ARMS.size() * PAYLOADS.size(), "Unexpected pair payload count");
        List<Map<String, Object>> games = new ArrayList<>();
        for (String arm : ARMS) {
            for (String name : PAYLOADS)
                require(PolicyMatchApp.same(files.get(arm + "/" + name),
                        PolicyMatchApp.receipt(output.resolve(arm).resolve(name))), "Pair archive changed");
            games.add(audit(request, output, arm, options.get(arm)));
        }
        require(PolicyMatchApp.same(result.get("games"), games), "Pair outcomes did not reproduce");
        read(request.path(), false);
    }

    private static int number(Map<String, Object> row, String name) {
        return Math.toIntExact(ValueDatasetJson.count(row, name));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}