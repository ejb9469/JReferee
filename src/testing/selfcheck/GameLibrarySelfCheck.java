package testing.selfcheck;

import game.record.GameHistory;
import io.GameHistoryJson;
import io.catalog.*;
import io.persistence.SQLiteCatalogStore;
import parsing.ParseException;
import parsing.backstabbr.BackstabbrParser;
import parsing.diplobn.DiploBNParser;
import parsing.webdiplomacy.WebDiplomacyParser;
import ui.fx.GameLibrary;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Exercises the desktop viewer's read-only loader without starting JavaFX. */
public final class GameLibrarySelfCheck {

    private static int checks;

    private GameLibrarySelfCheck() { }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "game-library-");
        Path database = root.resolve("catalog.sqlite");
        Path json = root.resolve("backstabbr.json");
        try {
            String backstabbr = BackstabbrParserSelfCheck.bundle();
            GameHistory expected = new BackstabbrParser().parse(backstabbr);
            String diplobn = Files.readString(Path.of("src/resources/diplobn/valid-complete-game.json"));
            String web = WebDiplomacyParserSelfCheck.overlappingBundle();
            Map<GameSource, String> payloads = new EnumMap<>(GameSource.class);
            payloads.put(GameSource.BACKSTABBR, backstabbr);
            payloads.put(GameSource.LOCAL_FILE, backstabbr);
            payloads.put(GameSource.DIPLOBN, diplobn);
            payloads.put(GameSource.WEBDIPLOMACY, web);
            payloads.put(GameSource.JREFEREE_RECORD, GameHistoryJson.write(expected));
            Map<GameSource, Integer> phaseCounts = Map.of(
                    GameSource.BACKSTABBR, expected.positions().size(),
                    GameSource.LOCAL_FILE, expected.positions().size(),
                    GameSource.DIPLOBN, new DiploBNParser().parse(diplobn).history().positions().size(),
                    GameSource.WEBDIPLOMACY, new WebDiplomacyParser().parse(web).positions().size(),
                    GameSource.JREFEREE_RECORD, expected.positions().size());
            Map<GameSource, CatalogGame> stored = new EnumMap<>(GameSource.class);
            try (SQLiteCatalogStore store = new SQLiteCatalogStore(database)) {
                GameCatalog catalog = new GameCatalog(store);
                for (var entry : payloads.entrySet()) {
                    GameSource source = entry.getKey();
                    URI url = URI.create("https://example.invalid/game/" + source);
                    String title = source == GameSource.BACKSTABBR || source == GameSource.LOCAL_FILE
                            ? "Backstabbr " + source : source.name();
                    stored.put(source, catalog.catalog(new GameSourceReference(source, "fixture", url, url),
                            title, null, entry.getValue(), SourceFingerprints.sha256Hex(entry.getValue()),
                            phaseCounts.get(source)));
                }
            }
            byte[] before = Files.readAllBytes(database);
            GameLibrary library = new GameLibrary(database);
            var loaded = library.load(stored.get(GameSource.BACKSTABBR).id().value().toString());
            require(loaded.history().equals(expected), "Backstabbr catalog loading changed source history");
            require(loaded.title().endsWith("[BACKSTABBR]"), "Loaded title lost Backstabbr provenance");
            require(library.load(stored.get(GameSource.LOCAL_FILE).id().value().toString())
                    .history().equals(expected), "Local Backstabbr bundles must use the same parser");
            for (var entry : stored.entrySet()) {
                var game = library.load(entry.getValue().id().value().toString());
                require(game.history().positions().size() == phaseCounts.get(entry.getKey()),
                        "Source loading failed for " + entry.getKey());
            }
            require(library.page("", 0).total() == stored.size(), "Catalog listing lost a source");
            require(GameLibrary.open(database) instanceof GameLibrary.Database opened
                            && opened.page().total() == stored.size(),
                    "Opening a SQLite catalog must preserve its game list");
            for (CatalogSearch.MatchMode mode : CatalogSearch.MatchMode.values()) {
                var filtered = library.page(new GameLibrary.Query("Backstabbr", List.of("Someone"), mode), 0);
                require(filtered.total() == 0 && filtered.withoutParticipantNames() == 2,
                        "Participant filters must report unavailable Backstabbr names");
            }
            for (GameSource source : List.of(GameSource.BACKSTABBR, GameSource.LOCAL_FILE))
                require(CatalogSearch.participantNames(source, backstabbr).isEmpty(),
                        "Backstabbr participant names must not be invented");
            try {
                CatalogSearch.participantNames(GameSource.BACKSTABBR, "{\"schema\":\"unrelated\"}");
                throw new AssertionError("Mismatched Backstabbr participant schema accepted");
            } catch (ParseException expectedFailure) {
                checks++;
            }

            Files.writeString(json, backstabbr);
            require(GameLibrary.readJson(json).history().equals(expected),
                    "Raw Backstabbr JSON must retain all snapshots and source results");
            require(GameLibrary.open(json) instanceof GameLibrary.History opened
                            && opened.game().history().equals(expected),
                    "Opening a raw bundle must detect the Backstabbr schema");
            Files.writeString(json, backstabbr.replace("\"sha256\":\"", "\"sha256\":\"0"));
            try {
                GameLibrary.readJson(json);
                throw new AssertionError("Corrupted Backstabbr fingerprint accepted");
            } catch (ParseException expectedFailure) {
                checks++;
            }
            require(Arrays.equals(before, Files.readAllBytes(database)), "Viewing changed the catalog");
        } finally {
            Files.deleteIfExists(json);
            for (String suffix : List.of("-journal", "-wal", "-shm", ""))
                Files.deleteIfExists(database.resolveSibling(database.getFileName() + suffix));
            Files.deleteIfExists(root);
        }
        System.out.println("GameLibrarySelfCheck passed: " + checks + " checks");
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
        checks++;
    }

}