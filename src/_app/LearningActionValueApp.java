package _app;

import agents.evaluation.BootstrapEvaluator;
import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import agents.generation.*;
import agents.policy.GruMovementPolicy;
import agents.search.PaperSearchProfile;
import agents.simulation.Simulator;
import contracts.OrderForm;
import domain.*;
import game.*;
import game.record.*;
import io.GameHistoryJson;
import io.training.*;
import performance.AgentPerformance;
import phase.UnitId;
import phase.adjustments.WaiveOrder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Fresh paired action values with the frozen bootstrap target and continuation seats. */
public final class LearningActionValueApp {
    private static final List<String> ARMS = List.of("BASE", "MORE");
    private static final List<String> MODELS = List.of("anchor", "policy", "value", "opponent_policy", "opponent_value");
    private static final List<String> ARCHIVE = List.of("manifest.json", "run.json", "phases.jsonl", "outcome.json");
    private static final List<String> PAYLOADS = List.of("transitions.jsonl", "history.json");
    private static final String SCHEMA = "jreferee-action-value";
    private static final double TOLERANCE = 1e-12;

    private LearningActionValueApp() { }

    private record Request(Path path, Map<String, Object> row, Nation power, long seed,
                           GameEnder ending, int candidates, int more, int iterations,
                           Map<String, Path> models) { }

    public static void main(String[] args) throws Exception {
        require(args.length == 3 && Set.of("--prepare", "--sample", "--verify").contains(args[0]),
                "Usage: LearningActionValueApp --prepare|--sample|--verify <request.json> <directory>");
        boolean prepare = args[0].equals("--prepare"), replay = args[0].equals("--verify");
        Request request = read(Path.of(args[1]), prepare);
        Path output = Path.of(args[2]);
        Map<String, GameRunner.Options> options = options(request);
        if (prepare) {
            prepare(request, output, options);
            return;
        }
        Map<String, Object> roots = document(pinned(request.row().get("roots")));
        require((SCHEMA + "-roots-v1").equals(roots.get("schema"))
                && same(roots.get("protocol_sha256"), request.row().get("protocol_sha256"))
                && same(roots.get("pair"), request.row().get("pair"))
                && request.power().name().equals(roots.get("power")), "Prepared root identity differs");
        List<Map<String, Object>> selected = list(roots.get("roots")).stream().map(LearningActionValueApp::map)
                .filter(row -> number(row, "phase_index") == number(request.row(), "phase_index")).toList();
        require(selected.size() == 1, "Missing or duplicate prepared movement root");
        Map<String, Object> root = selected.getFirst();
        if (replay) {
            verify(request, output, "result.json", options.get("BASE"), root);
            System.out.println("Verified action-value sample " + request.row().get("job"));
            return;
        }
        Files.createDirectory(output);
        Map<String, Object> result = identity(request, SCHEMA + "-sample-v1");
        result.putAll(measure(request, output, options.get("BASE"), root, false));
        result.put("files", files(output));
        result.put("replay_verified", true);
        PolicyMatchApp.write(output.resolve("result.pending"), result);
        verify(request, output, "result.pending", options.get("BASE"), root);
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static Request read(Path path, boolean prepare) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 65536, "Invalid request file");
        Map<String, Object> row = document(path);
        Set<String> fields = new HashSet<>(List.of("schema", "evaluation_only", "protocol_sha256",
                "source_protocol_sha256", "pair", "power", "game_seed", "game_ender", "candidates",
                "more_candidates", "iterations", "anchor", "policy", "value", "opponent_policy", "opponent_value"));
        fields.addAll(prepare ? List.of("archive", "probe", "candidate_protocol_sha256")
                : List.of("roots", "phase_index", "repeat", "job"));
        require(row.keySet().equals(fields) && Boolean.TRUE.equals(row.get("evaluation_only"))
                        && (SCHEMA + (prepare ? "-prepare-request-v1" : "-sample-request-v1")).equals(row.get("schema")),
                "Invalid action-value request");
        for (String key : List.of("protocol_sha256", "source_protocol_sha256"))
            require(text(row, key).matches("[0-9a-f]{64}"), "Invalid protocol hash");
        int pair = number(row, "pair"), candidates = number(row, "candidates");
        int more = number(row, "more_candidates"), iterations = number(row, "iterations");
        Nation power = Nation.valueOf(text(row, "power"));
        long seed = Long.parseLong(text(row, "game_seed"));
        require(pair >= 0 && pair < 14 && power == Nation.values()[pair % 7] && seed >= 0
                        && candidates >= 2 && more >= candidates && more <= 256 && iterations >= 2 && iterations <= 10000,
                "Invalid assignment or frozen budgets");
        if (!prepare)
            require(number(row, "phase_index") >= 0 && number(row, "repeat") >= 0 && number(row, "repeat") < 8
                    && number(row, "job") >= 0 && number(row, "job") < 336, "Sample exceeds the fixed workload");
        pinned(row.get(prepare ? "probe" : "roots"));
        Map<String, Path> models = new LinkedHashMap<>();
        for (String role : MODELS) models.put(role, pinned(row.get(role)));
        return new Request(path, row, power, seed, GameEnder.from(map(row.get("game_ender"))),
                candidates, more, iterations, Map.copyOf(models));
    }

    private static Map<String, GameRunner.Options> options(Request request) throws IOException {
        var paths = request.models();
        GameRunner.Options opponents = SelfPlayGameApp.options(paths.get("opponent_value").toString(),
                paths.get("anchor"), paths.get("opponent_policy"), request.ending(),
                request.candidates(), request.iterations(), request.seed());
        AgentModels models = AgentModels.load(paths.get("anchor"), Optional.of(paths.get("policy")));
        require(models.proposal().orElseThrow() instanceof GruMovementPolicy policy && policy.typeConditioned(),
                "Expected a type-conditioned focal policy");
        NeuralValueModel value = NeuralValueModel.load(paths.get("value"));
        require(value.bootstrap().orElseThrow().protocolSha256().equals(request.row().get("source_protocol_sha256")),
                "Value belongs to another campaign");
        AgentSettings base = opponents.agents().get(Nation.ENGLAND);
        Map<String, GameRunner.Options> result = new LinkedHashMap<>();
        for (String arm : ARMS) {
            AgentSettings focal = new AgentSettings(base.method(), arm.equals("BASE") ? request.candidates() : request.more(),
                    request.iterations(), base.rolloutCount(), request.candidates(), base.output(),
                    base.rootGenerator(), base.rolloutGenerator(), Optional.of(models), Optional.of(value));
            Map<Nation, AgentSettings> seats = new EnumMap<>(opponents.agents());
            seats.put(request.power(), focal);
            var config = new GameRunner.Options(opponents.gameEnder(), opponents.seed(), opponents.scoring(),
                    opponents.movementPolicy(), opponents.adjudicationTrials(), opponents.adjudicationSeed(), seats);
            focal.createEvaluator(config, 0);
            result.put(arm, config);
        }
        return result;
    }

    private static AgentDecision decide(GameRunner.Options options, GameState state, Nation power) {
        Game game = options.createGame(state);
        AgentSettings settings = options.agents().get(power);
        AgentDecision decision = settings.decide(game, power, options,
                GameRunner.decisionSeed(options.seed(), state.moment(), power, 0),
                GameRunner.decisionSeed(options.seed(), state.moment(), power, 1),
                GameRunner.decisionSeed(options.seed(), state.moment(), power, 2), AgentPerformance.disabled());
        require(game.snapshot().equals(state) && game.getSnapshot() == null && game.processorHistory().isEmpty(),
                "Decision changed its root");
        require(decision.settings().equals(settings) && decision.power() == power
                        && (settings.priorPhase(state) ? decision.searchResult().isEmpty()
                        : decision.searchResult().orElseThrow().samplesPerCandidate() == settings.iterations()),
                "Decision budget differs");
        return decision;
    }

    private static void prepare(Request request, Path output, Map<String, GameRunner.Options> options) throws IOException {
        Map<String, Object> pin = map(request.row().get("archive"));
        Path archive = Path.of(text(pin, "directory"));
        checkArchive(archive, pin);
        SelfPlayDataset.GameExample saved = SelfPlayDataset.open(archive);
        require(saved.fingerprint().equals(pin.get("archive_sha256")) && saved.logicalKey().equals(pin.get("logical_key"))
                        && saved.id().toString().equals(pin.get("game_id"))
                        && saved.configuration().equals(SelfPlayDataset.configuration(options.get("BASE"))),
                "Source evaluation archive differs");
        Map<String, Object> probe = document(pinned(request.row().get("probe")));
        require("jreferee-candidate-probe-v1".equals(probe.get("schema")) && Boolean.TRUE.equals(probe.get("complete"))
                        && same(probe.get("archive"), pin) && same(probe.get("pair"), request.row().get("pair"))
                        && same(probe.get("power"), request.power().name())
                        && same(probe.get("game_seed"), Long.toString(request.seed()))
                        && same(probe.get("protocol_sha256"), request.row().get("candidate_protocol_sha256")),
                "Previous probe identity differs");
        List<Integer> living = new ArrayList<>();
        for (int i = 1; i < saved.phases().size(); i++) {
            GameState state = saved.phases().get(i).state();
            if (state instanceof GameState_Movement && state.aliveNations().contains(request.power())) living.add(i);
        }
        require(!living.isEmpty(), "Missing later movement roots");
        Set<Integer> indices = new TreeSet<>(List.of(0, living.getFirst(), living.getLast()));
        List<Map<String, Object>> roots = new ArrayList<>();
        double error = 0;
        for (int index : indices) {
            var phase = saved.phases().get(index);
            GameState state = phase.state();
            List<Map<String, Object>> matches = list(probe.get("positions")).stream().map(LearningActionValueApp::map)
                    .filter(row -> number(row, "phase_index") == index && Boolean.TRUE.equals(row.get("movement"))).toList();
            require(matches.size() == 1 && same(matches.getFirst().get("state"), SelfPlayRecorder.state(state)),
                    "Previous movement probe differs");
            Map<String, Object> expected = matches.getFirst(), actions = new LinkedHashMap<>(), ids = new LinkedHashMap<>();
            var original = phase.decisions().stream().filter(d -> d.power() == request.power()).findFirst().orElseThrow();
            for (String arm : ARMS) {
                AgentDecision decision = decide(options.get(arm), state, request.power());
                if (arm.equals("BASE")) {
                    require(decision.pools().equals(original.pools()) && decision.selectedIndex() == original.selectedIndex(),
                            "Archived baseline actions did not reproduce");
                    error = Math.max(error, distance(original.policy().probabilities(), decision.distribution().probabilities()));
                    error = Math.max(error, distance(original.search().orElseThrow().meanValues(),
                            decision.searchResult().orElseThrow().meanValues()));
                }
                String key = arm.toLowerCase(Locale.ROOT);
                error = Math.max(error, distance(list(expected.get(key + "_policy")), decision.distribution().probabilities()));
                require(same(expected.get(key + "_trace"), trace(decision)), "Previous decision trace did not reproduce");
                for (var entry : decision.pools().entrySet()) {
                    var recorded = map(map(map(expected.get("pools")).get(entry.getKey().name())).get(key));
                    var pool = entry.getValue();
                    require(same(recorded, object("action_ids", pool.stream().map(a -> actionId(state, a)).toList(),
                                    "sources", pool.stream().map(a -> a.source().name()).toList(),
                                    "log_priors", pool.stream().map(a -> Double.isFinite(a.logPrior()) ? a.logPrior() : "-Infinity").toList())),
                            "Previous candidate pool did not reproduce");
                }
                actions.put(arm, orders(state, decision.selected()));
                ids.put(arm, actionId(state, decision.selected()));
            }
            require(error <= TOLERANCE, "Previous policies or historical values did not reproduce: " + error);
            List<Map<String, Object>> identities = new ArrayList<>();
            state.board().locations().forEach((unit, location) -> identities.add(object("id", unit.value().toString(),
                    "power", unit.owner().name(), "type", unit.unitType().name(), "origin", unit.origin().name(),
                    "location", location.name())));
            Map<String, Object> root = object("phase_index", index, "state", SelfPlayRecorder.state(state),
                    "unit_identities", identities, "actions", actions, "action_ids", ids,
                    "changed", !ids.get("BASE").equals(ids.get("MORE")), "modeled_pools", expected.get("pools"));
            require(restore(root).equals(state), "Lossless root restoration failed");
            roots.add(root);
            System.out.println("Prepared " + request.row().get("pair") + " " + request.power() + " " + state.moment());
        }
        checkArchive(archive, pin);
        require(same(read(request.path(), true).row(), request.row()), "Preparation inputs changed");
        Map<String, Object> result = identity(request, SCHEMA + "-roots-v1");
        result.putAll(object("roots", roots, "source_replay_verified", true, "selections_reproduced", true,
                "maximum_reproduction_error", error, "base_seats", seats(options.get("BASE"))));
        Files.createDirectory(output);
        PolicyMatchApp.write(output.resolve("result.json"), result);
    }

    private static Map<String, Object> measure(Request request, Path output, GameRunner.Options options,
                                               Map<String, Object> root, boolean replay) throws IOException {
        GameState state = restore(root);
        require(state.aliveNations().contains(request.power()) && !request.ending().terminal(state), "Invalid forced-action root");
        Map<Nation, ActionCandidate> opponents = new EnumMap<>(Nation.class);
        Map<String, Object> opponentRows = new LinkedHashMap<>(), arms = new LinkedHashMap<>();
        for (Nation power : state.aliveNations()) {
            if (power == request.power()) continue;
            AgentDecision decision = decide(options, state, power);
            opponents.put(power, decision.selected());
            String id = actionId(state, decision.selected());
            Map<String, Object> pools = map(map(root.get("modeled_pools")).get(power.name()));
            opponentRows.put(power.name(), object("orders", orders(state, decision.selected()), "trace", trace(decision),
                    "in_base_pool", list(map(pools.get("base")).get("action_ids")).contains(id),
                    "in_more_pool", list(map(pools.get("more")).get("action_ids")).contains(id)));
        }
        long evaluatorSeed = GameRunner.decisionSeed(request.seed(), state.moment(), request.power(), 1);
        var evaluator = options.agents().get(request.power()).createEvaluator(options, evaluatorSeed);
        require(evaluator instanceof BootstrapEvaluator, "Expected the frozen bootstrap evaluator");
        List<String> order = number(request.row(), "job") % 2 == 0 ? ARMS : ARMS.reversed();
        for (String arm : order) {
            ActionCandidate action = decode(state, request.power(), map(root.get("actions")).get(arm));
            require(actionId(state, action).equals(map(root.get("action_ids")).get(arm)), "Prepared action identity differs");
            Map<Nation, ActionCandidate> joint = new EnumMap<>(opponents);
            joint.put(request.power(), action);
            GameState post = new Simulator().advance(options.createGame(state), joint);
            BootstrapEvaluator.Observation observation = ((BootstrapEvaluator) evaluator).observe(post);
            Map<String, Object> continuation = continuation(request, output.resolve(arm), options, observation, arm, replay);
            double stop = GameEnder.scores(observation.state()).get(request.power());
            double target = observation.stoppingWeight() * stop + (1 - observation.stoppingWeight())
                    * ((Number) continuation.get("focal_sos")).doubleValue();
            arms.put(arm, object("action_id", actionId(state, action), "post_action_state", SelfPlayRecorder.state(post),
                    "observation", object("state", SelfPlayRecorder.state(observation.state()),
                            "termination", observation.termination(), "stopping_weight", observation.stoppingWeight(),
                            "values", named(observation.values()), "continuation", named(observation.continuation())),
                    "predicted_value", observation.values().get(request.power()), "target", target,
                    "stop_sos", stop, "conditional_outcome", continuation));
        }
        return object("base_seats", seats(options), "root", SelfPlayRecorder.state(state),
                "action_ids", root.get("action_ids"), "arm_order", order, "root_opponents", opponentRows,
                "evaluator_seed", Long.toString(evaluatorSeed), "arms", arms,
                "target_contract", "UNIFORM_AUXILIARY_THEN_FROZEN_BASE_CONDITIONAL_CONTINUATION");
    }

    private static Map<String, Object> continuation(Request request, Path directory, GameRunner.Options options,
                                                    BootstrapEvaluator.Observation observation, String arm,
                                                    boolean replay) throws IOException {
        if (!replay) Files.createDirectory(directory);
        Game game = options.createGame(observation.state());
        UUID id = UUID.nameUUIDFromBytes((SCHEMA + ":" + request.row().get("protocol_sha256") + ":"
                + request.row().get("job") + ":" + arm).getBytes(StandardCharsets.US_ASCII));
        GameRecordBuilder history = new GameRecordBuilder(id, options.rulesetId(), game);
        int phases = 0;
        boolean exact = observation.stoppingWeight() == 1;
        boolean initialDraw = !request.ending().terminal(game.snapshot()) && request.ending().ended(game.snapshot(), request.seed());
        try (BufferedWriter writer = replay ? null : Files.newBufferedWriter(directory.resolve("transitions.jsonl"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
             BufferedReader reader = replay ? Files.newBufferedReader(directory.resolve("transitions.jsonl"), StandardCharsets.UTF_8) : null) {
            // The bootstrap leaf is conditional on surviving its first movement draw.
            while (!exact && !request.ending().terminal(game.snapshot())
                    && (phases == 0 || !request.ending().ended(game.snapshot(), request.seed()))) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Action-value continuation cancelled");
                GameState before = game.snapshot();
                Map<String, Object> recorded = replay ? documentLine(reader) : null;
                Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
                Map<String, Object> chosen = new LinkedHashMap<>(), traces = new LinkedHashMap<>();
                for (Nation power : before.aliveNations()) {
                    ActionCandidate action;
                    Map<String, Object> trace;
                    if (replay) {
                        action = decode(before, power, map(recorded.get("orders")).get(power.name()));
                        trace = map(map(recorded.get("decisions")).get(power.name()));
                        checkTrace(options, before, power, action, trace);
                    } else {
                        AgentDecision decision = decide(options, before, power);
                        action = decision.selected();
                        trace = trace(decision);
                    }
                    actions.put(power, action);
                    chosen.put(power.name(), orders(before, action));
                    traces.put(power.name(), trace);
                }
                long tick = (long) (before.moment().year() - 1901) * GamePhase.values().length + before.moment().gamePhase().ordinal();
                GameState after = new Simulator().advance(history, actions,
                        new TimedGameMoment(before.moment().year(), before.moment().gamePhase(), Instant.EPOCH.plusSeconds(tick)));
                require(after.moment().compareTo(before.moment()) > 0, "Continuation did not advance");
                request.ending().checkYear(after.moment().year());
                Map<String, Object> row = object("index", phases++, "before", SelfPlayRecorder.state(before),
                        "orders", chosen, "decisions", traces, "after", SelfPlayRecorder.state(after));
                if (replay) require(same(recorded, row), "Continuation transition differs");
                else {
                    writer.write(SelfPlayFiles.json(row));
                    writer.newLine();
                    writer.flush();
                    System.out.println("Sample " + request.row().get("job") + " " + arm + " " + before.moment());
                }
            }
            if (replay) require(reader.readLine() == null, "Extra continuation transitions");
        }
        GameState state = game.snapshot();
        Nation winner = GameRunner.solo(state);
        String ending = winner != null ? "SOLO" : exact ? "EXACT_BOOTSTRAP_STOP"
                : request.ending().stochastic() ? "RULE_LIMIT" : "ARTIFICIAL_CUTOFF";
        String encoded = GameHistoryJson.write(GameHistory.from(history.build(), state, "FINAL - " + ending));
        if (replay) require(same(document(directory.resolve("history.json")), ValueDatasetJson.parse(encoded)), "Native history differs");
        else Files.writeString(directory.resolve("history.json"), encoded, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        Map<String, Object> centers = new LinkedHashMap<>();
        GameEnder.centers(state).forEach((power, count) -> centers.put(power.name(), count));
        return object("game_id", id.toString(), "focal_sos", GameEnder.scores(state).get(request.power()),
                "center_counts", centers, "winner", winner == null ? null : winner.name(), "termination", ending,
                "final_year", state.moment().year(), "final_phase", state.moment().gamePhase().name(),
                "phases", phases, "initial_draw_would_stop", initialDraw, "initial_draw_conditioned_away", !exact);
    }

    private static void verify(Request request, Path output, String name, GameRunner.Options options,
                               Map<String, Object> root) throws IOException {
        Map<String, Object> expected = identity(request, SCHEMA + "-sample-v1");
        expected.putAll(measure(request, output, options, root, true));
        expected.put("files", files(output));
        expected.put("replay_verified", true);
        require(same(document(output.resolve(name)), expected), "Sample differs from replay and fresh evaluator");
        require(same(read(request.path(), false).row(), request.row()), "Sample inputs changed");
    }

    private static Map<String, Object> trace(AgentDecision decision) {
        Map<String, Object> counts = new LinkedHashMap<>();
        decision.pools().forEach((power, pool) -> counts.put(power.name(), pool.size()));
        var settings = decision.settings();
        return object("settings_sha256", hash(SelfPlayRecorder.settings(settings)), "candidate_limit", settings.candidateLimit(),
                "iterations", settings.iterations(), "auxiliary_candidates", settings.rolloutLimit(),
                "samples_per_candidate", decision.searchResult().map(r -> (Object) r.samplesPerCandidate()).orElse(null),
                "profile", settings.priorPhase(decision.state()) ? null : PaperSearchProfile.forState(decision.state()).name(),
                "search_seed", Long.toString(decision.searchSeed()), "rollout_seed", Long.toString(decision.rolloutSeed()),
                "selection_seed", Long.toString(decision.selectionSeed()), "pool_counts", counts,
                "selected_index", decision.selectedIndex(),
                "selected_probability", decision.distribution().probabilities().get(decision.selectedIndex()),
                "selected_action", actionId(decision.state(), decision.selected()));
    }

    private static void checkTrace(GameRunner.Options options, GameState state, Nation power,
                                   ActionCandidate action, Map<String, Object> row) {
        AgentSettings settings = options.agents().get(power);
        Map<String, Object> fixed = object("settings_sha256", hash(SelfPlayRecorder.settings(settings)),
                "candidate_limit", settings.candidateLimit(), "iterations", settings.iterations(),
                "auxiliary_candidates", settings.rolloutLimit(), "selected_action", actionId(state, action),
                "samples_per_candidate", settings.priorPhase(state) ? null : settings.iterations(),
                "profile", settings.priorPhase(state) ? null : PaperSearchProfile.forState(state).name());
        for (int stream = 0; stream < 3; stream++)
            fixed.put(List.of("search_seed", "rollout_seed", "selection_seed").get(stream),
                    Long.toString(GameRunner.decisionSeed(options.seed(), state.moment(), power, stream)));
        for (var entry : fixed.entrySet()) require(same(entry.getValue(), row.get(entry.getKey())), "Continuation budget or seed differs");
        Set<String> keys = new HashSet<>(fixed.keySet());
        keys.addAll(List.of("pool_counts", "selected_index", "selected_probability"));
        require(row.keySet().equals(keys), "Unexpected decision trace");
        Map<String, Object> counts = map(row.get("pool_counts"));
        Set<String> powers = settings.priorPhase(state) ? Set.of(power.name())
                : new HashSet<>(state.aliveNations().stream().map(Enum::name).toList());
        require(counts.keySet().equals(powers), "Decision pool coverage differs");
        for (String owner : counts.keySet())
            require(number(counts, owner) >= 1 && number(counts, owner) <= settings.candidateLimit(), "Decision pool exceeds budget");
        double probability = ((Number) row.get("selected_probability")).doubleValue();
        require(number(row, "selected_index") >= 0 && number(row, "selected_index") < number(counts, power.name())
                && Double.isFinite(probability) && probability > 0 && probability <= 1, "Invalid selected action trace");
    }

    private static GameState restore(Map<String, Object> root) {
        Map<UnitId, Province> units = new LinkedHashMap<>();
        for (Object raw : list(root.get("unit_identities"))) {
            var unit = map(raw);
            UnitId id = new UnitId(UUID.fromString(text(unit, "id")), Nation.valueOf(text(unit, "power")),
                    UnitType.valueOf(text(unit, "type")), Province.valueOf(text(unit, "origin")));
            require(units.putIfAbsent(id, Province.valueOf(text(unit, "location"))) == null, "Duplicate unit identity");
        }
        var state = map(root.get("state"));
        Map<Province, Nation> centers = new EnumMap<>(Province.class);
        map(map(state.get("board")).get("centers")).forEach((place, power) -> centers.put(Province.valueOf(place), Nation.valueOf((String) power)));
        var moment = map(state.get("moment"));
        GameState restored = new GameState_Movement(new GameMoment(number(moment, "year"),
                GamePhase.valueOf(text(moment, "phase"))), new BoardState(units, centers));
        require(same(SelfPlayRecorder.state(restored), state), "Prepared state restoration differs");
        return restored;
    }

    private static ActionCandidate decode(GameState state, Nation power, Object raw) {
        LegalOrderCatalog catalog = new LegalOrderGenerator().generate(state, power);
        List<OrderForm> legal = new ArrayList<>(), chosen = new ArrayList<>();
        catalog.optionsByUnit().values().forEach(legal::addAll);
        legal.addAll(catalog.buildOptions());
        if (state instanceof GameState_Adjustments) legal.add(new WaiveOrder(power));
        for (Object order : list(raw)) {
            var matches = legal.stream().filter(o -> same(SelfPlayRecorder.order(state, o), order)).toList();
            require(matches.size() == 1, "Missing or ambiguous legal order");
            chosen.add(matches.getFirst());
        }
        ActionCandidate action = new ActionCandidate(power, chosen, 0, ActionCandidate.Source.POLICY_SAMPLE);
        require(new CatalogActionValidator().validate(state, action, catalog).isEmpty(), "Illegal prepared or replay action");
        return action;
    }

    private static Map<String, Object> identity(Request request, String schema) throws IOException {
        Map<String, Object> row = object("schema", schema, "complete", true, "evaluation_only", true,
                "protocol_sha256", request.row().get("protocol_sha256"), "pair", request.row().get("pair"),
                "power", request.power().name(), "game_seed", Long.toString(request.seed()), "request", PolicyMatchApp.receipt(request.path()));
        for (String key : List.of("phase_index", "repeat", "job"))
            if (request.row().containsKey(key)) row.put(key, request.row().get(key));
        return row;
    }

    private static Map<String, Object> seats(GameRunner.Options options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Nation power : Nation.values()) result.put(power.name(), SelfPlayRecorder.settings(options.agents().get(power)));
        return result;
    }
    private static Map<String, Object> named(Map<Nation, Double> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        values.forEach((power, value) -> result.put(power.name(), value));
        return result;
    }
    private static Map<String, Object> files(Path directory) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String arm : ARMS) for (String name : PAYLOADS) result.put(arm + "/" + name, PolicyMatchApp.receipt(directory.resolve(arm).resolve(name)));
        return result;
    }
    private static void checkArchive(Path archive, Map<String, Object> pin) throws IOException {
        require(archive.isAbsolute() && map(pin.get("files")).keySet().equals(new HashSet<>(ARCHIVE)), "Invalid archive pin");
        for (String name : ARCHIVE) require(same(map(pin.get("files")).get(name), PolicyMatchApp.receipt(archive.resolve(name))), "Archive changed");
    }
    private static Path pinned(Object raw) throws IOException {
        Map<String, Object> pin = map(raw);
        Path path = Path.of(text(pin, "file"));
        require(pin.keySet().equals(Set.of("file", "bytes", "sha256")) && path.isAbsolute()
                && same(PolicyMatchApp.receipt(path), object("bytes", pin.get("bytes"), "sha256", pin.get("sha256"))), "Pinned input changed");
        return path;
    }
    private static List<Map<String, Object>> orders(GameState state, ActionCandidate action) {
        return action.orders().stream().map(order -> SelfPlayRecorder.order(state, order)).toList();
    }
    private static String actionId(GameState state, ActionCandidate action) {
        return hash(orders(state, action).stream().map(row -> SelfPlayFiles.json(canonical(row))).sorted().toList());
    }
    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            map.forEach((key, item) -> result.put((String) key, canonical(item)));
            return result;
        }
        return value instanceof List<?> list ? list.stream().map(LearningActionValueApp::canonical).toList() : value;
    }
    private static String hash(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(SelfPlayFiles.json(canonical(value)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
    private static double distance(List<?> a, List<Double> b) {
        require(a.size() == b.size(), "Reproduction vector size differs");
        double error = 0;
        for (int i = 0; i < a.size(); i++) error = Math.max(error, Math.abs(((Number) a.get(i)).doubleValue() - b.get(i)));
        require(Double.isFinite(error), "Nonfinite reproduction result");
        return error;
    }
    private static Map<String, Object> documentLine(BufferedReader reader) throws IOException {
        String line = reader.readLine();
        require(line != null, "Incomplete continuation journal");
        return ValueDatasetJson.parse(line);
    }
    private static Map<String, Object> document(Path path) throws IOException {
        return ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(path)));
    }
    private static Map<String, Object> map(Object raw) { return ValueDatasetJson.object(raw); }
    private static List<?> list(Object raw) {
        require(raw instanceof List<?>, "Expected a JSON array");
        return (List<?>) raw;
    }
    private static String text(Map<String, Object> row, String key) { return ValueDatasetJson.text(row, key); }
    private static int number(Map<String, Object> row, String key) { return Math.toIntExact(ValueDatasetJson.count(row, key)); }
    private static boolean same(Object a, Object b) { return PolicyMatchApp.same(a, b); }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}