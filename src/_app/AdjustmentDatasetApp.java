package _app;

import agents.encoding.AdjustmentEncoding;
import agents.generation.LegalOrderGenerator;
import domain.*;
import game.*;
import io.training.*;
import parsing.webdiplomacy.WebDiplomacyAdapter;
import phase.*;
import phase.adjustments.AdjustmentOrder;
import phase.movement.MovementProcessor;
import phase.retreats.RetreatProcessor;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/**
 * Exports reviewed human no-press webDiplomacy adjustment submissions.
 * Approval covers human/default-order provenance and cross-source split clearance.
 */
public final class AdjustmentDatasetApp {
    private AdjustmentDatasetApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2)
            throw new IllegalArgumentException("Usage: AdjustmentDatasetApp <approved-requests.jsonl> <new-directory>");
        Path requests = Path.of(args[0]).toAbsolutePath(), output = Path.of(args[1]);
        if (Files.isSymbolicLink(requests)) throw new IOException("Symlinked request manifest");
        Map<String, Object> requestPin = receipt(requests);
        Files.createDirectory(output);
        Set<String> games = new HashSet<>(), hashes = new HashSet<>(), payloads = new HashSet<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<String, Integer> counts = new TreeMap<>();
        try (BufferedReader input = Files.newBufferedReader(requests, StandardCharsets.UTF_8);
             BufferedWriter examples = Files.newBufferedWriter(output.resolve("examples.jsonl"), StandardOpenOption.CREATE_NEW);
             BufferedWriter rejections = Files.newBufferedWriter(output.resolve("rejections.jsonl"), StandardOpenOption.CREATE_NEW)) {
            String line;
            while ((line = input.readLine()) != null) {
                if (line.length() > 65536) throw new IOException("Oversized approval row");
                var row = ValueDatasetJson.parse(line);
                String key = ValueDatasetJson.text(row, "game_key");
                if (!"WEBDIPLOMACY".equals(row.get("source")) || !key.matches("[1-9][0-9]*")
                        || !games.add(key) || games.size() > 100000)
                    throw new IllegalArgumentException("Invalid, duplicate or excessive source identities");
                String split = MovementFingerprints.split("WEBDIPLOMACY", key);
                if (split.equals("TEST")) {
                    write(rejections, object("game_key", key, "reason", "TEST_NOT_OPENED"));
                    continue;
                }
                if (!Boolean.TRUE.equals(row.get("human_orders_verified"))
                        || !Boolean.TRUE.equals(row.get("cross_source_holdout_clear")))
                    throw new IllegalArgumentException("Source requires human-order and cross-source holdout review: " + key);
                Path source = Path.of(ValueDatasetJson.text(row, "file"));
                if (!source.isAbsolute()) source = requests.getParent().resolve(source);
                if (Files.isSymbolicLink(source)) throw new IOException("Symlinked source projection");
                Map<String, Object> pin = receipt(source);
                if (!pin.get("sha256").equals(row.get("sha256")) || !hashes.add((String) pin.get("sha256")))
                    throw new IllegalArgumentException("Changed or duplicate source projection: " + key);
                String raw;
                try (var stream = Files.newInputStream(source)) {
                    byte[] bytes = stream.readNBytes(16 * 1024 * 1024 + 1);
                    if (bytes.length > 16 * 1024 * 1024) throw new IOException("Oversized source projection");
                    raw = new String(bytes, StandardCharsets.UTF_8);
                }
                var game = WebDiplomacyAdapter.readCatalogProjection(raw);
                if (!game.key().equals(key) || !game.pressType().equals("NoPress"))
                    throw new IllegalArgumentException("Expected reviewed human no-press game " + key);
                if (!payloads.add(game.sourceHash()))
                    throw new IllegalArgumentException("Duplicate source payload: " + key);
                Set<Integer> years = new HashSet<>();
                for (var frame : game.frames()) {
                    if (!frame.name().equals("Builds")) continue;
                    if (!years.add(frame.moment().year()))
                        throw new IllegalArgumentException("Duplicate adjustment year: " + key);
                    GameState_Adjustments state = position(frame.moment().year(), frame.board());
                    List<AdjustmentOrder> orders = WebDiplomacyAdapter.adjustments(frame, state.board());
                    for (Nation power : Nation.values()) {
                        var balance = new LegalOrderGenerator().generate(state, power).adjustmentBalance();
                        if (balance.isBalanced()) continue;
                        AdjustmentEncoding encoding = new AdjustmentEncoding(state, power);
                        List<AdjustmentEncoding.Decision> decisions;
                        try {
                            decisions = encoding.encode(orders.stream().filter(o -> o.owner() == power).toList());
                        } catch (IllegalArgumentException exception) {
                            write(rejections, object("game_key", key, "year", frame.moment().year(),
                                    "power", power.name(), "reason", exception.getMessage()));
                            continue;
                        }
                        if (decisions.stream().noneMatch(d -> d.features().size() > 1)) continue;
                        write(examples, object("schema", "jreferee-adjustment-example-v1",
                                "source", "WEBDIPLOMACY", "game_key", key, "payload_sha256", game.sourceHash(),
                                "split", split, "year", frame.moment().year(), "power", power.name(),
                                "kind", encoding.kind(), "decisions", decisions.stream()
                                        .map(d -> object("features", d.features(), "selected", d.selected())).toList()));
                        counts.merge(split + "_" + encoding.kind(), 1, Integer::sum);
                    }
                }
                if (!pin.equals(receipt(source))) throw new IOException("Projection changed during export");
                sources.add(object("game_key", key, "split", split, "projection", pin,
                        "source_payload_sha256", game.sourceHash()));
            }
        }
        if (counts.isEmpty()) throw new IllegalArgumentException("No usable adjustment examples; inspect rejections.jsonl");
        if (!requestPin.equals(receipt(requests))) throw new IOException("Approvals changed during export");
        Files.writeString(output.resolve("manifest.json"), SelfPlayFiles.json(object(
                "schema", "jreferee-adjustment-dataset-v1", "complete", true, "split_seed", 7,
                "feature_names", AdjustmentEncoding.FEATURES, "approval_manifest", requestPin,
                "provenance", "CALLER_REVIEWED_HUMAN_SUBMISSIONS", "test_opened", false,
                "sources", sources, "counts", counts,
                "files", object("examples.jsonl", receipt(output.resolve("examples.jsonl")),
                        "rejections.jsonl", receipt(output.resolve("rejections.jsonl"))))) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        System.out.println("Adjustment examples: " + counts + "; inspect " + output.resolve("rejections.jsonl"));
    }

    public static GameState_Adjustments position(int year, BoardState board) {
        // Winter legality depends on post-retreat locations and recorded ownership.
        var movement = new MovementProcessor(MovementProcessor.Policy.JUDGE, 1, 0)
                .process(new MovementInput(board.locations(), List.of()));
        var retreats = new RetreatProcessor().process(new RetreatInput(movement, List.of()));
        return new GameState_Adjustments(new GameMoment(year, GamePhase.WINTER_ADJUSTMENT), board, retreats);
    }

    private static Map<String, Object> receipt(Path path) throws IOException {
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static void write(BufferedWriter writer, Map<String, Object> row) throws IOException {
        writer.write(SelfPlayFiles.json(row));
        writer.newLine();
    }
}
