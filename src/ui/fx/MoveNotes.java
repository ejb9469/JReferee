package ui.fx;

import domain.Province;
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

/** Game, phase, move and chess annotations stored separately from a recorded game. */
public final class MoveNotes {

    private static final String SCHEMA = "jreferee-move-notes-v3";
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

    public record Content(List<Note> notes, List<Mark> marks, String gameNote, Map<Integer, String> phaseNotes) {
        public Content(List<Note> notes, List<Mark> marks) {
            this(notes, marks, "", Map.of());
        }

        public Content {
            notes = List.copyOf(notes);
            marks = List.copyOf(marks);
            gameNote = checkedText(gameNote);
            phaseNotes = Map.copyOf(phaseNotes);
            phaseNotes.values().forEach(MoveNotes::checkedText);
        }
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
    private final List<Set<String>> orders;
    private final List<Note> notes = new ArrayList<>();
    private final Map<Target, Symbol> marks = new LinkedHashMap<>();
    private String gameNote = "";
    private final Map<Integer, String> phaseNotes = new TreeMap<>();

    public MoveNotes(GameHistory history) {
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
    }

    public String fingerprint() { return fingerprint; }
    public List<Note> entries() { return List.copyOf(notes); }
    public String gameNote() { return gameNote; }
    public Map<Integer, String> phaseNotes() { return Map.copyOf(phaseNotes); }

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

    public Content read(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES)
            throw new IOException("Annotation files must be at most 4 MiB.");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        var root = JSON.object(JsonReader.read(text), "$");
        boolean legacy = LEGACY_SCHEMA.equals(root.get("schema"));
        boolean current = SCHEMA.equals(root.get("schema"));
        if (!legacy && !current && !SYMBOL_SCHEMA.equals(root.get("schema")))
            throw new IllegalArgumentException("This is not a JReferee move-annotation file.");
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
        if (current) {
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
        return new Content(loaded, loadedMarks, loadedGameNote, loadedPhaseNotes);
    }

    public void write(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".notes.json"))
            throw new IOException("Choose a separate .notes.json file.");
        // Existing destinations must already be annotation files for this history.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            read(target);
        byte[] bytes = json(object("schema", SCHEMA, "historySha256", fingerprint,
                "gameNote", gameNote,
                "phaseNotes", phaseNotes.entrySet().stream().map(entry ->
                        object("turn", entry.getKey(), "text", entry.getValue())).toList(),
                "notes", notes.stream().map(note -> object("id", note.id().toString(),
                        "turn", note.turn(), "orders", note.orders(), "text", note.text())).toList(),
                "marks", marks().stream().map(mark -> object("turn", mark.turn(),
                        "order", mark.order(), "symbol", mark.symbol().text())).toList()))
                .getBytes(StandardCharsets.UTF_8);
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