package ui.fx;

import game.record.GameHistory;
import io.GameHistoryJson;
import io.json.JsonReader;
import parsing.diplobn.DiploBNParser;
import parsing.webdiplomacy.WebDiplomacyParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** Read-only access to the same catalog schema used by GameBrowserServer. */
public final class GameLibrary {

    public static final int PAGE_SIZE = 50;
    private static final String COLUMNS =
            "catalog_id, source_type, external_key, title, competition, source_phase_count";
    private static final String SEARCH = """
            WHERE lower(coalesce(title, '')) LIKE ? ESCAPE '\\'
               OR lower(coalesce(competition, '')) LIKE ? ESCAPE '\\'
               OR lower(external_key) LIKE ? ESCAPE '\\'
               OR lower(catalog_id) LIKE ? ESCAPE '\\'
               OR lower(source_type) LIKE ? ESCAPE '\\'
            """;

    public record GameSummary(String id, String source, String externalKey,
                              String title, String competition, int phaseCount) {
        public String displayTitle() {
            return title == null || title.isBlank() ? externalKey : title;
        }
    }

    public record Page(List<GameSummary> games, long offset, long total) {
        public Page { games = List.copyOf(games); }
        public boolean hasPrevious() { return offset > 0; }
        public boolean hasNext() { return offset + games.size() < total; }
    }

    public record LoadedGame(String title, GameHistory history) {}
    public sealed interface Opened permits Database, History {}
    public record Database(GameLibrary library, Page page) implements Opened {}
    public record History(LoadedGame game) implements Opened {}

    private final Path path;
    private final String url;

    public GameLibrary(Path path) throws IOException, SQLException {
        this.path = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(this.path))
            throw new IOException("Database not found: " + this.path);
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException exception) {
            throw new IOException("Add JReferee's sqlite-jdbc library to the runtime classpath.", exception);
        }
        url = "jdbc:sqlite:" + this.path.toUri().toASCIIString() + "?mode=ro";
        try (Connection connection = connect();
             Statement statement = connection.createStatement();
             ResultSet ignored = statement.executeQuery(
                     "SELECT " + COLUMNS + ", source_payload FROM catalog_game LIMIT 0")) {
            // Validate the existing schema without creating tables or running migrations.
        } catch (SQLException exception) {
            throw new SQLException("Cannot read the JReferee catalog. Expected catalog_game "
                    + "with source_type and source_payload. " + exception.getMessage(), exception);
        }
    }

    public Path path() { return path; }

    public Page page(String search, long requestedOffset) throws SQLException {
        Objects.requireNonNull(search);
        if (requestedOffset < 0)
            throw new IllegalArgumentException("Page offset must be nonnegative");
        String pattern = "%" + search.strip().toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        try (Connection connection = connect()) {
            connection.setAutoCommit(false);
            long total;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM catalog_game " + SEARCH)) {
                bindSearch(statement, pattern);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    total = rows.getLong(1);
                }
            }
            long offset = total == 0 ? 0
                    : Math.min(requestedOffset, ((total - 1) / PAGE_SIZE) * PAGE_SIZE);
            List<GameSummary> games = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM catalog_game " + SEARCH
                            + " ORDER BY lower(coalesce(title, '')), catalog_id LIMIT ? OFFSET ?")) {
                bindSearch(statement, pattern);
                statement.setInt(6, PAGE_SIZE);
                statement.setLong(7, offset);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next())
                        games.add(new GameSummary(rows.getString("catalog_id"),
                                rows.getString("source_type"), rows.getString("external_key"),
                                rows.getString("title"), rows.getString("competition"),
                                rows.getInt("source_phase_count")));
                }
            }
            connection.commit();
            return new Page(games, offset, total);
        }
    }

    public LoadedGame load(String id) throws SQLException {
        String source;
        String title;
        String payload;
        try (Connection connection = connect();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT source_type, title, external_key, source_payload "
                             + "FROM catalog_game WHERE catalog_id = ?")) {
            statement.setString(1, Objects.requireNonNull(id));
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next())
                    throw new SQLException("Game no longer exists in the catalog: " + id);
                source = rows.getString("source_type");
                title = rows.getString("title");
                if (title == null || title.isBlank())
                    title = rows.getString("external_key");
                payload = rows.getString("source_payload");
            }
        }
        if (source == null || payload == null)
            throw new IllegalArgumentException("Game " + id + " has no source type or stored payload");
        GameHistory history = switch (source) {
            case "DIPLOBN" -> new DiploBNParser().parse(payload).history();
            case "WEBDIPLOMACY" -> new WebDiplomacyParser().parse(payload);
            case "JREFEREE_RECORD" -> GameHistoryJson.read(payload);
            case "LOCAL_FILE" -> decodeJson(payload, title).history();
            default -> throw new IllegalArgumentException("Unsupported catalog source: " + source);
        };
        return new LoadedGame(title + " [" + source + "]", history);
    }

    /** Detects SQLite by its file header; JSON is dispatched by its source schema. */
    public static Opened open(Path path) throws IOException, SQLException {
        byte[] header;
        try (var input = Files.newInputStream(path)) {
            header = input.readNBytes(16);
        }
        if (Arrays.equals(header, "SQLite format 3\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            GameLibrary library = new GameLibrary(path);
            return new Database(library, library.page("", 0));
        }
        return new History(readJson(path));
    }

    public static LoadedGame readJson(Path path) throws IOException {
        return decodeJson(Files.readString(path), path.getFileName().toString());
    }

    private static LoadedGame decodeJson(String payload, String title) {
        if (!(JsonReader.read(payload) instanceof Map<?, ?> root))
            throw new IllegalArgumentException("Expected a JSON game object");
        Object schema = root.get("schema");
        if ("jreferee-game-history-v1".equals(schema))
            return new LoadedGame(title, GameHistoryJson.read(payload));
        if ("jreferee-webdiplomacy-raw-v1".equals(schema))
            return new LoadedGame(title, new WebDiplomacyParser().parse(payload));
        if (schema == null && root.containsKey("GamePhases")) {
            var game = new DiploBNParser().parse(payload);
            String label = game.gameLabel();
            return new LoadedGame(label == null || label.isBlank() ? title : label, game.history());
        }
        throw new IllegalArgumentException("Unsupported JSON format. Expected a DiploBN game "
                + "(GamePhases), a jreferee-webdiplomacy-raw-v1 bundle, "
                + "or a jreferee-game-history-v1 archive."
                + (schema == null ? "" : " Found schema: " + schema));
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url);
    }

    private static void bindSearch(PreparedStatement statement, String pattern) throws SQLException {
        for (int index = 1; index <= 5; index++)
            statement.setString(index, pattern);
    }
}
