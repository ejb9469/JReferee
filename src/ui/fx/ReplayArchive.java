package ui.fx;

import _app.PolicyMatchApp;
import contracts.OrderForm;
import domain.*;
import game.*;
import game.record.GameHistory;
import io.Fingerprints;
import io.training.*;
import phase.AdjustmentInput;
import phase.UnitId;
import phase.adjustments.*;
import phase.retreats.RetreatOrder;
import ui.TrainingReplayLibrary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** Training, self-play and match imports using ArchiveReplayApp's verification paths. */
public final class ReplayArchive {

    public record Item(String title, Path directory, String fingerprint) {}

    public sealed interface Source permits LiveSource, SnapshotSource {
        Item item();
        GameHistory load() throws IOException;
    }

    public record LiveSource(ReplayArchive archive, Item item) implements Source {
        @Override public GameHistory load() throws IOException { return archive.load(item); }
    }

    public record SnapshotSource(Item item, GameHistory history) implements Source {
        public SnapshotSource {
            Objects.requireNonNull(item);
            Objects.requireNonNull(history);
        }
        @Override public GameHistory load() { return history; }
    }

    private final Path root;
    private final List<Item> items;
    private final Map<Item, TrainingReplayLibrary.Game> trainingGames = new HashMap<>();
    private final String description;

    public ReplayArchive(Path source, Consumer<String> progress) throws IOException {
        this(source, progress, null, null);
    }

    public ReplayArchive(Path source, Consumer<String> progress, Integer round, Long seed) throws IOException {
        root = source.toRealPath();
        Objects.requireNonNull(progress);
        if (!Files.isDirectory(root))
            throw new IOException("Select a campaign, completed TRAIN/VALIDATION cache, self-play game or match directory.");
        boolean campaign = Files.exists(root.resolve("protocol.json"), LinkOption.NOFOLLOW_LINKS);
        Map<String, Object> manifest = campaign ? Map.of()
                : ValueDatasetJson.parse(read(root.resolve("manifest.json")));
        Object schema = manifest.get("schema");
        List<Item> entries = new ArrayList<>();
        if (campaign || TrainingReplayLibrary.SCHEMA.equals(schema)) {
            var training = new TrainingReplayLibrary(root, round, seed, progress);
            for (var game : training.games()) {
                Item item = new Item(game.title(), game.directory(), game.fingerprint());
                entries.add(item);
                trainingGames.put(item, game);
            }
            items = List.copyOf(entries);
            description = "Bootstrap archive: " + items.size() + " completed game(s); " + training.pendingGames()
                    + " unpublished selected game(s). Histories are receipt-checked on selection. "
                    + "Game titles identify the TRAIN or VALIDATION split. Reopen the directory to refresh.";
            return;
        }
        if (round != null || seed != null)
            throw new IllegalArgumentException("Round and seed filters apply only to training archives.");
        if (SelfPlayFiles.SCHEMA.equals(schema) || SelfPlayFiles.ENDING_SCHEMA.equals(schema)) {
            progress.accept("Verifying completed game " + root.getFileName());
            var game = SelfPlayDataset.open(root);
            entries.add(new Item(root.getFileName() + " / GAME / seed "
                    + game.configuration().seed() + " / " + game.outcome().termination(),
                    root, game.fingerprint()));
        } else if (PolicyMatchApp.SCHEMA.equals(schema) || PolicyMatchApp.ENDING_SCHEMA.equals(schema)) {
            progress.accept("Verifying completed match " + root.getFileName());
            manifest = ValueDatasetJson.parse(PolicyMatchApp.verify(root, progress));
            var receipts = ValueDatasetJson.object(manifest.get("files"));
            var plan = ValueDatasetJson.parse(checked(root.resolve("plan.json"), receipts.get("plan.json")));
            boolean snapshots = "LEARNER_SNAPSHOTS".equals(plan.get("comparison"));
            List<Map<String, Object>> rows = checked(root.resolve("games.jsonl"), receipts.get("games.jsonl"))
                    .lines().map(ValueDatasetJson::parse).toList();
            for (int index = 0; index < rows.size(); index += 2) {
                var a = rows.get(index);
                var b = rows.get(index + 1);
                var reference = "REFERENCE".equals(a.get("side")) ? a : b;
                var candidate = reference == a ? b : a;
                entries.add(item(reference, snapshots ? "INITIAL" : "REFERENCE"));
                entries.add(item(candidate, snapshots ? "TRAINED" : "CANDIDATE"));
            }
        } else {
            throw new IOException("Expected a training campaign, completed TRAIN/VALIDATION cache, self-play game or policy match. "
                    + "Unsupported manifest schema: " + schema);
        }
        items = List.copyOf(entries);
        description = "Archive replay-verified: " + items.size() + " game(s). Select a game to load its turns.";
    }

    public Path root() { return root; }
    public List<Item> items() { return items; }
    public String description() { return description; }

    public GameHistory load(Item item) throws IOException {
        if (!items.contains(item))
            throw new IllegalArgumentException("Game does not belong to this archive");
        Path path = item.directory().toRealPath();
        if (!path.startsWith(root))
            throw new IOException("Game directory is outside the imported archive");
        var training = trainingGames.get(item);
        if (training != null)
            return training.history();
        var game = SelfPlayDataset.open(path);
        if (!game.fingerprint().equals(item.fingerprint()))
            throw new IOException("Game changed after archive verification: " + path);
        return history(game);
    }

    private Item item(Map<String, Object> row, String label) throws IOException {
        Path directory = root.resolve(ValueDatasetJson.text(row, "directory")).toRealPath();
        if (!directory.startsWith(root))
            throw new IOException("Game directory is outside the match: " + directory);
        String title = "Pair " + (ValueDatasetJson.count(row, "pair") + 1) + " / "
                + ValueDatasetJson.text(row, "power") + " / " + label
                + " / seed " + ValueDatasetJson.text(row, "game_seed")
                + " / " + ValueDatasetJson.text(row, "termination");
        return new Item(title, directory, ValueDatasetJson.text(row, "archive_sha256"));
    }

    private static GameHistory history(SelfPlayDataset.GameExample game) {
        List<GameHistory.Position> positions = new ArrayList<>();
        for (var phase : game.phases()) {
            GameState state = phase.state();
            List<OrderForm> selected = new ArrayList<>();
            List<GameHistory.Annotation> notes = new ArrayList<>();
            for (var decision : phase.decisions()) {
                selected.addAll(decision.selected().orders());
                if (decision.selected().orders().isEmpty())
                    notes.add(note(decision.power(), null, false, "No orders selected for this power."));
            }
            List<GameHistory.Submission> orders = new ArrayList<>();
            for (OrderForm order : selected) {
                // UnitId.origin() is the creation province; use the recorded issuing location.
                Object origin = SelfPlayRecorder.order(state, order).get("origin");
                orders.add(GameHistory.Submission.from(order,
                        origin == null ? null : Province.valueOf((String) origin)));
            }
            if (state instanceof GameState_Retreats retreats) {
                for (var unit : retreats.movementResult().dislodgements().values())
                    if (selected.stream().noneMatch(order -> order instanceof RetreatOrder retreat
                            && retreat.unit().equals(unit.unit())))
                        notes.add(note(unit.unit().owner(), unit.displacedFrom(), true,
                                "Implicit disband: no retreat order submitted."));
            }
            if (state instanceof GameState_Adjustments adjustments) {
                var balances = new BalanceCalculator().calculate(new AdjustmentInput(
                        adjustments.moment().year(), adjustments.fallRetreatResult(),
                        adjustments.board().owners(), List.of()));
                for (Nation power : Nation.values()) {
                    long used = selected.stream().filter(order -> order.owner() == power
                            && (order instanceof BuildOrder || order instanceof WaiveOrder)).count();
                    long unused = balances.get(power).availableBuilds() - used;
                    if (unused > 0)
                        notes.add(note(power, null, false, "Implicit waive: " + unused + " unused build(s)."));
                }
            }
            positions.add(position(state, "ARCHIVED", orders, notes, false));
        }
        positions.add(position(game.finalState(), "FINAL - " + game.outcome().termination(),
                List.of(), List.of(), true));
        var configuration = game.configuration();
        return new GameHistory("jreferee-agent-v1:JUDGE:" + configuration.adjudicationTrials()
                + ":" + configuration.adjudicationSeed(), positions);
    }

    private static GameHistory.Annotation note(Nation nation, Province origin, boolean retreat, String text) {
        return new GameHistory.Annotation(nation, origin, retreat, null, text);
    }

    private static GameHistory.Position position(
            GameState state, String status, List<GameHistory.Submission> orders,
            List<GameHistory.Annotation> notes, boolean terminal
    ) {
        Map<UnitId, Province> dislodged = new LinkedHashMap<>();
        if (state instanceof GameState_Retreats retreats)
            retreats.movementResult().dislodgements().forEach(
                    (unit, detail) -> dislodged.put(unit, detail.displacedFrom()));
        return new GameHistory.Position(null, status, state.moment(), state.board(),
                orders, notes, dislodged, true, true, terminal);
    }

    private static String checked(Path path, Object receipt) throws IOException {
        byte[] bytes = bytes(path);
        var expected = ValueDatasetJson.object(receipt);
        if (bytes.length != ValueDatasetJson.count(expected, "bytes")
                || !Fingerprints.sha256Hex(bytes).equals(ValueDatasetJson.text(expected, "sha256")))
            throw new IOException("Match metadata changed after verification: " + path);
        return text(bytes);
    }

    private static String read(Path path) throws IOException {
        return text(bytes(path));
    }

    private static byte[] bytes(Path path) throws IOException {
        int limit = 4 * 1024 * 1024;
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit)
                throw new IOException("Archive metadata exceeds 4 MiB: " + path);
            return bytes;
        }
    }

    private static String text(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }
}