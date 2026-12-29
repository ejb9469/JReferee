package ui.fx;

import domain.Province;
import io.GameHistoryJson;
import io.catalog.CatalogSearch;
import io.json.JsonAccess;
import io.json.JsonReader;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.json;
import static io.training.SelfPlayFiles.object;

/** Portable workspace snapshots, including games that are still unopened in an archive. */
public record ViewerProject(List<Document> documents, List<Node> packages, View view, Catalog catalog) {
    private static final String SCHEMA = "jreferee-viewer-project-v1";
    private static final int MAX_BYTES = 128 * 1024 * 1024;
    static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));

    public ViewerProject {
        documents = List.copyOf(documents);
        packages = List.copyOf(packages);
        Objects.requireNonNull(view);
    }

    public record Document(String id, int turn, Map<String, Object> state) {
        public Document { state = Collections.unmodifiableMap(new LinkedHashMap<>(state)); }
        public Document(GameDocument document, int turn) {
            this(document.id(), turn, document.projectState());
        }
        GameDocument restore() {
            GameDocument document = switch (text(state, "type")) {
                case "recorded" -> RecordedGameDocument.restoreProject(state);
                case "sandbox" -> SandboxDocument.restoreProject(state);
                default -> throw new IllegalArgumentException("Unknown project document type.");
            };
            if (!id.equals(document.id()) || turn < 0 || turn >= document.history().positions().size())
                throw new IllegalArgumentException("Invalid project document identity or selected phase.");
            return document;
        }
    }

    public sealed interface Node permits Folder, Archive, Game, Phase, Pending {
        boolean expanded();
        default List<Node> children() { return List.of(); }
    }
    public record Folder(String name, boolean expanded, List<Node> children) implements Node {
        public Folder { children = List.copyOf(children); }
    }
    public record Archive(Path directory, Integer round, Long seed, String label, String selectedSource,
                          boolean expanded, List<Node> children) implements Node {
        public Archive { children = List.copyOf(children); }
    }
    public record Game(String document, boolean expanded, List<Node> children) implements Node {
        public Game { children = List.copyOf(children); }
    }
    public record Phase(int index, boolean expanded, List<Node> children) implements Node {
        public Phase { children = List.copyOf(children); }
    }
    public record Pending(ReplayArchive.Source source) implements Node {
        @Override public boolean expanded() { return false; }
    }

    public record View(List<Integer> selection, List<Integer> displayed, int activePackage,
                       List<String> selectedOrders, Province province, double zoom,
                       boolean arrows, boolean labels, boolean enterOrders, int tab,
                       double horizontal, double vertical, double sidebar, double width, double height,
                       boolean maximized, double scrollX, double scrollY) {
        public View {
            selection = List.copyOf(selection);
            displayed = List.copyOf(displayed);
            selectedOrders = List.copyOf(selectedOrders);
        }
    }

    public record Catalog(Path path, GameLibrary.Query applied, long offset,
                          GameLibrary.Query draft, String selected) {}
    public record Loaded(ViewerProject project, Map<String, GameDocument> documents) {
        public Loaded { documents = Collections.unmodifiableMap(new LinkedHashMap<>(documents)); }
    }

    /** Does not access archive directories; suitable for comparing live state with a saved baseline. */
    public String stateKey() {
        return json(state());
    }

    private Map<String, Object> state() {
        return object("schema", SCHEMA,
                "documents", documents.stream().map(document -> object("id", document.id(),
                        "turn", document.turn(), "state", document.state())).toList(),
                "packages", packages.stream().map(ViewerProject::nodeState).toList(),
                "view", object("selection", view.selection(), "displayed", view.displayed(),
                        "activePackage", view.activePackage(), "selectedOrders", view.selectedOrders(),
                        "province", view.province() == null ? null : view.province().name(),
                        "zoom", view.zoom(), "arrows", view.arrows(), "labels", view.labels(),
                        "enterOrders", view.enterOrders(), "tab", view.tab(),
                        "horizontal", view.horizontal(), "vertical", view.vertical(), "sidebar", view.sidebar(),
                        "width", view.width(), "height", view.height(), "maximized", view.maximized(),
                        "scrollX", view.scrollX(), "scrollY", view.scrollY()),
                "catalog", catalog == null ? null : object("path", catalog.path().toString(),
                        "applied", queryState(catalog.applied()), "offset", Long.toString(catalog.offset()),
                        "draft", queryState(catalog.draft()), "selected", catalog.selected()));
    }

    private static Map<String, Object> queryState(GameLibrary.Query query) {
        return object("text", query.text(), "participants", query.participants(), "mode", query.mode().name());
    }

    private static Map<String, Object> nodeState(Node node) {
        Map<String, Object> data = switch (node) {
            case Folder folder -> object("kind", "package", "name", folder.name());
            case Archive archive -> object("kind", "archive", "directory", archive.directory().toString(),
                    "round", archive.round(), "seed", archive.seed() == null ? null : archive.seed().toString(),
                    "label", archive.label(), "selectedSource", archive.selectedSource());
            case Game game -> object("kind", "game", "document", game.document());
            case Phase phase -> object("kind", "phase", "index", phase.index());
            case Pending pending -> object("kind", "pending", "title", pending.source().item().title(),
                    "directory", pending.source().item().directory().toString(),
                    "fingerprint", pending.source().item().fingerprint());
        };
        data.put("expanded", node.expanded());
        data.put("children", node.children().stream().map(ViewerProject::nodeState).toList());
        return data;
    }

    private static Map<String, Object> embeddedNode(Node node) throws IOException {
        Map<String, Object> state = nodeState(node);
        if (node instanceof Pending pending)
            state.put("history", JsonReader.read(GameHistoryJson.write(pending.source().load())));
        List<Object> children = new ArrayList<>();
        for (Node child : node.children())
            children.add(embeddedNode(child));
        state.put("children", children);
        return state;
    }

    public void write(Path path) throws IOException {
        Path target = path.toAbsolutePath().normalize();
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".project.json"))
            throw new IOException("Choose a separate .project.json file.");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !SCHEMA.equals(readObject(target).get("schema")))
            throw new IOException("The destination is not a JReferee project. Choose another filename.");
        var state = state();
        List<Object> folders = new ArrayList<>();
        for (Node folder : packages)
            folders.add(embeddedNode(folder));
        state.put("packages", folders);
        byte[] bytes = json(state).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES)
            throw new IOException("Project files must be at most 128 MiB.");
        Path temporary = Files.createTempFile(target.getParent(), ".jreferee-project-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public static Loaded read(Path path) throws IOException {
        var root = readObject(path);
        if (!SCHEMA.equals(root.get("schema")))
            throw new IllegalArgumentException("Expected a JReferee .project.json file.");
        List<Document> states = new ArrayList<>();
        Map<String, GameDocument> documents = new LinkedHashMap<>();
        for (Object value : JSON.array(root.get("documents"), "documents")) {
            var row = JSON.object(value, "document");
            var state = new Document(text(row, "id"), integer(row, "turn"),
                    JSON.object(row.get("state"), "document.state"));
            if (documents.putIfAbsent(state.id(), state.restore()) != null)
                throw new IllegalArgumentException("Duplicate project document.");
            states.add(state);
        }
        List<Node> packages = new ArrayList<>();
        for (Object value : JSON.array(root.get("packages"), "packages"))
            packages.add(readNode(value, 0));
        var row = JSON.object(root.get("view"), "view");
        View view = new View(indices(row.get("selection")), indices(row.get("displayed")),
                integer(row, "activePackage"), strings(row.get("selectedOrders")),
                row.get("province") == null ? null : Province.valueOf(text(row, "province")),
                number(row, "zoom", 1, 3), bool(row, "arrows"), bool(row, "labels"),
                bool(row, "enterOrders"), integer(row, "tab"), number(row, "horizontal", 0, 1),
                number(row, "vertical", 0, 1), number(row, "sidebar", 0, 1),
                number(row, "width", 1, 20000), number(row, "height", 1, 20000),
                bool(row, "maximized"), number(row, "scrollX", 0, 1), number(row, "scrollY", 0, 1));
        Catalog catalog = null;
        if (root.get("catalog") != null) {
            var data = JSON.object(root.get("catalog"), "catalog");
            catalog = new Catalog(requiredPath(data.get("path")), readQuery(data.get("applied")),
                    nonnegativeLong(data.get("offset")), readQuery(data.get("draft")),
                    JSON.optionalString(data, "selected", "catalog"));
        }
        var project = new ViewerProject(states, packages, view, catalog);
        project.validate(documents);
        return new Loaded(project, documents);
    }

    private void validate(Map<String, GameDocument> documents) {
        if (packages.isEmpty() || view.activePackage() < 0 || view.activePackage() >= packages.size()
                || view.tab() < 0 || view.tab() > 4)
            throw new IllegalArgumentException("Invalid project package or view selection.");
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> used = new HashSet<>();
        Set<String> sandboxes = new HashSet<>();
        for (Node node : packages) {
            if (!(node instanceof Folder folder) || folder.name().isBlank() || folder.name().length() > 100
                    || !folder.name().equals(folder.name().strip())
                    || folder.name().chars().anyMatch(Character::isISOControl) || !names.add(folder.name()))
                throw new IllegalArgumentException("Project packages require unique, printable names.");
            validateChildren(folder, documents, used, sandboxes);
        }
        if (!used.equals(documents.keySet()))
            throw new IllegalArgumentException("A project document has no game-tree entry.");
        at(view.selection());
        Node displayed = at(view.displayed());
        if (!view.displayed().isEmpty()) {
            if (!(displayed instanceof Phase phase))
                throw new IllegalArgumentException("The displayed project node must be a phase.");
            Game game = (Game) at(view.displayed().subList(0, view.displayed().size() - 1));
            int turn = documents().stream().filter(document -> document.id().equals(game.document()))
                    .findFirst().orElseThrow().turn();
            if (turn != phase.index())
                throw new IllegalArgumentException("Displayed phase disagrees with document navigation.");
            Set<String> orders = new HashSet<>();
            documents.get(game.document()).history().positions().get(turn).orders()
                    .forEach(order -> orders.add(MoveNotes.key(order)));
            if (!orders.containsAll(view.selectedOrders())
                    || new HashSet<>(view.selectedOrders()).size() != view.selectedOrders().size())
                throw new IllegalArgumentException("Project order selection is invalid.");
        } else if (!view.selectedOrders().isEmpty()) {
            throw new IllegalArgumentException("Project order selection requires a displayed phase.");
        }
    }

    private static void validateChildren(Node parent, Map<String, GameDocument> documents,
                                         Set<String> used, Set<String> sandboxes) {
        int firstTurn = 0;
        if (parent instanceof Game game) {
            GameDocument document = documents.get(game.document());
            if (document == null || game.children().isEmpty()
                    || !(game.children().getFirst() instanceof Phase))
                throw new IllegalArgumentException("Invalid game document or phase count.");
            firstTurn = ((Phase) game.children().getFirst()).index();
            // Full prefixes remain readable for projects saved before branch-only phase lists.
            if ((firstTurn != 0 && firstTurn != document.firstTurn())
                    || game.children().size() != document.history().positions().size() - firstTurn)
                throw new IllegalArgumentException("Invalid game document or phase count.");
            used.add(document.id());
            if (document instanceof EditableGameDocument && !sandboxes.add(document.id()))
                throw new IllegalArgumentException("A sandbox occurs more than once in the project tree.");
        }
        for (int index = 0; index < parent.children().size(); index++) {
            Node child = parent.children().get(index);
            boolean valid = switch (parent) {
                case Folder ignored -> child instanceof Archive || child instanceof Game || child instanceof Pending;
                case Archive ignored -> child instanceof Game || child instanceof Pending;
                case Game ignored -> child instanceof Phase phase && phase.index() == firstTurn + index;
                case Phase ignored -> child instanceof Game;
                case Pending ignored -> false;
            };
            if (!valid)
                throw new IllegalArgumentException("Invalid project tree hierarchy.");
            if (parent instanceof Game game) {
                Phase phase = (Phase) child;
                for (Node branch : phase.children()) {
                    if (!(branch instanceof Game alternative))
                        throw new IllegalArgumentException("A phase can only contain game branches.");
                    GameDocument document = documents.get(alternative.document());
                    if (document == null || document.branchOrigin().filter(origin ->
                            origin.turn() == phase.index() && origin.matches(documents.get(game.document()))).isEmpty())
                        throw new IllegalArgumentException("A project branch does not match its source phase.");
                }
            }
            validateChildren(child, documents, used, sandboxes);
        }
    }

    public Node at(List<Integer> path) {
        Node node = null;
        List<Node> children = packages;
        for (int index : path) {
            if (index < 0 || index >= children.size())
                throw new IllegalArgumentException("Project tree selection is out of range.");
            node = children.get(index);
            children = node.children();
        }
        return node;
    }

    private static Node readNode(Object value, int depth) {
        if (depth > 100)
            throw new IllegalArgumentException("Project tree is too deeply nested.");
        var row = JSON.object(value, "tree");
        boolean expanded = bool(row, "expanded");
        List<Node> children = new ArrayList<>();
        for (Object child : JSON.array(row.get("children"), "tree.children"))
            children.add(readNode(child, depth + 1));
        return switch (text(row, "kind")) {
            case "package" -> new Folder(text(row, "name"), expanded, children);
            case "archive" -> {
                Integer round = row.get("round") == null ? null : integer(row, "round");
                Long seed = row.get("seed") == null ? null : nonnegativeLong(row.get("seed"));
                if (round != null && (round < 1 || round > 1000))
                    throw new IllegalArgumentException("Invalid archive round.");
                yield new Archive(requiredPath(row.get("directory")), round, seed, text(row, "label"),
                        JSON.optionalString(row, "selectedSource", "tree"), expanded, children);
            }
            case "game" -> new Game(text(row, "document"), expanded, children);
            case "phase" -> new Phase(integer(row, "index"), expanded, children);
            case "pending" -> {
                if (!children.isEmpty() || expanded)
                    throw new IllegalArgumentException("Invalid unopened archive entry.");
                var item = new ReplayArchive.Item(text(row, "title"), requiredPath(row.get("directory")),
                        text(row, "fingerprint"));
                yield new Pending(new ReplayArchive.SnapshotSource(item,
                        GameHistoryJson.read(json(row.get("history")))));
            }
            default -> throw new IllegalArgumentException("Unknown project tree node.");
        };
    }

    private static Map<String, Object> readObject(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES)
            throw new IOException("Project files must be at most 128 MiB.");
        return JSON.object(JsonReader.read(StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(bytes)).toString()), "project");
    }

    static Path path(Object value) {
        if (value == null)
            return null;
        Path path = Path.of(JSON.string(value, "path"));
        if (!path.isAbsolute())
            throw new IllegalArgumentException("Project source paths must be absolute.");
        return path.normalize();
    }

    private static Path requiredPath(Object value) {
        return Objects.requireNonNull(path(value), "Missing project source path.");
    }

    private static String text(Map<String, Object> row, String key) { return JSON.string(row.get(key), key); }
    private static int integer(Map<String, Object> row, String key) { return JSON.integer(row.get(key), key); }
    private static boolean bool(Map<String, Object> row, String key) { return JSON.bool(row.get(key), key); }
    private static List<String> strings(Object value) {
        return JSON.array(value, "strings").stream().map(item -> JSON.string(item, "string")).toList();
    }
    private static List<Integer> indices(Object value) {
        return JSON.array(value, "indices").stream().map(item -> JSON.integer(item, "index")).toList();
    }
    private static double number(Map<String, Object> row, String key, double min, double max) {
        if (!(row.get(key) instanceof Number value) || !Double.isFinite(value.doubleValue())
                || value.doubleValue() < min || value.doubleValue() > max)
            throw new IllegalArgumentException("Invalid project setting: " + key);
        return value.doubleValue();
    }
    private static long nonnegativeLong(Object value) {
        long result = Long.parseLong(JSON.string(value, "long"));
        if (result < 0)
            throw new IllegalArgumentException("Expected a nonnegative number.");
        return result;
    }
    private static GameLibrary.Query readQuery(Object value) {
        var row = JSON.object(value, "query");
        return new GameLibrary.Query(text(row, "text"), strings(row.get("participants")),
                CatalogSearch.MatchMode.valueOf(text(row, "mode")));
    }
}
