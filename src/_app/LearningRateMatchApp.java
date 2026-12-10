package _app;

import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import agents.policy.GruMovementPolicy;
import domain.Nation;
import game.*;
import io.training.*;
import misc.scoring.ScoringSystem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Plays three frozen policies in one matched seed and focal-power block. */
public final class LearningRateMatchApp {

    private static final String SCHEMA = "jreferee-learning-rate-match-block-v1";
    private static final List<String> ARMS = List.of("PARENT", "CONTROL", "LOWER_RATE");
    private static final List<String> ASSETS = List.of("anchor", "value", "opponent_policy", "opponent_value");
    private static final List<String> PAYLOADS = List.of("manifest.json", "run.json", "phases.jsonl", "outcome.json");

    private LearningRateMatchApp() { }

    private record Request(Path path, Map<String, Object> document, int pair, Nation power, long seed,
                           GameEnder ending, int candidates, int iterations, Map<String, Path> models) { }

    public static void main(String[] args) throws Exception {
        boolean verify = args.length == 3 && args[0].equals("--verify");
        if (!verify && args.length != 2)
            throw new IllegalArgumentException("Usage: LearningRateMatchApp <request.json> <new-directory>"
                    + "\n   or: --verify <request.json> <directory>");
        Request request = read(Path.of(args[verify ? 1 : 0]));
        Path output = Path.of(args[verify ? 2 : 1]);
        Map<String, GameRunner.Options> options = options(request);
        if (verify) {
            verify(request, output, "result.json", options);
            System.out.println("Verified learning-rate block " + request.pair());
            return;
        }
        Files.createDirectory(output);
        List<String> order = order(request.pair());
        for (String arm : order) {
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
        Map<String, Object> result = object(
                "schema", SCHEMA, "complete", true, "evaluation_only", true, "replay_verified", true,
                "protocol_sha256", request.document().get("protocol_sha256"), "pair", request.pair(),
                "rotation", request.pair() / 7, "power", request.power().name(), "game_seed", Long.toString(request.seed()),
                "request", PolicyMatchApp.receipt(request.path()), "seat_contract", contract(options),
                "arm_order", order, "games", games, "files", files);
        PolicyMatchApp.write(output.resolve("result.pending"), result);
        verify(request, output, "result.pending", options);
        Files.move(output.resolve("result.pending"), output.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static List<String> order(int pair) {
        List<String> result = new ArrayList<>(ARMS);
        Collections.rotate(result, -pair % ARMS.size());
        if (pair / ARMS.size() % 2 != 0)
            Collections.reverse(result);
        return result;
    }

    private static Request read(Path path) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 65536,
                "Invalid match request file");
        Map<String, Object> row = ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(path)));
        require(row.keySet().equals(Set.of("schema", "evaluation_only", "protocol_sha256", "source_protocol_sha256",
                "pair", "rotations", "power", "game_seed", "game_ender", "candidates", "iterations",
                "anchor", "value", "opponent_policy", "opponent_value", "policies"))
                && "jreferee-learning-rate-match-request-v1".equals(row.get("schema"))
                && Boolean.TRUE.equals(row.get("evaluation_only")), "Invalid match request");
        for (String name : List.of("protocol_sha256", "source_protocol_sha256"))
            require(ValueDatasetJson.text(row, name).matches("[0-9a-f]{64}"), "Invalid protocol hash");
        int pair = number(row, "pair"), rotations = number(row, "rotations");
        int candidates = number(row, "candidates"), iterations = number(row, "iterations");
        long seed = Long.parseLong(ValueDatasetJson.text(row, "game_seed"));
        require(rotations >= 2 && rotations <= 32 && pair >= 0 && pair < rotations * 7 && seed >= 0
                        && candidates >= 2 && candidates <= 256 && iterations >= 2 && iterations <= 10000,
                "Invalid match schedule or budgets");
        Nation power = Nation.valueOf(ValueDatasetJson.text(row, "power"));
        require(power == Nation.values()[pair % 7], "Focal power differs from its rotation");
        Map<String, Path> models = new LinkedHashMap<>();
        for (String role : ASSETS)
            models.put(role, pinned(row.get(role)));
        Map<String, Object> policies = ValueDatasetJson.object(row.get("policies"));
        require(policies.keySet().equals(new HashSet<>(ARMS)), "Missing policy arm");
        for (String arm : ARMS)
            models.put(arm, pinned(policies.get(arm)));
        return new Request(path, row, pair, power, seed,
                GameEnder.from(ValueDatasetJson.object(row.get("game_ender"))),
                candidates, iterations, Map.copyOf(models));
    }

    private static Path pinned(Object value) throws IOException {
        Map<String, Object> pin = ValueDatasetJson.object(value);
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
                request.candidates(), request.iterations(), request.seed());
        NeuralValueModel value = NeuralValueModel.load(paths.get("value"));
        require(value.bootstrap().isPresent() && value.bootstrap().orElseThrow().protocolSha256().equals(
                request.document().get("source_protocol_sha256")), "Common value belongs to another campaign");
        AgentSettings base = opponents.agents().get(Nation.ENGLAND);
        Map<String, GameRunner.Options> result = new LinkedHashMap<>();
        for (String arm : ARMS) {
            AgentModels models = AgentModels.load(paths.get("anchor"), Optional.of(paths.get(arm)));
            require(models.proposal().orElseThrow() instanceof GruMovementPolicy policy && policy.typeConditioned(),
                    "Expected typed focal policies");
            AgentSettings focal = new AgentSettings(base.method(), base.candidateLimit(), base.iterations(),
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

    private static Map<String, Object> contract(Map<String, GameRunner.Options> options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String arm : ARMS)
            result.put(arm, seats(options.get(arm)));
        return result;
    }

    private static Map<String, Object> seats(GameRunner.Options options) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Nation nation : Nation.values())
            result.put(nation.name(), SelfPlayRecorder.settings(options.agents().get(nation)));
        return result;
    }

    private static UUID gameId(Request request, String arm) {
        return UUID.nameUUIDFromBytes((SCHEMA + ":" + request.document().get("protocol_sha256")
                + ":" + request.pair() + ":" + arm).getBytes(StandardCharsets.US_ASCII));
    }

    private static Map<String, Object> audit(Request request, Path output, String arm, GameRunner.Options options)
            throws IOException {
        Path archive = output.resolve(arm);
        SelfPlayFiles.Snapshot snapshot = SelfPlayFiles.snapshot(archive);
        SelfPlayDataset.GameExample game = SelfPlayDataset.open(archive);
        require(snapshot.fingerprint().equals(game.fingerprint()), "Archive changed during replay");
        Map<String, Object> expected = object(
                "game_id", gameId(request, arm).toString(), "game_seed", Long.toString(request.seed()),
                "initial_state", SelfPlayRecorder.state(StandardGameFactory.create1901().snapshot()),
                "seats", seats(options),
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
        Optional<Nation> winner = centers.entrySet().stream().filter(entry -> entry.getValue() >= 18)
                .map(Map.Entry::getKey).findFirst();
        return object("arm", arm, "archive_sha256", game.fingerprint(), "logical_key", game.logicalKey(),
                "phases", game.phases().size(), "final_year", game.finalState().moment().year(),
                "final_phase", game.finalState().moment().gamePhase().name(),
                "termination", game.outcome().termination().name(), "winner", winner.map(Enum::name).orElse(null),
                "focal_centers", centers.get(request.power()),
                "focal_sos", ScoringSystem.SUM_OF_SQUARES.rewards(centers).get(request.power()));
    }

    private static void verify(Request request, Path output, String filename, Map<String, GameRunner.Options> options)
            throws IOException {
        Map<String, Object> result = ValueDatasetJson.parse(PolicyMatchApp.text(PolicyMatchApp.bytes(output.resolve(filename))));
        require(SCHEMA.equals(result.get("schema")) && Boolean.TRUE.equals(result.get("complete"))
                && Boolean.TRUE.equals(result.get("evaluation_only")) && Boolean.TRUE.equals(result.get("replay_verified"))
                && Objects.equals(result.get("protocol_sha256"), request.document().get("protocol_sha256"))
                && number(result, "pair") == request.pair() && number(result, "rotation") == request.pair() / 7
                && request.power().name().equals(result.get("power"))
                && Long.toString(request.seed()).equals(result.get("game_seed"))
                && PolicyMatchApp.same(result.get("arm_order"), order(request.pair()))
                && PolicyMatchApp.same(result.get("request"), PolicyMatchApp.receipt(request.path()))
                && PolicyMatchApp.same(result.get("seat_contract"), contract(options)), "Match identity or seats differ");
        Map<String, Object> files = ValueDatasetJson.object(result.get("files"));
        require(files.size() == ARMS.size() * PAYLOADS.size(), "Unexpected archive payload count");
        List<Map<String, Object>> games = new ArrayList<>();
        for (String arm : ARMS) {
            for (String name : PAYLOADS)
                require(PolicyMatchApp.same(files.get(arm + "/" + name),
                        PolicyMatchApp.receipt(output.resolve(arm).resolve(name))), "Match archive receipt differs");
            games.add(audit(request, output, arm, options.get(arm)));
        }
        require(PolicyMatchApp.same(result.get("games"), games), "Match outcomes did not reproduce");
    }

    private static int number(Map<String, Object> row, String key) {
        return Math.toIntExact(ValueDatasetJson.count(row, key));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}