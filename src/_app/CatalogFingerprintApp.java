package _app;

import game.GameMoment;
import game.GameState_Movement;
import io.catalog.SourceFingerprints;
import io.json.JsonAccess;
import io.json.JsonReader;
import io.training.MovementFingerprints;
import io.training.SelfPlayFiles;
import parsing.ParseException;
import parsing.diplobn.DiploBNParser;
import parsing.webdiplomacy.WebDiplomacyAdapter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/** Catalog fingerprinting; held-out results contain identities and hashes only. */
public final class CatalogFingerprintApp {
    private static final JsonAccess JSON = new JsonAccess(ParseException::new);

    private CatalogFingerprintApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2)
            throw new IllegalArgumentException("Usage: CatalogFingerprintApp <requests.jsonl> <new-results.jsonl>");
        Set<String> identities = new HashSet<>();
        try (var input = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8);
             var output = Files.newBufferedWriter(Path.of(args[1]), StandardCharsets.UTF_8,
                     StandardOpenOption.CREATE_NEW)) {
            for (String line; (line = input.readLine()) != null; ) {
                require(!line.isBlank() && line.length() <= 16 * 1024 * 1024, "Invalid request size");
                var request = JSON.object(JsonReader.read(line), "$");
                require(identities.add(text(request, "source") + "\n" + text(request, "game_key"))
                        && identities.size() <= 1000, "Duplicate identity or batch limit exceeded");
                output.write(SelfPlayFiles.json(inspect(request)));
                output.newLine();
            }
        }
        require(!identities.isEmpty(), "Empty fingerprint batch");
        System.out.println("[CATALOG] Fingerprinted " + identities.size() + " source records");
    }

    public static Map<String, Object> inspect(Map<String, Object> request) {
        String source = text(request, "source"), key = text(request, "game_key");
        String split = MovementFingerprints.split(source, key);
        require(split.equals(text(request, "split")), "Request changes the fixed source split");
        String rawHash = text(request, "source_payload_sha256");
        String content = text(request, "content"), contentHash = text(request, "content_sha256");
        require(rawHash.matches("[0-9a-f]{64}")
                && SourceFingerprints.sha256Hex(content).equals(contentHash), "Projection receipt differs");
        Map<String, Object> result = SelfPlayFiles.object(
                "source", source, "game_key", key, "split", split,
                "source_payload_sha256", rawHash, "content_sha256", contentHash);
        try {
            List<GameState_Movement> states;
            WebDiplomacyAdapter.SourceGame web = null;
            if (source.equals("WEBDIPLOMACY")) {
                web = WebDiplomacyAdapter.readCatalogProjection(content);
                require(web.key().equals(key) && web.sourceHash().equals(rawHash),
                        "Projected source identity differs");
                states = web.frames().stream().filter(frame -> frame.name().equals("Diplomacy"))
                        .map(frame -> new GameState_Movement(frame.moment(), frame.board())).toList();
            } else {
                states = new DiploBNParser().parse(content).phases().stream()
                        .filter(phase -> phase.gamePhase().isMovement()).map(phase -> new GameState_Movement(
                                new GameMoment(phase.sourcePhase() / 10, phase.gamePhase()), phase.board())).toList();
            }
            var fingerprint = MovementFingerprints.fingerprint(states);
            result.put("status", "FINGERPRINTED");
            result.put("movement_frames", fingerprint.frames());
            result.put("trajectory_sha256", fingerprint.trajectory());
            result.put("prefix_sha256", fingerprint.prefix());
            result.put("prefixes_sha256", fingerprint.prefixes());
            if (web != null && split.equals("TRAIN")) {
                result.put("press_type", web.pressType());
                StringBuilder replay = new StringBuilder();
                WebDiplomacyReplayApp.replay(web).appendJson(replay);
                result.put("replay", JsonReader.read(replay.toString()));
            }
        } catch (IllegalArgumentException exception) {
            result.put("status", "INVALID_SOURCE");
            result.put("detail", split.equals("TRAIN") ? exception.getMessage() : "SOURCE_NOT_FINGERPRINTABLE");
        }
        return result;
    }

    private static String text(Map<String, Object> value, String key) {
        return JSON.string(JSON.required(value, key, "$"), "$." + key);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new IllegalArgumentException(message);
    }
}
