package testing.selfcheck;

import _app.AdjustmentDatasetApp;
import agents.encoding.AdjustmentEncoding;
import agents.evaluation.BootstrapEvaluator;
import agents.generation.*;
import agents.policy.*;
import agents.simulation.Simulator;
import domain.*;
import game.*;
import io.training.*;
import phase.UnitId;
import phase.adjustments.*;

import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Legal complete winter actions, deterministic continuations and portable inference. */
public final class AdjustmentPolicySelfCheck {
    private AdjustmentPolicySelfCheck() { }

    public static void main(String[] args) throws Exception {
        GameState_Adjustments builds = builds();
        legality(builds, Nation.RUSSIA);
        UnitId army = new UnitId(Nation.FRANCE, UnitType.ARMY, Province.Par);
        UnitId fleet = new UnitId(Nation.FRANCE, UnitType.FLEET, Province.Bre);
        GameState_Adjustments removes = AdjustmentDatasetApp.position(1902,
                new BoardState(Map.of(army, Province.Par, fleet, Province.Bre), Map.of(Province.Par, Nation.FRANCE)));
        legality(removes, Nation.FRANCE);
        var labels = new AdjustmentEncoding(removes, Nation.FRANCE).encode(List.of(new DisbandOrder(Nation.FRANCE, fleet)));
        require(labels.size() == 2, "Removal labels must visit each standing unit");
        var buildEncoding = new AdjustmentEncoding(builds, Nation.RUSSIA);
        buildEncoding.encode(List.of(new BuildOrder(Nation.RUSSIA, UnitType.FLEET, Province.StpSC),
                new WaiveOrder(Nation.RUSSIA), new WaiveOrder(Nation.RUSSIA)));
        rejects(() -> buildEncoding.encode(List.of()), "Missing build labels were accepted");
        rejects(() -> new AdjustmentEncoding(removes, Nation.FRANCE).encode(List.of()), "Automatic removals became labels");
        if (args.length == 2 && args[0].equals("--fixtures")) {
            Path output = Path.of(args[1]);
            Files.createDirectory(output);
            int width = AdjustmentEncoding.FEATURES.size();
            List<List<Double>> weights = new ArrayList<>();
            for (int row = 0; row < 16; row++) {
                List<Double> columns = new ArrayList<>();
                for (int column = 0; column < width; column++)
                    columns.add(((row * width + column) % 17 - 8) / 64.0);
                weights.add(columns);
            }
            Files.writeString(output.resolve("model.json"), SelfPlayFiles.json(object(
                    "schema", AdjustmentPolicy.SCHEMA, "split_seed", 7, "dataset_sha256", "a".repeat(64),
                    "feature_names", AdjustmentEncoding.FEATURES, "hidden", 16, "input_weight", weights,
                    "input_bias", Collections.nCopies(16, 0.02), "output_weight", Collections.nCopies(16, 0.1),
                    "output_bias", 0.03)), StandardOpenOption.CREATE_NEW);
            AdjustmentPolicy policy = AdjustmentPolicy.load(output.resolve("model.json"));
            List<List<Double>> features = buildEncoding.encode(List.of(new WaiveOrder(Nation.RUSSIA),
                    new WaiveOrder(Nation.RUSSIA), new WaiveOrder(Nation.RUSSIA)))
                    .stream().flatMap(d -> d.features().stream()).toList();
            Files.writeString(output.resolve("scores.json"), SelfPlayFiles.json(object(
                    "feature_names", AdjustmentEncoding.FEATURES, "features", features,
                    "logits", features.stream().map(policy::score).toList())), StandardOpenOption.CREATE_NEW);
            Path dataset = output.resolve("dataset");
            Files.createDirectory(dataset);
            StringBuilder rows = new StringBuilder();
            for (String split : List.of("TRAIN", "VALIDATION")) {
                int key = 1;
                while (!MovementFingerprints.split("WEBDIPLOMACY", Integer.toString(key)).equals(split)) key++;
                for (var sample : List.of(buildEncoding.encode(List.of(new BuildOrder(Nation.RUSSIA, UnitType.FLEET, Province.StpSC),
                                new WaiveOrder(Nation.RUSSIA), new WaiveOrder(Nation.RUSSIA))), labels)) {
                    boolean build = sample != labels;
                    rows.append(SelfPlayFiles.json(object(
                            "schema", "jreferee-adjustment-example-v1", "source", "WEBDIPLOMACY",
                            "game_key", Integer.toString(key), "payload_sha256", String.format("%064x", key),
                            "split", split, "year", 1902, "power", build ? "RUSSIA" : "FRANCE",
                            "kind", build ? "BUILD" : "REMOVE", "decisions", sample.stream()
                                    .map(d -> object("features", d.features(), "selected", d.selected())).toList()))).append('\n');
                }
            }
            Files.writeString(dataset.resolve("examples.jsonl"), rows, StandardOpenOption.CREATE_NEW);
            Files.writeString(dataset.resolve("rejections.jsonl"), "", StandardOpenOption.CREATE_NEW);
            Map<String, Object> files = new LinkedHashMap<>();
            for (String name : List.of("examples.jsonl", "rejections.jsonl"))
                files.put(name, object("bytes", Files.size(dataset.resolve(name)), "sha256", ValueDatasetJson.hash(dataset.resolve(name))));
            Files.writeString(dataset.resolve("manifest.json"), SelfPlayFiles.json(object(
                    "schema", "jreferee-adjustment-dataset-v1", "complete", true, "split_seed", 7,
                    "feature_names", AdjustmentEncoding.FEATURES, "synthetic_selfcheck_fixture", true, "files", files)),
                    StandardOpenOption.CREATE_NEW);
            continuation(builds, policy);
        } else if (args.length == 2 && args[0].equals("--archive")) {
            var archive = new ui.TrainingReplayLibrary(Path.of(args[1]), null, null, System.out::println);
            require(!archive.games().isEmpty(), "Empty guided replay catalog");
            for (var recorded : archive.games()) recorded.history();
        } else if (args.length == 2 && args[0].equals("--model")) {
            continuation(builds, AdjustmentPolicy.load(Path.of(args[1])));
        } else if (args.length == 3 && args[0].equals("--parity")) {
            AdjustmentPolicy policy = AdjustmentPolicy.load(Path.of(args[1]));
            var parity = ValueDatasetJson.parse(Files.readString(Path.of(args[2])));
            require("jreferee-adjustment-parity-v1".equals(parity.get("schema"))
                    && policy.sha256().equals(parity.get("model_sha256")), "Parity model differs");
            var cases = (List<?>) parity.get("cases");
            require(!cases.isEmpty(), "Empty parity cases");
            for (Object value : cases) {
                var test = ValueDatasetJson.object(value);
                var features = (List<?>) test.get("features");
                var logits = (List<?>) test.get("logits");
                require(features.size() == logits.size() && !features.isEmpty(), "Empty or mismatched parity vectors");
                for (int index = 0; index < features.size(); index++) {
                    var vector = ((List<?>) features.get(index)).stream().map(v -> ((Number) v).doubleValue()).toList();
                    double expected = ((Number) logits.get(index)).doubleValue();
                    require(Double.isFinite(expected) && Math.abs(policy.score(vector) - expected) < 1e-6,
                            "Adjustment Java/Python logit differs");
                }
            }
            continuation(builds, policy);
        } else if (args.length != 0) {
            throw new IllegalArgumentException("Usage: AdjustmentPolicySelfCheck [--fixtures <new-directory> | --archive <directory> | --model <model> | --parity <model> <vectors>]");
        }
        System.out.println("AdjustmentPolicySelfCheck passed");
    }

    private static GameState_Adjustments builds() {
        UnitId army = new UnitId(Nation.RUSSIA, UnitType.ARMY, Province.Mos);
        return AdjustmentDatasetApp.position(1902, new BoardState(Map.of(army, Province.Mos),
                Map.of(Province.Mos, Nation.RUSSIA, Province.War, Nation.RUSSIA,
                        Province.Sev, Nation.RUSSIA, Province.Stp, Nation.RUSSIA)));
    }

    private static void legality(GameState_Adjustments state, Nation power) {
        var encoding = new AdjustmentEncoding(state, power);
        var catalog = new LegalOrderGenerator().generate(state, power);
        for (int seed = 0; seed < 100; seed++) {
            var action = encoding.sample(features -> 0, new Random(seed));
            require(action.equals(encoding.sample(features -> 0, new Random(seed))), "Seeded action changed");
            require(new CatalogActionValidator().validate(state, action, catalog).isEmpty(), "Illegal winter action");
            require(action.orders().size() == Math.abs(catalog.adjustmentBalance().netAdjustment()), "Incomplete quota");
            encoding.encode(action.orders());
            Game game = BootstrapDataset.game(state);
            new Simulator().advance(game, Map.of(power, action));
            require(game.snapshot() instanceof GameState_Movement, "Adjustment did not reach movement");
        }
    }

    private static void continuation(GameState_Adjustments state, AdjustmentPolicy policy) {
        var policies = AuxiliaryPolicy.all(policy);
        Game game = BootstrapDataset.game(state);
        GameState expected = new Simulator().advance(game, AuxiliaryPolicy.sample(state, 2, new Random(71), policies));
        var evaluator = new BootstrapEvaluator(next -> {
            require(next.board().equals(expected.board()), "Backup and actual auxiliary policies differ");
            return Map.of(Nation.ENGLAND, 1.0 / 7, Nation.FRANCE, 1.0 / 7, Nation.GERMANY, 1.0 / 7,
                    Nation.ITALY, 1.0 / 7, Nation.AUSTRIA, 1.0 / 7, Nation.RUSSIA, 1.0 / 7, Nation.TURKEY, 1.0 / 7);
        }, BootstrapDataset::game, GameEnder.fixed(1904), 2, 71, policies);
        require(evaluator.observe(state).equals(evaluator.observe(state)), "Guided backup is nondeterministic");
    }

    private static void rejects(Runnable action, String message) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
