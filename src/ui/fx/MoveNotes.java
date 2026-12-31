package ui.fx;

import contracts.PressForm;
import domain.Nation;
import domain.Province;
import game.GameMoment;
import game.press.PressAudience;
import game.press.PressCoverage;
import game.press.PressHistory;
import game.press.PressMessage;
import game.press.PublicPress;
import game.record.GameHistory;
import io.Fingerprints;
import io.json.JsonAccess;
import io.json.JsonReader;
import phase.UnitId;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.json;
import static io.training.SelfPlayFiles.object;

/** Game, phase, move and chess annotations, including recorded press, for one game. */
public final class MoveNotes {

    private static final String SCHEMA = "jreferee-move-notes-v7";
    private static final String ANNOTATED_PRESS_SCHEMA = "jreferee-move-notes-v6";
    private static final String PRESS_SCHEMA = "jreferee-move-notes-v5";
    private static final String IDENTITY_SCHEMA = "jreferee-move-notes-v4";
    private static final String GENERAL_SCHEMA = "jreferee-move-notes-v3";
    private static final String SYMBOL_SCHEMA = "jreferee-move-notes-v2";
    private static final String LEGACY_SCHEMA = "jreferee-move-notes-v1";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final int MAX_TEXT = 16000;
    private static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));

    public enum Symbol {
        BLUNDER("??", "#8b0000"),
        MISTAKE("?", "#f08080"),
        DUBIOUS("?!", "#ff8c00"),
        INTERESTING("!?", "#ffbf00"),
        BOOK("\uD83D\uDCD6", "#a67c52"),
        GOOD("!", "#66a832"),
        BRILLIANT("!!", "#40e0d0"),
        DESCRIPTION("...", "#505050");

        private final String text;
        private final String color;

        Symbol(String text, String color) {
            this.text = text;
            this.color = color;
        }

        public String text() { return text; }
        public String color() { return color; }
        public String label() {
            return this == BOOK ? "Book (standard move)"
                    : name().substring(0, 1) + name().substring(1).toLowerCase(Locale.ROOT);
        }

        public static Symbol parse(String text) {
            for (Symbol symbol : values())
                if (symbol.text.equals(text))
                    return symbol;
            throw new IllegalArgumentException("Unknown chess annotation: " + text);
        }
    }

    public record Mark(int turn, String order, Symbol symbol) {
        public Mark {
            Objects.requireNonNull(order);
            Objects.requireNonNull(symbol);
            if (turn < 0)
                throw new IllegalArgumentException("A chess annotation needs a recorded turn.");
        }
    }

    public record Content(List<Note> notes, List<Mark> marks, String gameNote, Map<Integer, String> phaseNotes,
                          Nation protagonist, List<Press> press) {
        public Content(List<Note> notes, List<Mark> marks) {
            this(notes, marks, "", Map.of());
        }

        public Content(List<Note> notes, List<Mark> marks, String gameNote, Map<Integer, String> phaseNotes) {
            this(notes, marks, gameNote, phaseNotes, null, List.of());
        }

        public Content {
            notes = List.copyOf(notes);
            marks = List.copyOf(marks);
            gameNote = checkedText(gameNote);
            phaseNotes = Map.copyOf(phaseNotes);
            phaseNotes.values().forEach(MoveNotes::checkedText);
            press = List.copyOf(press);
        }
    }

    /** Editable press with a viewer turn index and text annotations. */
    public record Press(UUID id, int turn, Nation sender, List<Nation> recipients, String text,
                        List<PressAnnotation> annotations, boolean broadcast)
                implements PressForm
    {
        public Press(UUID id, int turn, Nation sender, List<Nation> recipients, String text) {
            this(id, turn, sender, recipients, text, List.of(), false);
        }

        public Press(UUID id, int turn, Nation sender, List<Nation> recipients, String text,
                     List<PressAnnotation> annotations) {
            this(id, turn, sender, recipients, text, annotations, false);
        }

        public static Press broadcast(UUID id, int turn, Nation sender, String text) {
            return new Press(id, turn, sender, List.of(Nation.values()), text, List.of(), true);
        }

        public Press {
            Objects.requireNonNull(id);
            Objects.requireNonNull(sender);
            recipients = List.copyOf(recipients);
            text = Objects.requireNonNull(text).strip();
            if (turn < 0 || recipients.isEmpty() || !broadcast && recipients.contains(sender)
                    || new HashSet<>(recipients).size() != recipients.size())
                throw new IllegalArgumentException("Press needs a phase, a sender and distinct other recipients.");
            if (broadcast && !Set.copyOf(recipients).equals(EnumSet.allOf(Nation.class)))
                throw new IllegalArgumentException("Public press must address every nation.");
            if (text.isBlank() || text.length() > MAX_TEXT)
                throw new IllegalArgumentException("Enter 1-" + MAX_TEXT + " characters for the message.");
            recipients = recipients.stream().sorted().toList();
            annotations = List.copyOf(annotations);
            Set<UUID> ids = new HashSet<>();
            for (PressAnnotation note : annotations) {
                if (!ids.add(note.id()) || note.end() > text.length()
                        || splitsSurrogate(text, note.start()) || splitsSurrogate(text, note.end())
                        || !text.substring(note.start(), note.end()).equals(note.quote()))
                    throw new IllegalArgumentException("A press annotation must match a distinct, valid text range.");
            }
        }

        @Override
        public String body() {
            // Keep the persisted "text" field and its annotation offsets unchanged.
            return text;
        }

        public Press withAnnotations(List<PressAnnotation> annotations) {
            return new Press(id, turn, sender, recipients, text, annotations, broadcast);
        }

        /** Keeps ranges outside the changed passage and shifts those following it. */
        public Press revised(Nation sender, List<Nation> recipients, String replacement) {
            String next = Objects.requireNonNull(replacement).strip();
            int prefix = 0;
            while (prefix < Math.min(text.length(), next.length()) && text.charAt(prefix) == next.charAt(prefix))
                prefix++;
            int suffix = 0;
            while (suffix < Math.min(text.length(), next.length()) - prefix
                    && text.charAt(text.length() - suffix - 1) == next.charAt(next.length() - suffix - 1))
                suffix++;
            List<PressAnnotation> kept = new ArrayList<>();
            for (PressAnnotation note : annotations) {
                if (note.end() <= prefix)
                    kept.add(note);
                else if (note.start() >= text.length() - suffix) {
                    int shift = next.length() - text.length();
                    kept.add(new PressAnnotation(note.id(), note.start() + shift, note.end() + shift,
                            note.quote(), note.text(), note.color()));
                }
            }
            return new Press(id, turn, sender, recipients, next, kept, broadcast);
        }
    }

    public enum PressColor {
        GREY("Grey", "#969696"),
        RED("Red", "#ff0000"),
        ORANGE("Orange", "#ff7f00"),
        YELLOW("Yellow", "#ffff00"),
        GREEN("Green", "#00a000"),
        BLUE("Blue", "#0000ff"),
        INDIGO("Indigo", "#4b0082"),
        VIOLET("Violet", "#8f00ff");

        private final String label;
        private final String hex;

        PressColor(String label, String hex) {
            this.label = label;
            this.hex = hex;
        }

        public String label() { return label; }
        public String hex() { return hex; }
    }

    /** UTF-16 offsets into the stored message, with its quoted text checked on every load. */
    public record PressAnnotation(UUID id, int start, int end, String quote, String text, PressColor color) {
        public PressAnnotation(UUID id, int start, int end, String quote, String text) {
            this(id, start, end, quote, text, PressColor.GREY);
        }

        public PressAnnotation {
            Objects.requireNonNull(id);
            Objects.requireNonNull(quote);
            Objects.requireNonNull(color);
            text = Objects.requireNonNull(text).strip();
            if (start < 0 || end <= start || end > MAX_TEXT || end - start != quote.length())
                throw new IllegalArgumentException("Select a nonempty range of press text.");
            if (text.isBlank() || text.length() > MAX_TEXT)
                throw new IllegalArgumentException("Enter 1-" + MAX_TEXT + " characters for the annotation.");
        }
    }

    private static boolean splitsSurrogate(String text, int index) {
        return index > 0 && index < text.length()
                && Character.isHighSurrogate(text.charAt(index - 1)) && Character.isLowSurrogate(text.charAt(index));
    }

    private record Target(int turn, String order) {}

    public record Note(UUID id, int turn, List<String> orders, String text) {
        public Note {
            Objects.requireNonNull(id);
            orders = List.copyOf(orders);
            text = Objects.requireNonNull(text).strip();
            if (turn < 0 || orders.isEmpty() || new HashSet<>(orders).size() != orders.size())
                throw new IllegalArgumentException("A note needs a turn and distinct submitted orders.");
            if (text.isBlank() || text.length() > MAX_TEXT)
                throw new IllegalArgumentException("Enter 1-" + MAX_TEXT + " characters for the note.");
        }
    }

    private final String fingerprint;
    private final String gameId;
    private final List<GameMoment> moments;
    private final List<Set<String>> orders;
    private final List<Note> notes = new ArrayList<>();
    private final Map<Target, Symbol> marks = new LinkedHashMap<>();
    private String gameNote = "";
    private final Map<Integer, String> phaseNotes = new TreeMap<>();
    private Nation protagonist;
    private final List<Press> press = new ArrayList<>();

    public MoveNotes(GameHistory history) {
        this(history, "");
    }

    public MoveNotes(GameHistory history, String gameId) {
        // Imported histories can skip phases; turn indices cannot be converted arithmetically.
        moments = history.positions().stream().map(GameHistory.Position::moment).toList();
        orders = history.positions().stream().map(position -> {
            Set<String> keys = new HashSet<>();
            position.orders().forEach(order -> keys.add(key(order)));
            return Set.copyOf(keys);
        }).toList();
        List<Object> frames = new ArrayList<>();
        for (var position : history.positions()) {
            Map<String, String> centers = new TreeMap<>();
            if (position.board() != null)
                position.board().owners().forEach((province, owner) ->
                        centers.put(province.name(), owner.name()));
            frames.add(object("year", position.moment().year(), "phase", position.moment().gamePhase().name(),
                    "units", position.board() == null ? null : units(position.board().locations()),
                    "centers", position.board() == null ? null : centers,
                    "dislodged", units(position.dislodged()), "terminal", position.terminal(),
                    "ordersKnown", position.ordersKnown(), "dislodgementsKnown", position.dislodgementsKnown(),
                    "reportedCenters", position.reportedCenters() == null ? null
                            : position.reportedCenters().stream().map(Enum::name).sorted().toList(),
                    "orders", position.orders().stream().map(MoveNotes::key).sorted().toList()));
        }
        // Parser-generated unit UUIDs and display labels can change on reopening.
        fingerprint = Fingerprints.sha256Hex(json(object("ruleset", history.rulesetId(), "frames", frames))
                .getBytes(StandardCharsets.UTF_8));
        this.gameId = Objects.requireNonNull(gameId).isBlank() ? "history:" + fingerprint : gameId;
    }

    public String fingerprint() { return fingerprint; }
    public String gameId() { return gameId; }
    public Content content() {
        return new Content(entries(), marks().stream()
                .sorted(Comparator.comparingInt(Mark::turn).thenComparing(Mark::order)).toList(),
                gameNote, phaseNotes(), protagonist, press());
    }

    public String fileName(String title) {
        String name = title.replaceAll("[^A-Za-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        if (name.isEmpty())
            name = "game";
        if (name.length() > 70)
            name = name.substring(0, 70);
        return name + "-" + Fingerprints.sha256Hex(gameId.getBytes(StandardCharsets.UTF_8)).substring(0, 12)
                + ".notes.json";
    }

    public List<Note> entries() { return List.copyOf(notes); }
    public String gameNote() { return gameNote; }
    public Map<Integer, String> phaseNotes() { return Map.copyOf(phaseNotes); }
    public Nation protagonist() { return protagonist; }
    public List<Press> press() { return List.copyOf(press); }

    public List<Press> press(int turn) {
        validateTurn(turn);
        return press.stream().filter(message -> message.turn() == turn).toList();
    }

    /** Returns the recorded messages visible to one power during a viewer turn. */
    public List<Press> press(int turn, Nation viewer) {
        Objects.requireNonNull(viewer, "viewer");
        return press(turn).stream().filter(message -> message.isVisibleTo(viewer)).toList();
    }

    /** Captures manually recorded broadcasts without claiming complete source coverage. */
    public PublicPress publicPress() {
        Map<Nation, PressCoverage> coverage = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            coverage.put(nation, PressCoverage.PARTIAL);
        return new PressHistory(UUID.nameUUIDFromBytes(gameId.getBytes(StandardCharsets.UTF_8)),
                Collections.min(moments), Collections.max(moments),
                press.stream().map(this::toPressMessage).toList(), coverage).publicPress();
    }

    /** Copies a stored viewer entry into a phase-bound message. */
    public PressMessage pressMessage(Press message) {
        Objects.requireNonNull(message, "message");
        validateTurn(message.turn());
        if (!press.contains(message))
            throw new IllegalArgumentException("The selected press message no longer exists.");

        return toPressMessage(message);
    }

    private PressMessage toPressMessage(Press message) {
        // Viewer entries have no timestamp, subject or source-message identifier.
        // Text annotations remain with the editable document.
        return new PressMessage(message.id(), moments.get(message.turn()), Optional.empty(),
                message.sender(), message.broadcast() ? new PressAudience.Broadcast()
                        : new PressAudience.Private(Set.copyOf(message.recipients())),
                "", message.body(), Optional.empty());
    }

    public boolean setProtagonist(Nation nation) {
        if (protagonist == nation)
            return false;
        protagonist = nation;
        return true;
    }

    public void putPress(Press message) {
        validateTurn(message.turn());
        for (int index = 0; index < press.size(); index++) {
            if (press.get(index).id().equals(message.id())) {
                press.set(index, message);
                return;
            }
        }
        press.add(message);
    }

    public void removePress(Press message) {
        if (!press.remove(message))
            throw new IllegalArgumentException("The selected press message no longer exists.");
    }

    public String phaseNote(int turn) {
        validateTurn(turn);
        return phaseNotes.getOrDefault(turn, "");
    }

    public boolean setGameNote(String text) {
        checkedText(text);
        if (gameNote.equals(text))
            return false;
        gameNote = text;
        return true;
    }

    public boolean setPhaseNote(int turn, String text) {
        validateTurn(turn);
        checkedText(text);
        if (phaseNote(turn).equals(text))
            return false;
        if (text.isEmpty())
            phaseNotes.remove(turn);
        else
            phaseNotes.put(turn, text);
        return true;
    }

    private static String checkedText(String text) {
        Objects.requireNonNull(text);
        if (text.length() > MAX_TEXT)
            throw new IllegalArgumentException("Enter at most " + MAX_TEXT + " characters for the note.");
        return text;
    }

    public List<Mark> marks() {
        return marks.entrySet().stream().map(entry ->
                new Mark(entry.getKey().turn(), entry.getKey().order(), entry.getValue())).toList();
    }

    public Map<String, Symbol> symbols(int turn) {
        Map<String, Symbol> result = new LinkedHashMap<>();
        marks.forEach((target, symbol) -> {
            if (target.turn() == turn)
                result.put(target.order(), symbol);
        });
        return Map.copyOf(result);
    }

    /** Assigns one symbol per selected order, or clears it when symbol is null. */
    public boolean setSymbol(int turn, List<String> selected, Symbol symbol) {
        if (selected.isEmpty())
            throw new IllegalArgumentException("Select at least one submitted order.");
        validate(turn, selected);
        boolean changed = false;
        for (String order : selected) {
            Target target = new Target(turn, order);
            Symbol previous = symbol == null ? marks.remove(target) : marks.put(target, symbol);
            changed |= previous != symbol;
        }
        return changed;
    }

    public void put(Note note) {
        validate(note);
        for (int index = 0; index < notes.size(); index++) {
            if (notes.get(index).id().equals(note.id())) {
                notes.set(index, note);
                return;
            }
        }
        notes.add(note);
    }

    public void remove(Note note) {
        if (!notes.remove(note))
            throw new IllegalArgumentException("The selected note no longer exists.");
    }

    public void replace(Content replacement) {
        replacement.phaseNotes().keySet().forEach(this::validateTurn);
        Set<UUID> pressIds = new HashSet<>();
        for (Press message : replacement.press()) {
            validateTurn(message.turn());
            if (!pressIds.add(message.id()))
                throw new IllegalArgumentException("Duplicate press message ID.");
        }
        Set<UUID> ids = new HashSet<>();
        for (Note note : replacement.notes()) {
            validate(note);
            if (!ids.add(note.id()))
                throw new IllegalArgumentException("Duplicate note ID.");
        }
        Map<Target, Symbol> loadedMarks = new LinkedHashMap<>();
        for (Mark mark : replacement.marks()) {
            validate(mark.turn(), List.of(mark.order()));
            if (loadedMarks.put(new Target(mark.turn(), mark.order()), mark.symbol()) != null)
                throw new IllegalArgumentException("Duplicate chess annotation for one order.");
        }
        notes.clear();
        notes.addAll(replacement.notes());
        marks.clear();
        marks.putAll(loadedMarks);
        gameNote = replacement.gameNote();
        phaseNotes.clear();
        replacement.phaseNotes().forEach((phase, text) -> {
            if (!text.isEmpty())
                phaseNotes.put(phase, text);
        });
        protagonist = replacement.protagonist();
        press.clear();
        press.addAll(replacement.press());
    }

    private void validate(Note note) {
        validate(note.turn(), note.orders());
    }

    private void validate(int turn, Collection<String> selected) {
        validateTurn(turn);
        if (!orders.get(turn).containsAll(selected))
            throw new IllegalArgumentException("An annotation refers to orders missing from this recorded turn.");
    }

    private void validateTurn(int turn) {
        if (turn < 0 || turn >= orders.size())
            throw new IllegalArgumentException("An annotation refers to a missing recorded phase.");
    }

    /** Keeps annotations attached to their issuing units as sandbox orders change. */
    MoveNotes rebase(GameHistory before, GameHistory next) {
        Map<Integer, Map<String, String>> keysByTurn = new HashMap<>();
        for (int index = 0; index < Math.min(before.positions().size(), next.positions().size()); index++) {
            Map<String, String> keys = new HashMap<>();
            for (var oldOrder : before.positions().get(index).orders())
                for (var newOrder : next.positions().get(index).orders())
                    if (oldOrder.owner() == newOrder.owner() && oldOrder.unitType() == newOrder.unitType()
                            && Province.equalsIgnoreCoast(oldOrder.origin(), newOrder.origin()))
                        keys.put(key(oldOrder), key(newOrder));
            keysByTurn.put(index, keys);
        }
        List<Note> revisedNotes = new ArrayList<>();
        for (Note note : notes) {
            if (!keysByTurn.containsKey(note.turn()))
                continue;
            var targets = note.orders().stream().map(keysByTurn.get(note.turn())::get)
                    .filter(Objects::nonNull).distinct().toList();
            if (!targets.isEmpty())
                revisedNotes.add(new Note(note.id(), note.turn(), targets, note.text()));
        }
        var revisedMarks = marks().stream()
                .filter(mark -> keysByTurn.containsKey(mark.turn())
                        && keysByTurn.get(mark.turn()).containsKey(mark.order()))
                .map(mark -> new Mark(mark.turn(), keysByTurn.get(mark.turn()).get(mark.order()),
                        mark.symbol())).toList();
        MoveNotes revised = new MoveNotes(next, gameId);
        Map<Integer, String> retainedPhases = new TreeMap<>();
        phaseNotes.forEach((turn, text) -> {
            if (turn < next.positions().size())
                retainedPhases.put(turn, text);
        });
        revised.replace(new Content(revisedNotes, revisedMarks, gameNote, retainedPhases, protagonist,
                press.stream().filter(message -> message.turn() < next.positions().size()).toList()));
        return revised;
    }

    private static Map<String, Object> readDocument(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES)
            throw new IOException("Annotation files must be at most 4 MiB.");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return JSON.object(JsonReader.read(text), "$");
    }

    public Content read(Path path) throws IOException {
        return decode(readDocument(path));
    }

    Content decode(Object document) {
        var root = JSON.object(document, "$");
        checkGame(root);
        boolean legacy = LEGACY_SCHEMA.equals(root.get("schema"));
        boolean annotatedPress = SCHEMA.equals(root.get("schema"))
                || ANNOTATED_PRESS_SCHEMA.equals(root.get("schema"));
        boolean general = annotatedPress || PRESS_SCHEMA.equals(root.get("schema"))
                || IDENTITY_SCHEMA.equals(root.get("schema"))
                || GENERAL_SCHEMA.equals(root.get("schema"));
        if (!fingerprint.equals(root.get("historySha256")))
            throw new IllegalArgumentException("These annotations belong to a different or changed game history.");
        List<Note> loaded = new ArrayList<>();
        Set<UUID> ids = new HashSet<>();
        for (Object value : JSON.array(root.get("notes"), "$.notes")) {
            var row = JSON.object(value, "$.notes[]");
            Note note = new Note(UUID.fromString(JSON.string(row.get("id"), "note.id")),
                    JSON.integer(row.get("turn"), "note.turn"),
                    JSON.array(row.get("orders"), "note.orders").stream()
                            .map(order -> JSON.string(order, "note.orders[]")).toList(),
                    JSON.string(row.get("text"), "note.text"));
            validate(note);
            if (!ids.add(note.id()))
                throw new IllegalArgumentException("Duplicate note ID.");
            loaded.add(note);
        }
        List<Mark> loadedMarks = new ArrayList<>();
        Set<Target> targets = new HashSet<>();
        if (!legacy) {
            for (Object value : JSON.array(root.get("marks"), "$.marks")) {
                var row = JSON.object(value, "$.marks[]");
                Mark mark = new Mark(JSON.integer(row.get("turn"), "mark.turn"),
                        JSON.string(row.get("order"), "mark.order"),
                        Symbol.parse(JSON.string(row.get("symbol"), "mark.symbol")));
                validate(mark.turn(), List.of(mark.order()));
                if (!targets.add(new Target(mark.turn(), mark.order())))
                    throw new IllegalArgumentException("Duplicate chess annotation for one order.");
                loadedMarks.add(mark);
            }
        }
        String loadedGameNote = "";
        Map<Integer, String> loadedPhaseNotes = new TreeMap<>();
        if (general) {
            loadedGameNote = JSON.string(root.get("gameNote"), "$.gameNote");
            for (Object value : JSON.array(root.get("phaseNotes"), "$.phaseNotes")) {
                var row = JSON.object(value, "$.phaseNotes[]");
                int phase = JSON.integer(row.get("turn"), "phaseNote.turn");
                validateTurn(phase);
                String note = JSON.string(row.get("text"), "phaseNote.text");
                if (loadedPhaseNotes.put(phase, note) != null)
                    throw new IllegalArgumentException("Duplicate note for one recorded phase.");
            }
        }
        Nation loadedProtagonist = null;
        List<Press> loadedPress = new ArrayList<>();
        if (annotatedPress || PRESS_SCHEMA.equals(root.get("schema"))) {
            Object perspective = JSON.required(root, "protagonist", "$");
            if (perspective != null)
                loadedProtagonist = Nation.valueOf(JSON.string(perspective, "$.protagonist"));
            Set<UUID> pressIds = new HashSet<>();
            for (Object value : JSON.array(root.get("press"), "$.press")) {
                var row = JSON.object(value, "$.press[]");
                Press message = new Press(UUID.fromString(JSON.string(row.get("id"), "press.id")),
                        JSON.integer(row.get("turn"), "press.turn"),
                        Nation.valueOf(JSON.string(row.get("sender"), "press.sender")),
                        JSON.array(row.get("recipients"), "press.recipients").stream()
                                .map(nation -> Nation.valueOf(JSON.string(nation, "press.recipients[]"))).toList(),
                        JSON.string(row.get("text"), "press.text"),
                        annotatedPress && row.containsKey("annotations")
                                ? readPressAnnotations(row.get("annotations")) : List.of(),
                        SCHEMA.equals(root.get("schema"))
                                && JSON.bool(JSON.required(row, "broadcast", "press"), "press.broadcast"));
                validateTurn(message.turn());
                if (!pressIds.add(message.id()))
                    throw new IllegalArgumentException("Duplicate press message ID.");
                loadedPress.add(message);
            }
        }
        return new Content(loaded, loadedMarks, loadedGameNote, loadedPhaseNotes, loadedProtagonist, loadedPress);
    }

    private void checkGame(Map<String, Object> root) {
        if (SCHEMA.equals(root.get("schema")) || ANNOTATED_PRESS_SCHEMA.equals(root.get("schema"))
                || PRESS_SCHEMA.equals(root.get("schema"))
                || IDENTITY_SCHEMA.equals(root.get("schema"))) {
            if (!gameId.equals(JSON.string(root.get("gameId"), "$.gameId")))
                throw new IllegalArgumentException("These annotations belong to another game.");
        } else if (!GENERAL_SCHEMA.equals(root.get("schema")) && !SYMBOL_SCHEMA.equals(root.get("schema"))
                && !LEGACY_SCHEMA.equals(root.get("schema"))) {
            throw new IllegalArgumentException("This is not a JReferee move-annotation file.");
        } else if (!fingerprint.equals(root.get("historySha256"))) {
            throw new IllegalArgumentException("These annotations belong to a different or changed game history.");
        }
    }

    Map<String, Object> encode() {
        // Retain the older representation for unannotated press and existing draft-save baselines.
        String schema = press.stream().anyMatch(Press::broadcast) ? SCHEMA
                : press.stream().anyMatch(message -> !message.annotations().isEmpty())
                    ? ANNOTATED_PRESS_SCHEMA : PRESS_SCHEMA;
        var result = object("schema", schema, "gameId", gameId, "historySha256", fingerprint,
                "protagonist", protagonist == null ? null : protagonist.name());
        result.putAll(contentState());
        result.put("press", pressState(SCHEMA.equals(schema)));
        return result;
    }

    String contentKey() { return json(contentState()); }

    private Map<String, Object> contentState() {
        var result = object("gameNote", gameNote,
                "phaseNotes", phaseNotes.entrySet().stream().map(entry ->
                        object("turn", entry.getKey(), "text", entry.getValue())).toList(),
                "notes", notes.stream().map(note -> object("id", note.id().toString(),
                        "turn", note.turn(), "orders", note.orders(), "text", note.text())).toList(),
                "marks", content().marks().stream().map(mark -> object("turn", mark.turn(),
                        "order", mark.order(), "symbol", mark.symbol().text())).toList());
        // Empty press fields are omitted to preserve older project save baselines.
        if (protagonist != null)
            result.put("protagonist", protagonist.name());
        if (!press.isEmpty())
            result.put("press", pressState(false));
        return result;
    }

    private List<Map<String, Object>> pressState(boolean includeAudience) {
        return press.stream().map(message -> {
            var state = object("id", message.id().toString(), "turn", message.turn(),
                    "sender", message.sender().name(),
                    "recipients", message.recipients().stream().map(Enum::name).toList(), "text", message.text());
            if (includeAudience || message.broadcast())
                state.put("broadcast", message.broadcast());
            if (!message.annotations().isEmpty())
                state.put("annotations", message.annotations().stream().map(note -> {
                    var annotation = object("id", note.id().toString(), "start", note.start(), "end", note.end(),
                            "quote", note.quote(), "text", note.text());
                    // Omit the default to preserve existing grey-annotation save baselines.
                    if (note.color() != PressColor.GREY)
                        annotation.put("color", note.color().name());
                    return annotation;
                }).toList());
            return state;
        }).toList();
    }

    private static List<PressAnnotation> readPressAnnotations(Object value) {
        return JSON.array(value, "press.annotations").stream().map(item -> {
            var note = JSON.object(item, "press.annotation");
            return new PressAnnotation(UUID.fromString(JSON.string(note.get("id"), "press.annotation.id")),
                    JSON.integer(note.get("start"), "press.annotation.start"),
                    JSON.integer(note.get("end"), "press.annotation.end"),
                    JSON.string(note.get("quote"), "press.annotation.quote"),
                    JSON.string(note.get("text"), "press.annotation.text"),
                    note.containsKey("color") ? PressColor.valueOf(JSON.string(note.get("color"), "press.annotation.color"))
                            : PressColor.GREY);
        }).toList();
    }

    public void write(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".notes.json"))
            throw new IOException("Choose a separate .notes.json file.");
        // A game's sidecar can be updated after its sandbox advances or its orders change.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            checkGame(readDocument(target));
        byte[] bytes = json(encode()).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES)
            throw new IOException("Annotation files must be at most 4 MiB.");
        Path temporary = Files.createTempFile(target.getParent(), ".jreferee-notes-", ".tmp");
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

    public static String key(GameHistory.Submission order) {
        return String.join("|", name(order.owner()), name(order.unitType()), name(order.origin()),
                name(order.orderType()), name(order.target()), name(order.auxiliaryTarget()),
                Objects.toString(order.viaConvoy(), "-"));
    }

    private static String name(Enum<?> value) {
        return value == null ? "-" : value.name();
    }

    private static List<String> units(Map<UnitId, Province> locations) {
        return locations.entrySet().stream().map(entry -> entry.getKey().owner().name() + "|"
                + entry.getKey().unitType().name() + "|" + entry.getValue().name()).sorted().toList();
    }

}