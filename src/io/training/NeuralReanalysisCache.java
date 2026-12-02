package io.training;

import domain.Constants;

import agents.encoding.EncodingPurpose;
import agents.encoding.NeuralMovementSpec;
import agents.execution.*;
import agents.search.PaperSearchProfile;
import domain.Nation;
import game.Game;
import game.GameState_Movement;
import io.catalog.SourceFingerprints;
import performance.AgentPerformance;
import parsing.webdiplomacy.WebDiplomacyAdapter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

import static io.training.SelfPlayFiles.object;

/** Fresh search distributions on admitted TRAIN boards, with original source grouping. */
@Deprecated(forRemoval = false)
public final class NeuralReanalysisCache {

    public static final String SCHEMA       = "jreferee-position-reanalysis-cache-v1";
    public static final String SPLIT_RULE   = "SOURCE_GAME:SHA256(7+LF+source+LF+key):first16hex_unsigned_mod100";

    private NeuralReanalysisCache() { }

    public record Input(WebDiplomacyAdapter.SourceGame source, String projectionHash,
                        List<Integer> turns, GameRunner.Options options) {
        public Input {
            turns = List.copyOf(turns);
            require(MovementFingerprints.split("WEBDIPLOMACY", source.key()).equals("TRAIN"),
                    "Held-out boards cannot enter reanalysis");
            require(projectionHash.matches("[0-9a-f]{64}") && !turns.isEmpty()
                    && turns.equals(turns.stream().distinct().sorted().toList()), "Invalid reanalysis selection");
            require(options.agents().values().stream().allMatch(seat ->
                            seat.method() == AgentSettings.Method.DIL_PIKL
                                    && seat.rootGenerator() == AgentSettings.Generator.COHERENT_GRU_HYBRID),
                    "Reanalysis requires frozen hybrid DiL search");
        }
    }

    public static String logicalKey(String sourceKey) {
        return SourceFingerprints.sha256Hex("jreferee-reanalysis-source-v1\nWEBDIPLOMACY\n" + sourceKey);
    }

    public static void write(List<Input> input, byte[] admission, Path output, Consumer<String> progress)
            throws IOException {
        List<Input> games = input.stream().sorted(Comparator.comparing(game -> logicalKey(game.source().key())))
                .toList();
        require(!games.isEmpty() && games.size() <= 8, "A reanalysis cache requires 1..8 source games");
        require(games.stream().map(game -> game.source().key()).distinct().count() == games.size(),
                "Duplicate source game");
        Files.createDirectory(output);
        Files.createDirectory(output.resolve("policy"));
        Files.write(output.resolve("admission.json"), admission, StandardOpenOption.CREATE_NEW);
        Files.writeString(output.resolve("movement-specification.json"), NeuralMovementSpec.toJson(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        write(output.resolve("policy-specification.json"), NeuralSelfPlayCache.specification());
        List<Map<String, Object>> shards = new ArrayList<>();
        long examples = 0;
        try (var index = Files.newBufferedWriter(output.resolve("games.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW)) {
            for (int gameIndex = 0; gameIndex < games.size(); gameIndex++) {
                GameWorkerTasks.checkInterrupted();
                Input game = games.get(gameIndex);
                var source = game.source();
                var configuration = SelfPlayDataset.configuration(game.options());
                List<NeuralSelfPlayCache.PolicyRoot> roots = analyze(game, progress);
                require(roots.size() == game.turns().size(), "Selected movement roots are missing");
                var report = NeuralSelfPlayCache.writePolicy(roots, configuration, gameIndex,
                        output, EncodingPurpose.TRAIN, shards);
                require(report.examples() > 0 && report.nonDil() == 0 && report.nonMovement() == 0,
                        "Reanalysis produced no usable search targets");
                examples += report.examples();
                String key = logicalKey(source.key());
                var row = object(
                        "game_index", gameIndex,
                        "game_id", UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(),
                        "logical_key", key, "archive_sha256", source.sourceHash(),
                        "source", "WEBDIPLOMACY", "game_key", source.key(), "split", "TRAIN",
                        "press_type", source.pressType(), "projection_sha256", game.projectionHash(),
                        "turns", game.turns(), "configuration", NeuralSelfPlayCache.configuration(configuration),
                        "policy_examples", report.examples(), "value_positions", 0);
                index.write(SelfPlayFiles.json(row));
                index.newLine();
            }
        }
        String fingerprint = SourceFingerprints.sha256Hex(SCHEMA + "\n7\n"
                + ValueDatasetJson.hash(output.resolve("games.jsonl")) + "\n"
                + ValueDatasetJson.hash(output.resolve("admission.json")));
        var manifest = object(
                "schema", SCHEMA, "complete", true, "byte_order", "LITTLE_ENDIAN",
                "dataset_fingerprint", fingerprint, "split_seed", "7", "split_rule", SPLIT_RULE,
                "test_opened", false, "held_out_boards_opened", false,
                "target_source", "FROZEN_ENGINE_SEARCH", "archived_order_targets", false,
                "terminal_value_targets", false, "games", games.size(), "policy_examples", examples,
                "value_positions", 0,
                "admission", receipt(output.resolve("admission.json")),
                "movement_specification", receipt(output.resolve("movement-specification.json")),
                "policy_specification", receipt(output.resolve("policy-specification.json")),
                "game_index", receipt(output.resolve("games.jsonl")),
                "policy_splits", object("TRAIN", shards, "VALIDATION", List.of()));
        write(output.resolve("manifest.pending"), manifest);
        Files.move(output.resolve("manifest.pending"), output.resolve("manifest.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static List<NeuralSelfPlayCache.PolicyRoot> analyze(Input input, Consumer<String> progress)
            throws IOException {
        List<NeuralSelfPlayCache.PolicyRoot> roots = new ArrayList<>();
        for (var frame : input.source().frames()) {
            if (!frame.name().equals("Diplomacy") || !input.turns().contains(frame.turn()))
                continue;
            GameWorkerTasks.checkInterrupted();
            var state = new GameState_Movement(frame.moment(), frame.board());
            require(state.moment().year() <= input.options().lastYear(), "Root exceeds the search year bound");
            Map<Nation, Integer> centers = new EnumMap<>(Nation.class);
            state.board().owners().values().forEach(power -> centers.merge(power, 1, Integer::sum));
            require(centers.values().stream().noneMatch(count -> count >= Constants.SOLO_SUPPLY_CENTERS), "Cannot reanalyze a terminal board");
            List<SelfPlayDataset.Decision> decisions = new ArrayList<>();
            for (Nation power : state.aliveNations()) {
                GameWorkerTasks.checkInterrupted();
                Game simulation = input.options().createGame(state);
                var decision = input.options().agents().get(power).decide(simulation, power, input.options(),
                        GameRunner.decisionSeed(input.options().seed(), state.moment(), power, 0),
                        GameRunner.decisionSeed(input.options().seed(), state.moment(), power, 1),
                        GameRunner.decisionSeed(input.options().seed(), state.moment(), power, 2),
                        AgentPerformance.disabled());
                require(simulation.snapshot().equals(state) && simulation.getSnapshot() == null
                        && simulation.processorHistory().isEmpty(), "Search changed the source board");
                decisions.add(new SelfPlayDataset.Decision(power, Optional.of(PaperSearchProfile.forState(state)),
                        decision.pools(), decision.distribution(), decision.searchResult(), decision.selectedIndex(),
                        decision.searchSeed(), decision.rolloutSeed(), decision.selectionSeed(), decision.elapsedNanos()));
            }
            roots.add(new NeuralSelfPlayCache.PolicyRoot(state, decisions));
            progress.accept("[REANALYSIS] " + input.source().key() + " turn=" + frame.turn());
        }
        return roots;
    }

    private static Map<String, Object> receipt(Path path) throws IOException {
        return object("bytes", Files.size(path), "sha256", ValueDatasetJson.hash(path));
    }

    private static void write(Path path, Object value) throws IOException {
        Files.writeString(path, SelfPlayFiles.json(value) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new IllegalArgumentException(message);
    }
}