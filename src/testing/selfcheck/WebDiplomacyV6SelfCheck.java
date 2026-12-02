package testing.selfcheck;

import _app.CatalogFingerprintApp;
import _app.WebDiplomacyReanalysisApp;
import _app.WebDiplomacyReplayApp;
import agents.encoding.NeuralMovementSpec;
import agents.encoding.NeuralValueEncoding;
import io.catalog.SourceFingerprints;
import io.json.JsonAccess;
import io.json.JsonReader;
import io.training.MovementFingerprints;
import io.training.SelfPlayFiles;
import parsing.webdiplomacy.WebDiplomacyAdapter;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Checks source splits, movement prefixes, and verified nonterminal roots. */
@Deprecated(forRemoval = false)
public final class WebDiplomacyV6SelfCheck {
    private static final JsonAccess JSON = new JsonAccess((path, message) ->
            new IllegalArgumentException(path + ": " + message));

    private WebDiplomacyV6SelfCheck() { }

    public static void main(String[] args) throws Exception {
        for (String press : List.of("Regular", "RulebookPress", "PublicPressOnly", "NoPress")) {
            String raw = fixture("TRAIN", press, false);
            var source = WebDiplomacyAdapter.readFixture(raw);
            require(source.pressType().equals(press), "Literal press type changed");
            var replay = WebDiplomacyReplayApp.replay(source);
            require(replay.findings().isEmpty() && replay.verifiedMovementTurns().equals(Set.of(0, 1, 2, 3)),
                    "Clean mechanics replay lost a movement root");
            WebDiplomacyReanalysisApp.verifyMechanics(source, List.of(0, 1, 2, 3));
        }
        var overlapping = WebDiplomacyAdapter.readFixture(fixture("TRAIN", "Regular", true));
        require(WebDiplomacyReplayApp.replay(overlapping).verifiedMovementTurns().equals(Set.of(0, 1, 2)),
                "Invalid Finished comparison cleared its movement root");
        WebDiplomacyReanalysisApp.verifyMechanics(overlapping, List.of(0, 1, 2));
        expect(() -> WebDiplomacyReanalysisApp.verifyMechanics(overlapping, List.of(3)));
        for (String split : List.of("VALIDATION", "TEST")) {
            List<String> prefixes = null;
            for (int frames = 4; frames >= 1; frames--) {
                String raw = fixture(split, "Regular", false, frames);
                expect(() -> WebDiplomacyAdapter.readFixture(raw));
                var source = WebDiplomacyAdapter.readCatalogProjection(raw);
                expect(() -> WebDiplomacyReanalysisApp.verifyMechanics(source, List.of(0)));
                var result = CatalogFingerprintApp.inspect(SelfPlayFiles.object(
                        "source", "WEBDIPLOMACY", "game_key", source.key(), "split", split,
                        "source_payload_sha256", source.sourceHash(), "content", raw,
                        "content_sha256", SourceFingerprints.sha256Hex(raw)));
                require(result.get("status").equals("FINGERPRINTED")
                                && Set.of("source", "game_key", "split", "source_payload_sha256", "content_sha256",
                                "status", "movement_frames", "trajectory_sha256", "prefix_sha256",
                                "prefixes_sha256").equals(result.keySet()),
                        "Held-out fingerprinting exposed training content or failed");
                var current = JSON.array(result.get("prefixes_sha256"), "prefixes_sha256").stream()
                        .map(value -> JSON.string(value, "prefix")).toList();
                if (frames == 4)
                    prefixes = current;
                require(current.size() == frames && current.equals(prefixes.subList(0, frames))
                                && current.stream().allMatch(hash -> hash.matches("[0-9a-f]{64}"))
                                && Objects.equals(result.get("prefix_sha256"), frames == 4 ? current.get(3) : null),
                        "Short history differs from the corresponding full-history prefix");
            }
        }
        if (args.length == 1) {
            Path directory = Files.createDirectory(Path.of(args[0]));
            Files.writeString(directory.resolve("movement-specification.json"), NeuralMovementSpec.toJson());
            Files.writeString(directory.resolve("value-specification.json"), NeuralValueEncoding.specificationJson());
            Files.writeString(directory.resolve("fixture.json"), fixture("TRAIN", "Regular", false));
            new agents.policy.LinearMovementPolicy(1024).save(directory.resolve("anchor.bin"));
        } else if (args.length > 1) {
            throw new IllegalArgumentException("Usage: WebDiplomacyV6SelfCheck [new-fixture-directory]");
        }
        System.out.println("WebDiplomacyV6SelfCheck passed");
    }

    public static String fixture(String split, String press, boolean overlap) {
        return fixture(split, press, overlap, 4);
    }

    private static String fixture(String split, String press, boolean overlap, int frames) {
        var fixture = JSON.object(JsonReader.read(WebDiplomacyParserSelfCheck.mechanicsFixture(false)), "$");
        int key = 1;
        while (!MovementFingerprints.split("WEBDIPLOMACY", Integer.toString(key)).equals(split))
            key++;
        fixture.put("schema", split.equals("TRAIN") ? "jreferee-webdiplomacy-mechanics-fixture-v1"
                : "jreferee-webdiplomacy-catalog-projection-v1");
        fixture.put("split", split);
        fixture.put("game_key", Integer.toString(key));
        fixture.put("source_payload_sha256", SourceFingerprints.sha256Hex("synthetic-v6:" + key + ":" + press));
        var game = JSON.object(fixture.get("game"), "game");
        game.put("gameID", key);
        game.put("turn", frames - 1);
        game.put("pressType", press);
        var history = JSON.object(fixture.get("history"), "history");
        history.put("gameID", key);
        var original = JSON.object(JSON.array(history.get("phases"), "phases").getFirst(), "opening");
        List<Object> phases = new ArrayList<>();
        for (int turn = 0; turn < frames; turn++) {
            var phase = new LinkedHashMap<>(original);
            phase.put("turn", turn);
            phases.add(phase);
        }
        var finished = new LinkedHashMap<>(original);
        finished.put("turn", frames - 1);
        finished.put("phase", "Finished");
        finished.put("orders", List.of());
        if (overlap) {
            var units = new ArrayList<>(JSON.array(original.get("units"), "units"));
            units.add(units.getFirst());
            finished.put("units", units);
        }
        phases.add(finished);
        history.put("phases", phases);
        return SelfPlayFiles.json(fixture);
    }

    private static void expect(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected source admission rejection");
        } catch (IllegalArgumentException expected) {
            // Expected boundary failure.
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}