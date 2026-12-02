package _app;

import agents.execution.GameRunner;
//import io.catalog.SourceFingerprints;
import io.json.JsonAccess;
import io.json.JsonReader;
import io.training.MovementFingerprints;
import io.training.NeuralReanalysisCache;
import parsing.ParseException;
import parsing.webdiplomacy.WebDiplomacyAdapter;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Produces fresh frozen-policy targets from an explicitly admitted TRAIN cohort. */
@Deprecated(forRemoval = false)
public final class WebDiplomacyReanalysisApp {

    private static final JsonAccess     JSON    = new JsonAccess(ParseException::new);
    private static final String         INDEX   = "45107d9f1ebe78f4572deef3504f88f24057a362cfab94421542b429eb0454cc";

    private WebDiplomacyReanalysisApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 9)
            throw new IllegalArgumentException("Usage: WebDiplomacyReanalysisApp <admission.json> <requests.jsonl> "
                    + "<value.bin|baseline> <anchor.bin> <v5.bin> <last-year> <candidates> <iterations> <new-cache>");
        Path admissionPath = Path.of(args[0]).toAbsolutePath();
        byte[] admissionBytes = bytes(admissionPath, 16 * 1024 * 1024);
        var admission = object(new String(admissionBytes, StandardCharsets.UTF_8));
        require("jreferee-webdiplomacy-reanalysis-admission-v1".equals(admission.get("schema"))
                        && Boolean.TRUE.equals(admission.get("complete")) && Boolean.TRUE.equals(admission.get("ready"))
                        && Boolean.TRUE.equals(admission.get("reference_fingerprints_complete"))
                        && INDEX.equals(admission.get("frozen_index_sha256"))
                        && "ALL".equals(admission.get("press_policy"))
                        && "FROZEN_ENGINE_SEARCH".equals(admission.get("target_source"))
                        && Boolean.FALSE.equals(admission.get("archived_order_targets"))
                        && Boolean.FALSE.equals(admission.get("terminal_value_targets"))
                        && JSON.integer(admission.get("split_seed"), "split_seed") == 7
                        && JSON.integer(admission.get("held_out_positions_exported"), "held_out_positions_exported") == 0,
                "Incomplete or incompatible admission contract");
        Map<String, Map<String, Object>> admitted = new HashMap<>();
        for (Object raw : JSON.array(admission.get("games"), "games")) {
            var row = JSON.object(raw, "game");
            String key = text(row, "game_key");
            require("WEBDIPLOMACY".equals(row.get("source")) && "TRAIN".equals(row.get("split"))
                            && MovementFingerprints.split("WEBDIPLOMACY", key).equals("TRAIN"),
                    "Held-out source in admission");
            require(admitted.putIfAbsent(key, row) == null, "Duplicate admitted source");
        }
        List<Map<String, Object>> requests = new ArrayList<>();
        for (String line : new String(bytes(Path.of(args[1]), 64 * 1024), StandardCharsets.UTF_8).lines().toList()) {
            require(!line.isBlank(), "Blank request");
            requests.add(object(line));
        }
        require(!requests.isEmpty() && requests.size() <= 8, "Expected 1..8 requested source games");
        GameRunner.Options first = SelfPlayGameApp.options(args[2], Path.of(args[3]), Path.of(args[4]),
                Integer.parseInt(args[5]), Integer.parseInt(args[6]), Integer.parseInt(args[7]),
                Long.parseLong(text(requests.getFirst(), "seed")));
        first.agents().values().forEach(settings ->
                settings.models().orElseThrow().requireSelfPlaySplitSeed(7));
        List<NeuralReanalysisCache.Input> inputs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (var request : requests) {
            String key = text(request, "game_key");
            require(seen.add(key) && admitted.containsKey(key), "Unadmitted or duplicate source request");
            var row = admitted.get(key);
            var fixture = JSON.object(row.get("fixture"), "fixture");
            require(("games/" + key + ".json").equals(text(fixture, "file")), "Unsafe fixture path");
            Path path = admissionPath.getParent().resolve(text(fixture, "file"));
            require(!Files.isSymbolicLink(path.getParent()), "Symlinked fixture directory");
            byte[] raw = bytes(path, 16 * 1024 * 1024);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            require(hash.equals(text(fixture, "sha256"))
                    && raw.length == JSON.integer(fixture.get("bytes"), "fixture.bytes"), "Fixture receipt differs");
            var source = WebDiplomacyAdapter.readFixture(new String(raw, StandardCharsets.UTF_8));
            require(source.key().equals(key) && source.sourceHash().equals(text(row, "source_payload_sha256"))
                    && source.pressType().equals(text(row, "press_type")), "Source provenance differs");
            var fingerprint = MovementFingerprints.fingerprint(source.frames().stream()
                    .filter(frame -> frame.name().equals("Diplomacy"))
                    .map(frame -> new game.GameState_Movement(frame.moment(), frame.board())).toList());
            require(fingerprint.trajectory().equals(text(row, "trajectory_sha256"))
                    && Objects.equals(fingerprint.prefix(), text(row, "prefix_sha256")), "Source fingerprint differs");
            List<Integer> turns = JSON.array(row.get("turns"), "turns").stream()
                    .map(turn -> JSON.integer(turn, "turn")).toList();
            verifyMechanics(source, turns);
            var options = new GameRunner.Options(first.lastYear(), Long.parseLong(text(request, "seed")),
                    first.scoring(), first.movementPolicy(), first.adjudicationTrials(),
                    first.adjudicationSeed(), first.agents());
            inputs.add(new NeuralReanalysisCache.Input(source, hash, turns, options));
        }
        NeuralReanalysisCache.write(inputs, admissionBytes, Path.of(args[8]), System.out::println);
        require(Arrays.equals(admissionBytes, bytes(admissionPath, 16 * 1024 * 1024)),
                "Admission changed during reanalysis");
    }

    public static void verifyMechanics(WebDiplomacyAdapter.SourceGame source, List<Integer> turns) {
        require(MovementFingerprints.split("WEBDIPLOMACY", source.key()).equals("TRAIN"),
                "Held-out positions cannot be reanalyzed");
        var replay = WebDiplomacyReplayApp.replay(source);
        require(replay.counts().getOrDefault("movement_roots", 0) > 0
                        && Objects.equals(replay.counts().get("movement_roots"), replay.counts().get("movements_resolved")),
                "Incomplete movement replay");
        require(replay.findings().stream().allMatch(finding -> finding.phase().equals("Finished")
                        && Set.of("FINAL_UNIT_OVERLAP", "FINAL_SNAPSHOT_EXCLUDED").contains(finding.code())),
                "Nonterminal mechanics findings remain");
        require(!turns.isEmpty() && turns.size() <= 4
                && turns.equals(turns.stream().distinct().sorted().toList())
                && replay.verifiedMovementTurns().containsAll(turns)
                && replay.policyMovementTurns().containsAll(turns), "Unverified selected movement root");
    }

    private static byte[] bytes(Path path, int limit) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "Missing regular input file: " + path);
        try (var stream = Files.newInputStream(path)) {
            byte[] bytes = stream.readNBytes(limit + 1);
            require(bytes.length <= limit, "Input exceeds its size bound: " + path);
            return bytes;
        }
    }

    private static Map<String, Object> object(String raw) {
        return JSON.object(JsonReader.read(raw), "$");
    }

    private static String text(Map<String, Object> value, String key) {
        return JSON.string(JSON.required(value, key, "$"), "$." + key);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new IllegalArgumentException(message);
    }
}