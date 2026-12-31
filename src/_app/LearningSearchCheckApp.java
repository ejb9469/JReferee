package _app;

import agents.encoding.*;
import agents.evaluation.*;
import agents.execution.*;
import agents.generation.*;
import agents.learning.PolicyValueSearch;
import agents.policy.GruMovementPolicy;
import agents.search.TrainingSearchProfile;
import agents.simulation.Simulator;
import contracts.OrderForm;
import domain.*;
import game.*;
import game.record.*;
import io.GameHistoryJson;
import io.training.*;
import performance.AgentPerformance;
import phase.adjustments.WaiveOrder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Paired raw-policy versus training-search games using one frozen learner. */
public final class LearningSearchCheckApp {

    private static final String SCHEMA = "jreferee-search-check-pair-v1";
    private static final List<String> ARMS = List.of("RAW_POLICY", "TRAINING_SEARCH");
    private static final List<String> MODELS = List.of("anchor", "policy", "value",
            "opponent_policy", "opponent_value");
    private static final List<String> FILES = List.of(
            "RAW_POLICY/transitions.jsonl", "RAW_POLICY/history.json",
            "TRAINING_SEARCH/transitions.jsonl", "TRAINING_SEARCH/history.json");

    private LearningSearchCheckApp() { }

    private record Request(Path path, Map<String, Object> document, int pair, Nation power, long seed,
                           GameEnder ending, PolicyValueSearch.Settings search, int opponentIterations,
                           Map<String, Path> models) { }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("--verify")) {
            Request request = read(Path.of(args[1]));
            verify(request, Path.of(args[2]), "result.json");
            System.out.println("Verified search-check pair " + request.pair());
            return;
        }
        if (args.length != 2)
            throw new IllegalArgumentException("Usage: LearningSearchCheckApp <request.json> <new-directory>"
                    + "\n   or: --verify <request.json> <directory>");
        Request request = read(Path.of(args[0]));
        Path output = Path.of(args[1]);
        AgentModels models = AgentModels.load(request.models().get("anchor"),
                Optional.of(request.models().get("policy")));
        require(models.proposal().orElseThrow() instanceof GruMovementPolicy gru && gru.typeConditioned(),
                "Expected a type-conditioned learner policy");
        GruMovementPolicy policy = (GruMovementPolicy) models.proposal().orElseThrow();
        NeuralValueModel value = NeuralValueModel.load(request.models().get("value"));
        require(value.bootstrap().orElseThrow().protocolSha256().equals(
                request.document().get("source_protocol_sha256")), "Value belongs to another source campaign");
        GameRunner.Options opponents = opponents(request);
        PolicyValueSearch search = new PolicyValueSearch(
                models, value, opponents::createGame, request.ending(), request.search());
        Files.createDirectory(output);
        List<String> order = new ArrayList<>(ARMS);
        if (request.pair() % 2 != 0)
            Collections.reverse(order);
        Map<String, Map<String, Object>> played = new LinkedHashMap<>();
        for (String arm : order) {
            played.put(arm, play(request, output.resolve(arm), arm, opponents, models, policy, search));
            System.out.println(arm + " finished: " + played.get(arm));
        }
        Map<String, Object> files = new LinkedHashMap<>();
        for (String name : FILES)
            files.put(name, receipt(output.resolve(name)));
        Map<String, Object> result = object(
                "schema", SCHEMA, "complete", true, "evaluation_only", true,
                "protocol_sha256", request.document().get("protocol_sha256"),
                "pair", request.pair(), "power", request.power().name(), "game_seed", Long.toString(request.seed()),
                "request", receipt(request.path()),
                "games", ARMS.stream().map(played::get).toList(),
                "files", files, "replay_verified", true);
        write(output.resolve("result.pending"), SelfPlayFiles.json(result));
        verify(request, output, "result.pending");
        Files.move(output.resolve("result.pending"), output.resolve("result.json"),
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static Request read(Path path) throws IOException {
        Map<String, Object> row = document(path);
        require(row.keySet().equals(Set.of("schema", "evaluation_only", "protocol_sha256",
                "source_protocol_sha256", "pair", "power", "game_seed", "game_ender", "candidates",
                "iterations", "value_samples", "auxiliary_candidates", "profile", "opponent_iterations",
                "anchor", "policy", "value", "opponent_policy", "opponent_value"))
                && "jreferee-search-check-request-v1".equals(row.get("schema"))
                && Boolean.TRUE.equals(row.get("evaluation_only")), "Invalid search-check request");
        for (String name : List.of("protocol_sha256", "source_protocol_sha256"))
            require(ValueDatasetJson.text(row, name).matches("[0-9a-f]{64}"), "Invalid protocol receipt");
        Map<String, Path> paths = new LinkedHashMap<>();
        for (String name : MODELS) {
            Map<String, Object> pin = ValueDatasetJson.object(row.get(name));
            require(pin.keySet().equals(Set.of("file", "bytes", "sha256")), "Invalid model receipt");
            Path file = Path.of(ValueDatasetJson.text(pin, "file"));
            require(file.isAbsolute(), "Model paths must be absolute");
            require(same(receipt(file), object("bytes", pin.get("bytes"), "sha256", pin.get("sha256"))),
                    "Frozen model changed: " + file);
            paths.put(name, file);
        }
        var settings = new PolicyValueSearch.Settings(number(row, "candidates"), number(row, "iterations"),
                number(row, "value_samples"), number(row, "auxiliary_candidates"), 0,
                TrainingSearchProfile.valueOf(ValueDatasetJson.text(row, "profile")));
        int pair = number(row, "pair"), opponentIterations = number(row, "opponent_iterations");
        long seed = Long.parseLong(ValueDatasetJson.text(row, "game_seed"));
        require(pair < 224 && seed >= 0 && opponentIterations >= 2 && opponentIterations <= 10000
                && settings.iterations() <= 10000, "Invalid search-check schedule or budgets");
        return new Request(path, row, pair, Nation.valueOf(ValueDatasetJson.text(row, "power")), seed,
                GameEnder.from(ValueDatasetJson.object(row.get("game_ender"))),
                settings, opponentIterations, Map.copyOf(paths));
    }

    private static GameRunner.Options opponents(Request request) throws IOException {
        return SelfPlayGameApp.options(request.models().get("opponent_value").toString(),
                request.models().get("anchor"), request.models().get("opponent_policy"),
                request.ending(), request.search().candidates(), request.opponentIterations(), request.seed());
    }

    private static NeuralSearchType type(Request request, GameState_Movement state, long seed) {
        Random random = new Random(seed);
        for (Nation nation : state.aliveNations()) {
            NeuralSearchType type = request.search().profile().encoding(
                    request.search().profile().population().sample(random));
            random.nextLong(); // PolicyValueSearch interleaves type draws and pool seeds.
            if (nation == request.power())
                return type;
        }
        throw new IllegalArgumentException("Eliminated focal power has no policy type");
    }

    private static Map<String, Object> play(Request request, Path output, String arm, GameRunner.Options opponents,
                                            AgentModels models, GruMovementPolicy policy, PolicyValueSearch search)
            throws IOException {
        Files.createDirectory(output);
        Game game = opponents.createGame(StandardGameFactory.create1901().snapshot());
        GameRecordBuilder archive = new GameRecordBuilder(id(request, arm), opponents.rulesetId(), game);
        Simulator simulator = new Simulator();
        int phases = 0, movements = 0;
        try (BufferedWriter journal = Files.newBufferedWriter(output.resolve("transitions.jsonl"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            while (!request.ending().ended(game.snapshot(), request.seed())) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedIOException("Search check cancelled");
                GameState root = game.snapshot();
                long seed = GameRunner.decisionSeed(request.seed(), root.moment(), Nation.ENGLAND, 0);
                Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
                Object focalType = null;
                for (Nation nation : root.aliveNations()) {
                    long selected = GameRunner.decisionSeed(request.seed(), root.moment(), nation, 2);
                    ActionCandidate action;
                    if (nation != request.power()) {
                        Game simulation = opponents.createGame(root);
                        action = opponents.agents().get(nation).decide(simulation, nation, opponents,
                                GameRunner.decisionSeed(request.seed(), root.moment(), nation, 0),
                                GameRunner.decisionSeed(request.seed(), root.moment(), nation, 1),
                                selected, AgentPerformance.disabled()).selected();
                        require(simulation.snapshot().equals(root) && simulation.getSnapshot() == null
                                && simulation.processorHistory().isEmpty(), "Opponent changed its root");
                    } else if (root instanceof GameState_Movement movement) {
                        NeuralSearchType type = type(request, movement, seed);
                        focalType = object("profile_id", type.profileId(), "output_id", type.outputId(),
                                "playing_lambda", type.playingLambda());
                        if (arm.equals("RAW_POLICY")) {
                            action = new PolicyActionGenerator(policy.conditioned(type), models.anchor())
                                    .generate(new ActionGenerationRequest(root, nation, 1, selected),
                                            new LegalOrderGenerator().generate(root, nation)).getFirst();
                        } else {
                            var result = search.search(movement, seed);
                            var target = result.policies().get(nation);
                            require(type.equals(target.type()) && !target.exploration(),
                                    "Frozen training search uses a different type or exploration contract");
                            action = target.distribution().sample(new Random(selected));
                        }
                        movements++;
                    } else {
                        action = BootstrapEvaluator.auxiliary(root, request.search().auxiliaryCandidates(),
                                new Random(seed)).get(nation);
                    }
                    actions.put(nation, action);
                }
                GameState next = simulator.advance(archive, actions, timestamp(root));
                require(next.moment().compareTo(root.moment()) > 0, "Game did not advance");
                request.ending().checkYear(next.moment().year());
                Map<String, Object> orders = new LinkedHashMap<>();
                actions.forEach((nation, action) -> orders.put(nation.name(),
                        action.orders().stream().map(order -> SelfPlayRecorder.order(root, order)).toList()));
                journal.write(SelfPlayFiles.json(object("index", phases, "before", SelfPlayRecorder.state(root),
                        "orders", orders, "focal_type", focalType, "after", SelfPlayRecorder.state(next))));
                journal.newLine();
                journal.flush();
                phases++;
                System.out.println(arm + " " + root.moment() + " phases=" + phases);
            }
        }
        var summary = outcome(request, arm, game.snapshot(), phases, movements);
        GameRecord record = archive.build();
        write(output.resolve("history.json"), GameHistoryJson.write(
                GameHistory.from(record, game.snapshot(), "FINAL - " + summary.get("termination"))));
        return summary;
    }

    private static Map<String, Object> replay(Request request, Path output, String arm) throws IOException {
        Game game = BootstrapDataset.game(StandardGameFactory.create1901().snapshot());
        GameRecordBuilder archive = new GameRecordBuilder(id(request, arm),
                "jreferee-agent-v1:JUDGE:1:" + adjudication.Justice.SHUFFLE_SEED_DEFAULT, game);
        Simulator simulator = new Simulator();
        int phases = 0, movements = 0;
        try (BufferedReader reader = Files.newBufferedReader(output.resolve("transitions.jsonl"),
                StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedIOException("Search-check replay cancelled");
                Map<String, Object> row = ValueDatasetJson.parse(line);
                GameState root = game.snapshot();
                require(row.keySet().equals(Set.of("index", "before", "orders", "focal_type", "after"))
                        && number(row, "index") == phases && !request.ending().ended(root, request.seed())
                        && same(row.get("before"), SelfPlayRecorder.state(root)), "Replay root differs");
                Map<String, Object> orders = ValueDatasetJson.object(row.get("orders"));
                require(orders.keySet().equals(new HashSet<>(root.aliveNations().stream()
                        .map(Enum::name).toList())), "Replay does not cover living powers");
                Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
                for (Nation nation : root.aliveNations()) {
                    LegalOrderCatalog catalog = new LegalOrderGenerator().generate(root, nation);
                    List<OrderForm> legal = new ArrayList<>();
                    catalog.optionsByUnit().values().forEach(legal::addAll);
                    legal.addAll(catalog.buildOptions());
                    if (root instanceof GameState_Adjustments)
                        legal.add(new WaiveOrder(nation));
                    List<OrderForm> selected = new ArrayList<>();
                    require(orders.get(nation.name()) instanceof List<?>, "Invalid replay orders");
                    for (Object raw : (List<?>) orders.get(nation.name())) {
                        List<OrderForm> matches = legal.stream()
                                .filter(order -> SelfPlayRecorder.order(root, order).equals(raw)).toList();
                        require(matches.size() == 1, "Replay order is missing or ambiguous");
                        selected.add(matches.getFirst());
                    }
                    actions.put(nation, new ActionCandidate(nation, selected, 0, ActionCandidate.Source.POLICY_SAMPLE));
                }
                Object expectedType = null;
                if (root instanceof GameState_Movement movement && root.aliveNations().contains(request.power())) {
                    long seed = GameRunner.decisionSeed(request.seed(), root.moment(), Nation.ENGLAND, 0);
                    NeuralSearchType type = type(request, movement, seed);
                    expectedType = object("profile_id", type.profileId(), "output_id", type.outputId(),
                            "playing_lambda", type.playingLambda());
                    movements++;
                }
                require(same(row.get("focal_type"), expectedType), "Recorded focal type differs");
                GameState next = simulator.advance(archive, actions, timestamp(root));
                require(same(row.get("after"), SelfPlayRecorder.state(next)), "Replay successor differs");
                phases++;
            }
        }
        require(phases > 0 && request.ending().ended(game.snapshot(), request.seed()),
                "Incomplete search-check game");
        Map<String, Object> summary = outcome(request, arm, game.snapshot(), phases, movements);
        GameHistory actual = GameHistoryJson.read(Files.readString(output.resolve("history.json"),
                StandardCharsets.UTF_8));
        GameHistory expected = GameHistory.from(archive.build(), game.snapshot(),
                "FINAL - " + summary.get("termination"));
        require(Objects.equals(actual.rulesetId(), expected.rulesetId())
                && actual.positions().size() == expected.positions().size(), "Native history differs");
        for (int index = 0; index < actual.positions().size(); index++) {
            var left = actual.positions().get(index);
            var right = expected.positions().get(index);
            require(left.moment().equals(right.moment()) && Objects.equals(left.board(), right.board())
                            && left.orders().equals(right.orders()) && left.terminal() == right.terminal()
                            && left.dislodged().equals(right.dislodged())
                            && left.ordersKnown() == right.ordersKnown() && left.dislodgementsKnown() == right.dislodgementsKnown()
                            && left.status().equals(right.status())
                            && Objects.equals(left.sourcePhase(), right.sourcePhase())
                            && Objects.equals(left.reportedCenters(), right.reportedCenters())
                            && Objects.equals(left.boardError(), right.boardError())
                            && left.annotations().size() == right.annotations().size()
                            && new HashSet<>(left.annotations()).equals(new HashSet<>(right.annotations())),
                    "Native history position differs: " + index);
        }
        return summary;
    }

    private static void verify(Request request, Path output, String filename) throws IOException {
        Map<String, Object> result = document(output.resolve(filename));
        require(SCHEMA.equals(result.get("schema")) && Boolean.TRUE.equals(result.get("complete"))
                && Boolean.TRUE.equals(result.get("evaluation_only")) && Boolean.TRUE.equals(result.get("replay_verified"))
                && Objects.equals(result.get("protocol_sha256"), request.document().get("protocol_sha256"))
                && number(result, "pair") == request.pair() && request.power().name().equals(result.get("power"))
                && Long.toString(request.seed()).equals(result.get("game_seed"))
                && same(receipt(request.path()), result.get("request")), "Pair identity differs");
        Map<String, Object> pins = ValueDatasetJson.object(result.get("files"));
        require(pins.keySet().equals(new HashSet<>(FILES)), "Unexpected pair artifacts");
        for (String name : FILES)
            require(same(receipt(output.resolve(name)), pins.get(name)), "Pair artifact changed: " + name);
        List<Map<String, Object>> games = new ArrayList<>();
        for (String arm : ARMS)
            games.add(replay(request, output.resolve(arm), arm));
        require(same(games, result.get("games")), "Pair outcomes differ from replay");
        read(request.path());
    }

    private static Map<String, Object> outcome(Request request, String arm, GameState state,
                                               int phases, int movements) {
        Nation winner = GameRunner.solo(state);
        return object("arm", arm, "game_id", id(request, arm).toString(),
                "focal_sos", GameEnder.scores(state).get(request.power()), "winner", winner == null ? null : winner.name(),
                "termination", winner != null ? "SOLO" : request.ending().stochastic() ? "STOCHASTIC_END" : "YEAR_LIMIT",
                "final_year", state.moment().year(), "final_phase", state.moment().gamePhase().name(),
                "phases", phases, "focal_movement_decisions", movements);
    }

    private static UUID id(Request request, String arm) {
        return UUID.nameUUIDFromBytes((SCHEMA + ":" + request.document().get("protocol_sha256")
                + ":" + request.pair() + ":" + arm).getBytes(StandardCharsets.US_ASCII));
    }

    private static TimedGameMoment timestamp(GameState state) {
        long tick = (long) (state.moment().year() - Constants.STARTING_YEAR) * GamePhase.values().length
                + state.moment().gamePhase().ordinal();
        return new TimedGameMoment(state.moment().year(), state.moment().gamePhase(), Instant.EPOCH.plusSeconds(tick));
    }

    private static Map<String, Object> receipt(Path path) throws IOException {
        require(!Files.isSymbolicLink(path) && Files.isRegularFile(path), "Missing regular file: " + path);
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static Map<String, Object> document(Path path) throws IOException {
        receipt(path);
        require(Files.size(path) <= 16 * 1024 * 1024, "JSON document exceeds its bound");
        return ValueDatasetJson.parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    private static int number(Map<String, Object> row, String name) {
        return Math.toIntExact(ValueDatasetJson.count(row, name));
    }

    private static boolean same(Object left, Object right) {
        return ValueDatasetJson.parse(SelfPlayFiles.json(object("value", left)))
                .equals(ValueDatasetJson.parse(SelfPlayFiles.json(object("value", right))));
    }

    private static void write(Path path, String text) throws IOException {
        Files.writeString(path, text + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new IllegalArgumentException(message);
    }
}