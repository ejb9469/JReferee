package ui;

import agents.execution.GameRunner;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import contracts.OrderForm;
import domain.Constants;
import domain.Nation;
import domain.Province;
import game.record.*;
import io.GameHistoryJson;
import parsing.backstabbr.BackstabbrParser;
import parsing.webdiplomacy.WebDiplomacyParser;
import parsing.diplobn.DiploBNGame;
import parsing.diplobn.DiploBNParser;
import phase.UnitId;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.json.JsonEscaper.appendString;


/**
 * Read-only browser for cataloged snapshots or a completed agent game.
 *
 * <p>Stored snapshots are not replayed or adjudicated. Movement snapshots
 * are independently passed to the currently registered detectives.
 * Recorded games retain their actual orders and outcomes; browsing them
 * performs no additional adjudication and requires no database.</p>
 */
public final class GameBrowserServer implements AutoCloseable {


    // Constants \\

    private static final int PAGE_SIZE = 50;
    private static final int MAX_QUERY_LENGTH = 200;

    private static final String GAME_COLUMNS = """
            catalog_id, source_type, external_key, title,
            competition, source_phase_count
            """;

    private static final String SEARCH = """
            WHERE (
                lower(coalesce(title, '')) LIKE ? ESCAPE '\\'
                OR lower(coalesce(competition, '')) LIKE ? ESCAPE '\\'
                OR lower(external_key) LIKE ? ESCAPE '\\'
                OR lower(catalog_id) LIKE ? ESCAPE '\\'
            )
            """;


    // Core state \\

    private final List<Database> databases;
    private final GameRunner.Result recordedGame;
    private final String recordedPayload;
    private final HttpServer server;
    private final ExecutorService executor;
    private final Map<String, Asset> assets;

    private boolean closed;


    // Construction \\

    public GameBrowserServer(
            Path database,
            int port,
            Path assetRoot
    ) throws IOException, SQLException, ClassNotFoundException {

        this(List.of(database), port, assetRoot);

    }

    public GameBrowserServer(
            List<Path> databases,
            int port,
            Path assetRoot
    ) throws IOException, SQLException, ClassNotFoundException {
        this(databases(databases), null, port, assetRoot);
    }

    public GameBrowserServer(
            GameRunner.Result result,
            int port,
            Path assetRoot
    ) throws IOException {
        this(List.of(), Objects.requireNonNull(result, "result"), port, assetRoot);
    }

    private static List<Database> databases(List<Path> paths)
            throws SQLException, ClassNotFoundException {

        Objects.requireNonNull(paths, "databases");
        if (paths.isEmpty())
            throw new IllegalArgumentException("At least one database is required");

        Set<Path> seen = new HashSet<>();
        List<Database> databases = new ArrayList<>();
        for (Path path : paths) {
            Path normalized = Objects.requireNonNull(path, "database").toAbsolutePath().normalize();
            if (!seen.add(normalized))
                throw new IllegalArgumentException("Database specified more than once: " + normalized);
            databases.add(new Database(Integer.toString(databases.size()),
                    normalized.toString(), databaseUrl(normalized)));
        }
        return List.copyOf(databases);
    }

    private static String databaseUrl(Path database)
            throws SQLException, ClassNotFoundException {

        Objects.requireNonNull(database, "database");
        Path databasePath = database.toAbsolutePath().normalize();

        if (!Files.isRegularFile(databasePath))
            throw new IllegalArgumentException(
                    "Database not found: " + databasePath);

        Class.forName("org.sqlite.JDBC");

        String url =
                "jdbc:sqlite:" + databasePath.toUri().toASCIIString() + "?mode=ro";

        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement();
             ResultSet ignored = statement.executeQuery(
                     "SELECT " + GAME_COLUMNS
                             + ", source_payload FROM catalog_game LIMIT 0")) {
            // Verify the existing schema without initializing or changing it.
        }

        return url;

    }

    private GameBrowserServer(
            List<Database> databases, GameRunner.Result recordedGame, int port, Path assetRoot
    ) throws IOException {

        Objects.requireNonNull(assetRoot, "assetRoot");
        if (port < 0 || port > 65535)
            throw new IllegalArgumentException("Port must be between 0 and 65535");

        this.databases = databases;
        this.recordedGame = recordedGame;

        this.assets = Map.of(
                "/", asset(assetRoot.resolve("games.html"), "text/html"),
                "/ui/games.js", asset(
                        assetRoot.resolve("games.js"), "text/javascript"),
                "/ui/games-detectives.js", asset(
                        assetRoot.resolve("games-detectives.js"), "text/javascript"),
                "/ui/games.css", asset(
                        assetRoot.resolve("games.css"), "text/css"),
                "/ui/games-detectives.css", asset(
                        assetRoot.resolve("games-detectives.css"), "text/css"),
                "/ui/openings.css", asset(
                        assetRoot.resolve("openings.css"), "text/css"),
                "/ui/maps/standard.svg", asset(
                        assetRoot.resolve("maps/standard.svg"), "image/svg+xml"));

        this.recordedPayload = recordedGame == null ? null : recordedGameJson();

        this.server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                0);

        this.executor = Executors.newFixedThreadPool(2);

        server.setExecutor(executor);
        server.createContext("/", this::handle);

    }


    // Lifecycle \\

    public void start() {
        server.start();
    }

    public InetSocketAddress address() {
        return server.getAddress();
    }

    @Override
    public synchronized void close() {

        if (closed)
            return;

        closed = true;
        server.stop(0);
        executor.shutdownNow();

    }


    // HTTP routing \\

    private void handle(HttpExchange exchange) throws IOException {

        try {

            if (!trustedRequest(exchange)) {
                send(exchange, 403, "text/plain", bytes("Forbidden"));
                return;
            }

            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                send(exchange, 405, "text/plain", bytes("Method Not Allowed"));
                return;
            }

            String path = exchange.getRequestURI().getPath();

            if (path.equals("/api/games")) {

                Map<String, String> query =
                        query(exchange, Set.of("q", "offset"));

                String search = query.getOrDefault("q", "").strip();

                if (search.length() > MAX_QUERY_LENGTH)
                    throw new RequestFailure(400, "Search text is too long");

                int offset;

                try {
                    offset = Integer.parseInt(query.getOrDefault("offset", "0"));
                } catch (NumberFormatException exception) {
                    throw new RequestFailure(400, "Invalid offset");
                }

                if (offset < 0)
                    throw new RequestFailure(400, "Offset must not be negative");

                sendJson(exchange, gamesJson(search, offset));
                return;

            }

            if (path.equals("/api/game")) {

                Map<String, String> query = query(exchange, Set.of("id", "database"));
                String id = query.get("id");

                if (id == null || id.isBlank() || id.length() > 128)
                    throw new RequestFailure(400, "A catalog ID is required");

                sendJson(exchange, gameJson(id, query.get("database")));
                return;

            }

            Asset asset = assets.get(path);

            if (asset == null) {
                send(exchange, 404, "text/plain", bytes("Not Found"));
                return;
            }

            send(exchange, 200, asset.contentType(), asset.content());

        } catch (RequestFailure exception) {

            sendError(exchange, exception.status, exception.getMessage());

        } catch (SQLException exception) {

            exception.printStackTrace(System.err);
            sendError(exchange, 500, "Unable to read the game database");

        } catch (RuntimeException exception) {

            exception.printStackTrace(System.err);
            sendError(exchange, 500, "Unable to prepare the requested game");

        } finally {

            exchange.close();

        }

    }

    private boolean trustedRequest(HttpExchange exchange) {

        String host = exchange.getRequestHeaders().getFirst("Host");
        String port = ":" + address().getPort();

        if (!("127.0.0.1" + port).equals(host)
                && !("localhost" + port).equals(host))
            return false;

        String origin = exchange.getRequestHeaders().getFirst("Origin");

        return origin == null || origin.equals("http://" + host);

    }

    private static Map<String, String> query(
            HttpExchange exchange,
            Set<String> allowed
    ) {

        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty())
            return Map.of();

        if (raw.length() > 4096)
            throw new RequestFailure(400, "Query is too long");

        Map<String, String> result = new LinkedHashMap<>();

        try {

            for (String parameter : raw.split("&")) {

                String[] parts = parameter.split("=", 2);

                String key = URLDecoder.decode(
                        parts[0], StandardCharsets.UTF_8);

                String value = parts.length == 2
                        ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8)
                        : "";

                if (!allowed.contains(key)
                        || result.putIfAbsent(key, value) != null)
                    throw new RequestFailure(
                            400, "Unknown or repeated parameter");

            }

        } catch (IllegalArgumentException exception) {

            throw new RequestFailure(400, "Invalid query encoding");

        }

        return result;

    }


    // Database access \\

    private static Connection connect(Database database) throws SQLException {
        return DriverManager.getConnection(database.url());
    }

    private Database database(String id) {
        if (id == null) {
            if (databases.size() == 1)
                return databases.getFirst();
            throw new RequestFailure(400, "A database ID is required");
        }
        if (id.isBlank())
            throw new RequestFailure(400, "A database ID is required");
        return databases.stream().filter(database -> database.id().equals(id)).findFirst()
                .orElseThrow(() -> new RequestFailure(404, "Database not found"));
    }

    private String gamesJson(String search, int offset) throws SQLException {

        if (recordedGame != null)
            return recordedGamesJson(search, offset);

        String pattern = "%" + search.toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_") + "%";

        StringBuilder out = new StringBuilder();
        long total = 0;
        long remainingOffset = offset;
        int listed = 0;

        for (Database database : databases) {
            try (Connection connection = connect(database)) {

                connection.setAutoCommit(false);
                long count;

                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM catalog_game " + SEARCH)) {

                    bindSearch(statement, pattern);

                    try (ResultSet rows = statement.executeQuery()) {
                        rows.next();
                        count = rows.getLong(1);
                    }

                }

                total += count;
                if (remainingOffset >= count) {
                    remainingOffset -= count;
                } else if (listed < PAGE_SIZE) {

                    String sql = "SELECT " + GAME_COLUMNS
                            + " FROM catalog_game " + SEARCH
                            + " ORDER BY lower(coalesce(title, '')), catalog_id"
                            + " LIMIT ? OFFSET ?";

                    try (PreparedStatement statement = connection.prepareStatement(sql)) {

                        bindSearch(statement, pattern);
                        statement.setInt(5, PAGE_SIZE - listed);
                        statement.setLong(6, remainingOffset);

                        try (ResultSet rows = statement.executeQuery()) {

                            while (rows.next()) {

                                if (listed > 0)
                                    out.append(',');

                                out.append('{');
                                field(out, "id", rows.getString("catalog_id"));
                                appendDatabase(out, database);
                                out.append(',');
                                field(out, "title", rows.getString("title"));
                                out.append(',');
                                field(out, "competition", rows.getString("competition"));
                                out.append(',');
                                field(out, "source", rows.getString("source_type"));
                                out.append(',');
                                field(out, "externalKey", rows.getString("external_key"));
                                out.append(",\"phaseCount\":")
                                        .append(rows.getInt("source_phase_count"));
                                out.append('}');

                                listed++;

                            }

                        }

                    }
                    remainingOffset = 0;
                }

                connection.commit();

            }

        }

        return "{\"total\":" + total + ",\"offset\":" + offset
                + ",\"limit\":" + PAGE_SIZE + ",\"games\":[" + out + "]}";

    }

    private static void bindSearch(
            PreparedStatement statement,
            String pattern
    ) throws SQLException {

        for (int index = 1; index <= 4; index++)
            statement.setString(index, pattern);

    }

    private String gameJson(String id, String databaseId) throws SQLException {

        if (recordedGame != null) {
            if (databaseId != null)
                throw new RequestFailure(404, "Database not found");
            if (!recordedGame.record().id().toString().equals(id))
                throw new RequestFailure(404, "Recorded game not found");
            return recordedPayload;
        }

        Database database = database(databaseId);
        String payload;
        String title;
        String competition;
        String source;
        String externalKey;

        try (Connection connection = connect(database);
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT source_type, external_key, title, competition,
                            source_payload
                     FROM catalog_game
                     WHERE catalog_id = ?
                     """)) {

            statement.setString(1, id);

            try (ResultSet rows = statement.executeQuery()) {

                if (!rows.next())
                    throw new RequestFailure(404, "Game no longer exists");

                source = rows.getString("source_type");
                externalKey = rows.getString("external_key");
                title = rows.getString("title");
                competition = rows.getString("competition");
                payload = rows.getString("source_payload");

            }

        }

        GameHistory history;

        try {
            switch (source) {
                case "DIPLOBN" -> {
                    DiploBNGame game = new DiploBNParser().parse(payload);
                    history = game.history();
                    if (title == null)
                        title = game.gameLabel();
                    if (competition == null)
                        competition = game.competition();
                }
                case "WEBDIPLOMACY" -> history = new WebDiplomacyParser().parse(payload);
                case "BACKSTABBR" -> history = new BackstabbrParser().parse(payload);
                case "JREFEREE_RECORD" -> history = GameHistoryJson.read(payload);
                default -> throw new IllegalArgumentException("Unsupported game source: " + source);
            }
        } catch (IllegalArgumentException exception) {
            throw new RequestFailure(
                    422, "Stored game payload could not be decoded: "
                    + exception.getMessage());
        }

        StringBuilder out = new StringBuilder("{");

        field(out, "id", id);
        appendDatabase(out, database);
        out.append(',');
        field(out, "title", title);
        out.append(',');
        field(out, "competition", competition);
        out.append(',');
        field(out, "externalKey", externalKey);
        out.append(',');
        field(out, "source", source);
        out.append(',');
        field(out, "rulesetId", history.rulesetId());

        appendColors(out);
        out.append(",\"phases\":[");

        for (int index = 0; index < history.positions().size(); index++) {

            if (index > 0)
                out.append(',');

            appendPhase(out, history.positions().get(index), index, history.rulesetId(), source);

        }

        return out.append("]}").toString();

    }

    private static void appendColors(StringBuilder out) {
        out.append(",\"colors\":{");
        boolean first = true;

        for (Nation nation : Nation.values()) {

            if (!first)
                out.append(',');

            field(out, nation.name(), Constants.nationHex(nation));
            first = false;

        }

        out.append('}');
    }


    // Snapshot serialization \\

    private static void appendPhase(
            StringBuilder out,
            GameHistory.Position phase,
            int index,
            String rulesetId,
            String source
    ) {

        out.append("{\"sourceIndex\":").append(index);
        out.append(",\"sourcePhase\":").append(phase.sourcePhase());
        out.append(',');
        field(out, "status", phase.status());
        out.append(",\"terminal\":").append(phase.terminal());
        out.append(",\"ordersKnown\":").append(phase.ordersKnown());
        out.append(",\"dislodgementsKnown\":").append(phase.dislodgementsKnown());
        out.append(",\"year\":").append(phase.moment().year()).append(',');
        field(out, "phase", phase.moment().gamePhase().name());
        out.append(',');
        field(out, "boardError", phase.boardError());
        out.append(",\"reportedCenters\":").append(GameHistoryJson.reportedCenters(phase.reportedCenters()));

        out.append(",\"board\":").append(phase.board() == null ? "null" :
                BoardSnapshotJsonWriter.toJson(
                        BoardSnapshotMapper.from(
                                phase.moment(),
                                phase.board())));

        appendOrders(out, phase.orders());

        out.append(",\"annotations\":[");

        for (int indexOfAnnotation = 0; indexOfAnnotation < phase.annotations().size(); indexOfAnnotation++) {

            if (indexOfAnnotation > 0)
                out.append(',');

            GameHistory.Annotation annotation = phase.annotations().get(indexOfAnnotation);
            appendAnnotation(out, annotation.nation(), annotation.origin(),
                    annotation.retreatOrder(), annotation.successful(), annotation.reason());
        }

        out.append(']');
        appendDislodged(out, phase.dislodged());
        String contextId = rulesetId != null ? rulesetId : switch (source) {
            case "DIPLOBN" -> "diplobn-standard-browser-structural-v1";
            case "WEBDIPLOMACY" -> "webdiplomacy-classic-browser-structural-v1";
            case "BACKSTABBR" -> "backstabbr-standard-browser-structural-v1";
            default -> "jreferee-browser-structural-v1";
        };
        out.append(",\"investigation\":").append(GameInvestigationJsonWriter.toJson(phase,
                contextId, source.equals("DIPLOBN")));

        out.append('}');

    }


    // Recorded agent games \\

    private String recordedTitle() {
        return "Agent game - seed " + recordedGame.options().seed();
    }

    private String recordedGamesJson(String search, int offset) {
        String id = recordedGame.record().id().toString();
        boolean matches = (recordedTitle() + " " + id).toLowerCase(Locale.ROOT)
                .contains(search.toLowerCase(Locale.ROOT));
        StringBuilder out = new StringBuilder("{\"total\":").append(matches ? 1 : 0);
        out.append(",\"offset\":").append(offset);
        out.append(",\"limit\":").append(PAGE_SIZE).append(',');
        field(out, "autoSelect", id);
        out.append(",\"games\":[");
        if (matches && offset == 0) {
            out.append('{');
            field(out, "id", id);
            out.append(',');
            field(out, "title", recordedTitle());
            out.append(",\"competition\":null,");
            field(out, "source", "JREFEREE");
            out.append(',');
            field(out, "externalKey", id);
            out.append(",\"phaseCount\":").append(recordedGame.record().resolvedPhases().size() + 1);
            out.append('}');
        }
        return out.append("]}").toString();
    }

    private String recordedGameJson() {
        GameRecord record = recordedGame.record();
        StringBuilder out = new StringBuilder("{");
        field(out, "id", record.id().toString());
        out.append(',');
        field(out, "title", recordedTitle());
        out.append(",\"competition\":null,");
        field(out, "externalKey", record.id().toString());
        out.append(',');
        field(out, "source", "JREFEREE");
        out.append(',');
        field(out, "rulesetId", record.rulesetId());
        out.append(',');
        field(out, "summary", recordedGame.reason() + " at " + recordedGame.state().moment()
                + "; " + record.rulesetId()
                + recordedGame.winner().map(nation -> "; winner: " + nation).orElse(""));
        out.append(',');
        field(out, "scoring", recordedGame.options().scoring().name());
        out.append(",\"scores\":{");
        boolean first = true;
        for (var entry : recordedGame.scores().entrySet()) {
            if (!first)
                out.append(',');
            appendString(out, entry.getKey().name());
            out.append(':').append(entry.getValue());
            first = false;
        }
        out.append('}');
        appendColors(out);
        out.append(",\"phases\":[");
        GameHistory history = GameHistory.from(record, recordedGame.state(), "FINAL - " + recordedGame.reason());
        for (int index = 0; index < history.positions().size(); index++) {
            if (index > 0)
                out.append(',');
            appendPhase(out, history.positions().get(index), index, record.rulesetId(), "JREFEREE");
        }
        return out.append("]}").toString();
    }

    private static void appendDislodged(StringBuilder out, Map<UnitId, Province> units) {
        out.append(",\"dislodged\":[");
        boolean first = true;
        for (var unit : units.entrySet()) {
            if (!first)
                out.append(',');
            out.append('{');
            field(out, "nation", unit.getKey().owner().name());
            out.append(',');
            field(out, "type", unit.getKey().unitType().name());
            out.append(',');
            field(out, "province", unit.getValue().name());
            out.append('}');
            first = false;
        }
        out.append(']');
    }

    private static void appendAnnotation(StringBuilder out, Nation nation, Province origin,
                                         boolean retreat, Boolean succeeded, String reason) {
        out.append('{');
        field(out, "nation", nation.name());
        out.append(',');
        field(out, "origin", name(origin));
        out.append(",\"retreatOrder\":").append(retreat);
        out.append(",\"successful\":").append(succeeded);
        out.append(',');
        field(out, "reason", reason);
        out.append('}');
    }

    private static void appendOrders(StringBuilder out, List<GameHistory.Submission> orders) {
        out.append(",\"orders\":[");
        for (int index = 0; index < orders.size(); index++) {
            if (index > 0)
                out.append(',');
            GameHistory.Submission order = orders.get(index);
            out.append('{');
            field(out, "nation", order.owner().name());
            out.append(',');
            field(out, "type", order.orderType().name());
            out.append(',');
            field(out, "unitType", order.unitType() == null ? null : order.unitType().name());
            out.append(',');
            field(out, "origin", name(order.origin()));
            out.append(',');
            field(out, "target", name(order.target()));
            out.append(',');
            field(out, "auxiliaryTarget", name(order.auxiliaryTarget()));
            out.append(',');
            field(out, "text", OrderForm.format(order, order.origin())
                    + (Boolean.TRUE.equals(order.viaConvoy()) ? " VIA CONVOY" : ""));
            out.append(",\"viaConvoy\":").append(order.viaConvoy());
            out.append('}');
        }
        out.append(']');
    }


    // Serialization and HTTP helpers \\

    private static void appendDatabase(StringBuilder out, Database database) {
        out.append(',');
        field(out, "databaseId", database.id());
        out.append(',');
        field(out, "database", database.path());
    }

    private static void field(StringBuilder out, String key, String value) {

        appendString(out, key);
        out.append(':');

        if (value == null)
            out.append("null");
        else
            appendString(out, value);

    }

    private static String name(Province province) {
        return province == null ? null : province.name();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static Asset asset(Path path, String contentType) throws IOException {
        return new Asset(Files.readAllBytes(path), contentType);
    }

    private static void sendJson(HttpExchange exchange, String json)
            throws IOException {
        send(exchange, 200, "application/json", bytes(json));
    }

    private static void sendError(
            HttpExchange exchange,
            int status,
            String message
    ) throws IOException {

        StringBuilder out = new StringBuilder("{");
        field(out, "error", message);

        send(exchange, status, "application/json", bytes(out.append('}').toString()));

    }

    private static void send(
            HttpExchange exchange,
            int status,
            String contentType,
            byte[] content
    ) throws IOException {

        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");

        HttpResponses.send(exchange, status, contentType + "; charset=utf-8", content);

    }


    // Internal types \\

    private record Database(String id, String path, String url) { }

    private record Asset(byte[] content, String contentType) { }

    private static final class RequestFailure extends RuntimeException {

        private final int status;

        private RequestFailure(int status, String message) {
            super(message);
            this.status = status;
        }

    }


}