package _app;

import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import agents.generation.*;
import agents.policy.GruMovementPolicy;
import agents.search.PaperSearchProfile;
import agents.simulation.Simulator;
import contracts.OrderForm;
import domain.GamePhase;
import domain.Nation;
import game.*;
import game.record.*;
import io.GameHistoryJson;
import io.training.*;
import performance.AgentPerformance;
import phase.adjustments.WaiveOrder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Paired movement-pool breadth with unchanged auxiliary and nonmovement decisions. */
public final class LearningCandidateMatchApp {
    private static final List<String> ARMS = List.of("BASE", "MORE");
    private static final List<String> MODELS = List.of("anchor", "policy", "value", "opponent_policy", "opponent_value");
    private static final List<String> ARCHIVE = List.of("manifest.json", "run.json", "phases.jsonl", "outcome.json");
    private static final List<String> PAYLOADS = List.of("transitions.jsonl", "history.json");
    private static final String PAIR = "jreferee-candidate-match-pair-v1";
    private static final String SELECTION = "OPENING_FIRST_LAST_MOVEMENTS_AND_FIRST_RETREAT_ADJUSTMENT";
    private static final String DISPATCH = "MORE_ONLY_FOR_FOCAL_MOVEMENT_ROOTS";
    private static final double TOLERANCE = 1e-12;

    private LearningCandidateMatchApp() { }

    private record Request(Path path, Map<String, Object> row, int pair, Nation power, long seed,
                           GameEnder ending, Map<String, Integer> candidates, int iterations,
                           int auxiliary, Map<String, Path> models) { }

    public static void main(String[] args) throws Exception {
        require(args.length == 3 && Set.of("--probe", "--pair", "--verify").contains(args[0]),
                "Usage: LearningCandidateMatchApp --probe|--pair|--verify <request.json> <directory>");
        Request request = read(Path.of(args[1]), args[0].equals("--probe"));
        Path output = Path.of(args[2]);
        Map<String, GameRunner.Options> options = options(request);
        if (args[0].equals("--probe")) {
            probe(request, output, options);
        } else if (args[0].equals("--verify")) {
            verify(request, output, "result.json", options);
            System.out.println("Verified candidate pair " + request.pair());
        } else {
            Files.createDirectory(output);
            Map<String, Object> games = new LinkedHashMap<>(), files = new LinkedHashMap<>();
            for (String arm : order(request.pair()))
                games.put(arm, play(request, output.resolve(arm), arm, options));
            for (String arm : ARMS)
                for (String name : PAYLOADS)
                    files.put(arm + "/" + name, PolicyMatchApp.receipt(output.resolve(arm).resolve(name)));
            Map<String, Object> result = identity(request, PAIR);
            result.putAll(object("phase_dispatch", DISPATCH, "seat_contract", contract(options),
                    "arm_order", order(request.pair()), "games", ARMS.stream().map(games::get).toList(),
                    "files", files, "replay_verified", true, "nonmovement_reproduced", true));
            PolicyMatchApp.write(output.resolve("result.pending"), result);
            verify(request, output, "result.pending", options);
            Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private static Request read(Path path, boolean probe) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 65536,
                "Invalid candidate request file");
        Map<String, Object> row = document(path);
        Set<String> fields = new HashSet<>(List.of("schema", "evaluation_only", "protocol_sha256",
                "source_protocol_sha256", "pair", "rotations", "power", "game_seed", "game_ender",
                "candidates", "iterations", "auxiliary_candidates", "anchor", "policy", "value",
                "opponent_policy", "opponent_value"));
        if (probe) fields.add("archive");
        require(row.keySet().equals(fields) && Boolean.TRUE.equals(row.get("evaluation_only"))
                && (probe ? "jreferee-candidate-probe-request-v1" : "jreferee-candidate-match-request-v1")
                .equals(row.get("schema")), "Invalid candidate request");
        for (String key : List.of("protocol_sha256", "source_protocol_sha256"))
            require(ValueDatasetJson.text(row, key).matches("[0-9a-f]{64}"), "Invalid protocol hash");
        int pair = number(row, "pair"), rotations = number(row, "rotations");
        int iterations = number(row, "iterations"), auxiliary = number(row, "auxiliary_candidates");
        Nation power = Nation.valueOf(ValueDatasetJson.text(row, "power"));
        long seed = Long.parseLong(ValueDatasetJson.text(row, "game_seed"));
        Map<String, Object> raw = ValueDatasetJson.object(row.get("candidates"));
        require(raw.keySet().equals(new HashSet<>(ARMS)), "Missing candidate arm");
        Map<String, Integer> candidates = new LinkedHashMap<>();
        for (String arm : ARMS) {
            int count = number(raw, arm);
            require(count >= 2 && count <= 256, "Invalid candidate budget");
            candidates.put(arm, count);
        }
        require(rotations >= 2 && rotations <= 32 && pair >= 0 && pair < rotations * 7 && (!probe || pair < 14)
                        && power == Nation.values()[pair % 7] && seed >= 0 && iterations >= 2 && iterations <= 10000
                        && candidates.get("MORE") >= candidates.get("BASE") && auxiliary == candidates.get("BASE"),
                "Invalid candidate schedule or fixed auxiliary budget");
        Map<String, Path> models = new LinkedHashMap<>();
        for (String role : MODELS) {
            Map<String, Object> pin = ValueDatasetJson.object(row.get(role));
            Path file = Path.of(ValueDatasetJson.text(pin, "file"));
            require(pin.keySet().equals(Set.of("file", "bytes", "sha256")) && file.isAbsolute()
                    && PolicyMatchApp.same(PolicyMatchApp.receipt(file),
                    object("bytes", pin.get("bytes"), "sha256", pin.get("sha256"))), "Model receipt differs: " + role);
            models.put(role, file);
        }
        return new Request(path, row, pair, power, seed, GameEnder.from(ValueDatasetJson.object(row.get("game_ender"))),
                Map.copyOf(candidates), iterations, auxiliary, Map.copyOf(models));
    }

    private static Map<String, GameRunner.Options> options(Request request) throws IOException {
        var paths = request.models();
        GameRunner.Options opponents = SelfPlayGameApp.options(paths.get("opponent_value").toString(),
                paths.get("anchor"), paths.get("opponent_policy"), request.ending(),
                request.candidates().get("BASE"), request.iterations(), request.seed());
        AgentModels models = AgentModels.load(paths.get("anchor"), Optional.of(paths.get("policy")));
        require(models.proposal().orElseThrow() instanceof GruMovementPolicy policy && policy.typeConditioned(),
                "Expected a type-conditioned focal policy");
        NeuralValueModel value = NeuralValueModel.load(paths.get("value"));
        require(value.bootstrap().orElseThrow().protocolSha256().equals(request.row().get("source_protocol_sha256")),
                "Value belongs to another campaign");
        AgentSettings base = opponents.agents().get(Nation.ENGLAND);
        Map<String, GameRunner.Options> result = new LinkedHashMap<>();
        for (String arm : ARMS) {
            AgentSettings focal = new AgentSettings(base.method(), request.candidates().get(arm), request.iterations(),
                    base.rolloutCount(), request.auxiliary(), base.output(), base.rootGenerator(), base.rolloutGenerator(),
                    Optional.of(models), Optional.of(value));
            Map<Nation, AgentSettings> seats = new EnumMap<>(opponents.agents());
            seats.put(request.power(), focal);
            result.put(arm, new GameRunner.Options(opponents.gameEnder(), opponents.seed(), opponents.scoring(),
                    opponents.movementPolicy(), opponents.adjudicationTrials(), opponents.adjudicationSeed(), seats));
        }
        return result;
    }

    private static GameRunner.Options at(Map<String, GameRunner.Options> options, String arm, GameState state) {
        return options.get(state instanceof GameState_Movement ? arm : "BASE");
    }

    private static AgentDecision decide(Request request, GameRunner.Options options, GameState state, Nation power) {
        Game game = options.createGame(state);
        AgentSettings settings = options.agents().get(power);
        AgentDecision result = settings.decide(game, power, options,
                GameRunner.decisionSeed(request.seed(), state.moment(), power, 0),
                GameRunner.decisionSeed(request.seed(), state.moment(), power, 1),
                GameRunner.decisionSeed(request.seed(), state.moment(), power, 2), AgentPerformance.disabled());
        require(game.snapshot().equals(state) && game.getSnapshot() == null && game.processorHistory().isEmpty(),
                "Search changed its simulation root");
        require(result.settings().equals(settings) && result.power() == power
                        && result.pools().values().stream().allMatch(pool -> !pool.isEmpty() && pool.size() <= settings.candidateLimit())
                        && (settings.priorPhase(state) ? result.searchResult().isEmpty()
                        : result.searchResult().orElseThrow().samplesPerCandidate() == request.iterations()),
                "Decision settings, pools or sample budget differ");
        return result;
    }

    private static void probe(Request request, Path output, Map<String, GameRunner.Options> options) throws Exception {
        Map<String, Object> pin = ValueDatasetJson.object(request.row().get("archive"));
        Path archive = Path.of(ValueDatasetJson.text(pin, "directory"));
        checkArchive(archive, pin);
        SelfPlayDataset.GameExample saved = SelfPlayDataset.open(archive);
        require(saved.fingerprint().equals(pin.get("archive_sha256")) && saved.logicalKey().equals(pin.get("logical_key"))
                && saved.id().toString().equals(pin.get("game_id"))
                && saved.configuration().equals(SelfPlayDataset.configuration(options.get("BASE")))
                && PolicyMatchApp.same(SelfPlayRecorder.state(saved.initial()),
                SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot())), "Probe baseline archive differs");
        List<Integer> movements = new ArrayList<>();
        Set<Integer> selected = new TreeSet<>(Set.of(0));
        Set<String> auxiliary = new HashSet<>();
        for (int index = 1; index < saved.phases().size(); index++) {
            GameState state = saved.phases().get(index).state();
            if (!state.aliveNations().contains(request.power())) continue;
            if (state instanceof GameState_Movement) movements.add(index);
            else if (auxiliary.add(state instanceof GameState_Retreats ? "RETREAT" : "ADJUSTMENT")) selected.add(index);
        }
        require(!movements.isEmpty(), "Probe archive has no living non-opening movement");
        selected.add(movements.getFirst());
        selected.add(movements.getLast());
        List<Map<String, Object>> positions = new ArrayList<>();
        for (int index : selected) {
            var phase = saved.phases().get(index);
            GameState state = phase.state();
            var recorded = phase.decisions().stream().filter(d -> d.power() == request.power()).toList();
            require(recorded.size() == 1, "Missing focal baseline decision");
            var original = recorded.getFirst();
            AgentDecision base = decide(request, at(options, "BASE", state), state, request.power());
            AgentDecision more = decide(request, at(options, "MORE", state), state, request.power());
            require(base.pools().equals(original.pools()) && base.selectedIndex() == original.selectedIndex()
                    && base.searchSeed() == original.searchSeed() && base.rolloutSeed() == original.rolloutSeed()
                    && base.selectionSeed() == original.selectionSeed(), "Baseline pools, action or streams differ");
            double error = distance(base.distribution().probabilities(), original.policy().probabilities());
            require(base.searchResult().isPresent() == original.search().isPresent(), "Baseline search mode differs");
            if (base.searchResult().isPresent())
                error = Math.max(error, distance(base.searchResult().orElseThrow().meanValues(),
                        original.search().orElseThrow().meanValues()));
            require(error <= TOLERANCE, "Baseline did not reproduce; error=" + error);
            boolean movement = state instanceof GameState_Movement;
            if (!movement)
                require(PolicyMatchApp.same(trace(base), trace(more)) && base.pools().equals(more.pools())
                                && base.distribution().probabilities().equals(more.distribution().probabilities()),
                        "Nonmovement decision changed");
            Map<String, Object> pools = new LinkedHashMap<>();
            for (Nation power : Nation.values()) {
                if (!base.pools().containsKey(power)) continue;
                var left = base.pools().get(power);
                var right = more.pools().get(power);
                var a = pool(state, left);
                var b = pool(state, right);
                for (int i = 0; i < left.size(); i++) {
                    int match = b.ids().indexOf(a.ids().get(i));
                    if (match >= 0)
                        require(Double.compare(left.get(i).logPrior(), right.get(match).logPrior()) == 0,
                                "Shared action anchor prior changed");
                }
                pools.put(power.name(), object("base", a.row(), "more", b.row()));
            }
            var a = pool(state, base.pools().get(request.power())).ids();
            var b = pool(state, more.pools().get(request.power())).ids();
            Map<String, Double> delta = new HashMap<>();
            for (int i = 0; i < a.size(); i++) delta.put(a.get(i), base.distribution().probabilities().get(i));
            double newMass = 0;
            for (int i = 0; i < b.size(); i++) {
                double probability = more.distribution().probabilities().get(i);
                delta.merge(b.get(i), -probability, Double::sum);
                if (!a.contains(b.get(i))) newMass += probability;
            }
            positions.add(object("phase_index", index, "movement", movement, "state", SelfPlayRecorder.state(state),
                    "source_max_error", error, "pools", pools, "base_trace", trace(base), "more_trace", trace(more),
                    "base_policy", base.distribution().probabilities(), "more_policy", more.distribution().probabilities(),
                    "policy_tv", delta.values().stream().mapToDouble(Math::abs).sum() / 2,
                    "new_action_probability", newMass,
                    "selected_action_changed", !actionId(state, base.selected()).equals(actionId(state, more.selected()))));
            System.out.println("Probe " + request.pair() + " " + request.power() + " " + state.moment());
        }
        checkArchive(archive, pin);
        require(PolicyMatchApp.same(read(request.path(), true).row(), request.row()), "Probe request changed");
        Map<String, Object> result = identity(request, "jreferee-candidate-probe-v1");
        result.putAll(object("archive", pin, "selection", SELECTION, "phase_dispatch", DISPATCH, "seat_contract", contract(options),
                "source_replay_verified", true, "baseline_reproduced", true, "nonmovement_reproduced", true,
                "shared_priors_identical", true, "tolerance", TOLERANCE, "positions", positions));
        Files.createDirectory(output);
        PolicyMatchApp.write(output.resolve("result.pending"), result);
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private record Pool(List<String> ids, Map<String, Object> row) { }

    private static Pool pool(GameState state, List<ActionCandidate> actions) {
        List<String> ids = actions.stream().map(action -> actionId(state, action)).toList();
        require(new HashSet<>(ids).size() == ids.size(), "Duplicate candidate action");
        return new Pool(ids, object("action_ids", ids, "sources", actions.stream().map(a -> a.source().name()).toList(),
                "log_priors", actions.stream().map(a -> Double.isFinite(a.logPrior()) ? a.logPrior() : "-Infinity").toList()));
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

    private static Map<String, Object> play(Request request, Path output, String arm,
                                            Map<String, GameRunner.Options> options) throws IOException {
        Files.createDirectory(output);
        GameRunner.Options base = options.get("BASE");
        Game game = base.createGame(StandardGameFactory.create1901().snapshot());
        GameRecordBuilder history = new GameRecordBuilder(gameId(request, arm), base.rulesetId(), game);
        Simulator simulator = new Simulator();
        int phases = 0, movements = 0, auxiliary = 0;
        try (BufferedWriter journal = Files.newBufferedWriter(output.resolve("transitions.jsonl"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            while (!request.ending().ended(game.snapshot(), request.seed())) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Candidate match cancelled");
                GameState state = game.snapshot();
                GameRunner.Options config = at(options, arm, state);
                Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
                Map<String, Object> traces = new LinkedHashMap<>(), orders = new LinkedHashMap<>();
                for (Nation power : state.aliveNations()) {
                    AgentDecision decision = decide(request, config, state, power);
                    actions.put(power, decision.selected());
                    traces.put(power.name(), trace(decision));
                    orders.put(power.name(), decision.selected().orders().stream().map(o -> SelfPlayRecorder.order(state, o)).toList());
                }
                if (state.aliveNations().contains(request.power())) {
                    if (state instanceof GameState_Movement) movements++; else auxiliary++;
                }
                GameState next = simulator.advance(history, actions, timestamp(state));
                require(next.moment().compareTo(state.moment()) > 0, "Game did not advance");
                request.ending().checkYear(next.moment().year());
                journal.write(SelfPlayFiles.json(object("index", phases++, "before", SelfPlayRecorder.state(state),
                        "orders", orders, "decisions", traces, "after", SelfPlayRecorder.state(next))));
                journal.newLine();
                journal.flush();
                System.out.println(arm + " " + request.power() + " " + state.moment());
            }
        }
        Map<String, Object> result = outcome(request, arm, game.snapshot(), phases, movements, auxiliary);
        Files.writeString(output.resolve("history.json"),
                GameHistoryJson.write(GameHistory.from(history.build(), game.snapshot(), "FINAL - " + result.get("termination"))),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        return result;
    }

    private static Map<String, Object> replay(Request request, Path output, String arm,
                                              Map<String, GameRunner.Options> options) throws IOException {
        GameRunner.Options base = options.get("BASE");
        Game game = base.createGame(StandardGameFactory.create1901().snapshot());
        GameRecordBuilder history = new GameRecordBuilder(gameId(request, arm), base.rulesetId(), game);
        Simulator simulator = new Simulator();
        int phases = 0, movements = 0, auxiliary = 0;
        try (BufferedReader reader = Files.newBufferedReader(output.resolve("transitions.jsonl"), StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Candidate replay cancelled");
                Map<String, Object> row = ValueDatasetJson.parse(line);
                GameState state = game.snapshot();
                require(row.keySet().equals(Set.of("index", "before", "orders", "decisions", "after"))
                        && number(row, "index") == phases && !request.ending().ended(state, request.seed())
                        && PolicyMatchApp.same(row.get("before"), SelfPlayRecorder.state(state)), "Replay root differs");
                var orders = ValueDatasetJson.object(row.get("orders"));
                var traces = ValueDatasetJson.object(row.get("decisions"));
                Set<String> living = new HashSet<>(state.aliveNations().stream().map(Enum::name).toList());
                require(orders.keySet().equals(living) && traces.keySet().equals(living), "Replay decision coverage differs");
                Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
                GameRunner.Options config = at(options, arm, state);
                for (Nation power : state.aliveNations()) {
                    LegalOrderCatalog catalog = new LegalOrderGenerator().generate(state, power);
                    List<OrderForm> legal = new ArrayList<>();
                    catalog.optionsByUnit().values().forEach(legal::addAll);
                    legal.addAll(catalog.buildOptions());
                    if (state instanceof GameState_Adjustments) legal.add(new WaiveOrder(power));
                    require(orders.get(power.name()) instanceof List<?>, "Invalid replay orders");
                    List<OrderForm> chosen = new ArrayList<>();
                    for (Object raw : (List<?>) orders.get(power.name())) {
                        var matches = legal.stream().filter(o -> SelfPlayRecorder.order(state, o).equals(raw)).toList();
                        require(matches.size() == 1, "Replay order is missing or ambiguous");
                        chosen.add(matches.getFirst());
                    }
                    ActionCandidate action = new ActionCandidate(power, chosen, 0, ActionCandidate.Source.POLICY_SAMPLE);
                    require(new CatalogActionValidator().validate(state, action, catalog).isEmpty(), "Illegal replay action");
                    Map<String, Object> recorded = ValueDatasetJson.object(traces.get(power.name()));
                    checkTrace(request, state, power, config.agents().get(power), action, recorded);
                    if (power == request.power() && !(state instanceof GameState_Movement))
                        require(PolicyMatchApp.same(recorded, trace(decide(request, config, state, power))),
                                "Nonmovement action did not reproduce");
                    actions.put(power, action);
                }
                if (state.aliveNations().contains(request.power())) {
                    if (state instanceof GameState_Movement) movements++; else auxiliary++;
                }
                GameState next = simulator.advance(history, actions, timestamp(state));
                require(PolicyMatchApp.same(row.get("after"), SelfPlayRecorder.state(next)), "Replay successor differs");
                request.ending().checkYear(next.moment().year());
                phases++;
            }
        }
        require(phases > 0 && request.ending().ended(game.snapshot(), request.seed()), "Incomplete candidate game");
        Map<String, Object> result = outcome(request, arm, game.snapshot(), phases, movements, auxiliary);
        String expected = GameHistoryJson.write(GameHistory.from(history.build(), game.snapshot(), "FINAL - " + result.get("termination")));
        require(PolicyMatchApp.same(document(output.resolve("history.json")), ValueDatasetJson.parse(expected)),
                "Native game history differs");
        return result;
    }

    private static void checkTrace(Request request, GameState state, Nation power, AgentSettings settings,
                                   ActionCandidate action, Map<String, Object> row) {
        require(row.keySet().equals(Set.of("settings_sha256", "candidate_limit", "iterations", "auxiliary_candidates",
                "samples_per_candidate", "profile", "search_seed", "rollout_seed", "selection_seed", "pool_counts",
                "selected_index", "selected_probability", "selected_action")), "Invalid decision trace");
        Map<String, Object> expected = object("settings_sha256", hash(SelfPlayRecorder.settings(settings)),
                "candidate_limit", settings.candidateLimit(), "iterations", settings.iterations(),
                "auxiliary_candidates", settings.rolloutLimit(), "selected_action", actionId(state, action),
                "samples_per_candidate", settings.priorPhase(state) ? null : settings.iterations(),
                "profile", settings.priorPhase(state) ? null : PaperSearchProfile.forState(state).name());
        for (int stream = 0; stream < 3; stream++)
            expected.put(List.of("search_seed", "rollout_seed", "selection_seed").get(stream),
                    Long.toString(GameRunner.decisionSeed(request.seed(), state.moment(), power, stream)));
        for (var entry : expected.entrySet())
            require(PolicyMatchApp.same(entry.getValue(), row.get(entry.getKey())), "Decision trace differs: " + entry.getKey());
        var counts = ValueDatasetJson.object(row.get("pool_counts"));
        Set<String> powers = settings.priorPhase(state) ? Set.of(power.name())
                : new HashSet<>(state.aliveNations().stream().map(Enum::name).toList());
        require(counts.keySet().equals(powers), "Trace pool coverage differs");
        for (String name : counts.keySet())
            require(number(counts, name) >= 1 && number(counts, name) <= settings.candidateLimit(), "Trace pool exceeds limit");
        int selected = number(row, "selected_index");
        double probability = ((Number) row.get("selected_probability")).doubleValue();
        require(selected >= 0 && selected < number(counts, power.name()) && Double.isFinite(probability)
                && probability > 0 && probability <= 1, "Invalid trace action probability");
    }

    private static void verify(Request request, Path output, String name, Map<String, GameRunner.Options> options)
            throws IOException {
        Map<String, Object> result = document(output.resolve(name));
        for (var entry : identity(request, PAIR).entrySet())
            require(PolicyMatchApp.same(entry.getValue(), result.get(entry.getKey())), "Pair identity differs");
        require(DISPATCH.equals(result.get("phase_dispatch")) && Boolean.TRUE.equals(result.get("replay_verified"))
                && Boolean.TRUE.equals(result.get("nonmovement_reproduced"))
                && PolicyMatchApp.same(result.get("seat_contract"), contract(options))
                && PolicyMatchApp.same(result.get("arm_order"), order(request.pair())), "Pair contract differs");
        var files = ValueDatasetJson.object(result.get("files"));
        require(files.keySet().equals(new HashSet<>(ARMS.stream().flatMap(a -> PAYLOADS.stream().map(p -> a + "/" + p)).toList())),
                "Unexpected pair payloads");
        for (String file : files.keySet())
            require(PolicyMatchApp.same(files.get(file), PolicyMatchApp.receipt(output.resolve(file))), "Pair payload changed");
        List<Map<String, Object>> games = new ArrayList<>();
        for (String arm : ARMS) games.add(replay(request, output.resolve(arm), arm, options));
        require(PolicyMatchApp.same(result.get("games"), games), "Pair outcome differs from native replay");
        require(PolicyMatchApp.same(read(request.path(), false).row(), request.row()), "Pair request changed");
    }

    private static Map<String, Object> outcome(Request request, String arm, GameState state, int phases,
                                               int movements, int auxiliary) {
        Nation winner = GameRunner.solo(state);
        Map<String, Object> centers = new LinkedHashMap<>();
        GameEnder.centers(state).forEach((power, count) -> centers.put(power.name(), count));
        return object("arm", arm, "game_id", gameId(request, arm).toString(),
                "focal_sos", GameEnder.scores(state).get(request.power()), "center_counts", centers,
                "winner", winner == null ? null : winner.name(),
                "termination", winner != null ? "SOLO" : request.ending().stochastic() ? "RULE_LIMIT" : "ARTIFICIAL_CUTOFF",
                "final_year", state.moment().year(), "final_phase", state.moment().gamePhase().name(),
                "phases", phases, "focal_movement_decisions", movements, "focal_nonmovement_decisions", auxiliary);
    }

    private static Map<String, Object> contract(Map<String, GameRunner.Options> options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String arm : ARMS) {
            Map<String, Object> seats = new LinkedHashMap<>();
            for (Nation power : Nation.values()) seats.put(power.name(), SelfPlayRecorder.settings(options.get(arm).agents().get(power)));
            result.put(arm, seats);
        }
        return result;
    }

    private static Map<String, Object> identity(Request request, String schema) throws IOException {
        return object("schema", schema, "complete", true, "evaluation_only", true,
                "protocol_sha256", request.row().get("protocol_sha256"), "pair", request.pair(), "rotation", request.pair() / 7,
                "power", request.power().name(), "game_seed", Long.toString(request.seed()), "request", PolicyMatchApp.receipt(request.path()));
    }

    private static void checkArchive(Path archive, Map<String, Object> pin) throws IOException {
        require(archive.isAbsolute() && pin.keySet().equals(Set.of("directory", "files", "archive_sha256", "logical_key", "game_id")),
                "Invalid probe archive pin");
        var files = ValueDatasetJson.object(pin.get("files"));
        require(files.keySet().equals(new HashSet<>(ARCHIVE)), "Unexpected probe payloads");
        for (String name : ARCHIVE)
            require(PolicyMatchApp.same(files.get(name), PolicyMatchApp.receipt(archive.resolve(name))), "Probe archive changed");
    }

    private static double distance(List<Double> a, List<Double> b) {
        require(a.size() == b.size(), "Reproduction vector sizes differ");
        double error = 0;
        for (int i = 0; i < a.size(); i++) error = Math.max(error, Math.abs(a.get(i) - b.get(i)));
        return error;
    }

    private static String actionId(GameState state, ActionCandidate action) {
        return hash(action.orders().stream().map(o -> SelfPlayFiles.json(canonical(SelfPlayRecorder.order(state, o)))).sorted().toList());
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            map.forEach((key, item) -> result.put((String) key, canonical(item)));
            return result;
        }
        return value instanceof List<?> list ? list.stream().map(LearningCandidateMatchApp::canonical).toList() : value;
    }

    private static String hash(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(SelfPlayFiles.json(canonical(value)).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static UUID gameId(Request request, String arm) {
        return UUID.nameUUIDFromBytes((PAIR + ":" + request.row().get("protocol_sha256") + ":" + request.pair() + ":" + arm)
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static TimedGameMoment timestamp(GameState state) {
        long tick = (long) (state.moment().year() - 1901) * GamePhase.values().length + state.moment().gamePhase().ordinal();
        return new TimedGameMoment(state.moment().year(), state.moment().gamePhase(), Instant.EPOCH.plusSeconds(tick));
    }

    private static List<String> order(int pair) { return pair % 2 == 0 ? ARMS : ARMS.reversed(); }
    private static int number(Map<String, Object> row, String key) { return Math.toIntExact(ValueDatasetJson.count(row, key)); }
    private static Map<String, Object> document(Path path) throws IOException {
        return ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(path)));
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}