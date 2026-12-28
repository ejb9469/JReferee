package ui.fx;

import game.record.GameHistory;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import javafx.collections.ListChangeListener;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Optional per-game annotation editor; source histories remain unchanged. */
public final class MoveAnnotations extends VBox {

    private static final class Book {
        final String title;
        final MoveNotes notes;
        Path file;
        boolean dirty;

        Book(String title, MoveNotes notes) {
            this.title = title;
            this.notes = notes;
        }
    }

    private final TableView<GameHistory.Submission> orders;
    private final ObservableBooleanValue busy;
    private final Runnable pause;
    private final BiConsumer<String, Throwable> failure;
    private final Consumer<Map<String, MoveNotes.Symbol>> symbolsChanged;
    private final Map<String, Book> books = new LinkedHashMap<>();
    private final ListView<MoveNotes.Note> list = new ListView<>();
    private final Label summary = new Label();
    private final TextArea gameNotes = new TextArea();
    private final TextArea phaseNotes = new TextArea();
    private final Label gameHeading = new Label("Game notes");
    private final Label phaseHeading = new Label("Phase notes");
    private final Label gameError = new Label();
    private final Label phaseError = new Label();
    private final BooleanProperty unavailable = new SimpleBooleanProperty(true);
    private final BooleanProperty noSelection = new SimpleBooleanProperty(true);
    private final BooleanProperty nothingToClear = new SimpleBooleanProperty(true);
    private final List<ToggleGroup> symbolGroups = new ArrayList<>();
    private final StringProperty tabTitle = new SimpleStringProperty("My annotations");
    private GameHistory history;
    private Book book;
    private Book editorBook;
    private int turn;
    private int editorTurn = -1;
    private boolean refreshingNotes;
    private String context = "";

    public MoveAnnotations(TableView<GameHistory.Submission> orders, ObservableBooleanValue busy,
                           Runnable pause, BiConsumer<String, Throwable> failure,
                           Consumer<Map<String, MoveNotes.Symbol>> symbolsChanged) {
        super(6);
        this.orders = orders;
        this.busy = busy;
        this.pause = pause;
        this.failure = failure;
        this.symbolsChanged = Objects.requireNonNull(symbolsChanged);
        setId("move-annotations");
        setPadding(new Insets(8));
        orders.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        orders.getSelectionModel().getSelectedItems().addListener(
                (ListChangeListener<GameHistory.Submission>) change -> refreshSymbolButtons());
        Label help = new Label("Select orders in Order list with Ctrl/Shift, then choose Annotate selected. "
                + "Each text note can cover several orders. A symbol button sets one chess annotation "
                + "on each selected order; click it again or use Clear symbols to remove it. "
                + "Mixed selections leave all symbol buttons unselected. Save annotations stores "
                + "all notes and symbols in a separate .notes.json file for each game. "
                + "Hover over a map symbol to read the text notes attached to that order.");
        help.setWrapText(true);
        list.setId("move-note-list");
        list.setStyle("-fx-selection-bar: #dce8f8; -fx-selection-bar-non-focused: #edf2f7;");
        list.setPlaceholder(new Label("No annotations for this turn."));
        list.setCellFactory(view -> new ListCell<>() {
            private final DiplomacyText text = DiplomacyText.inline(new DiplomacyText.Content());
            {
                setPrefWidth(0);
                text.prefWidthProperty().bind(Bindings.max(0, widthProperty().subtract(20)));
            }
            @Override protected void updateItem(MoveNotes.Note note, boolean empty) {
                super.updateItem(note, empty);
                setText(null);
                setGraphic(empty || note == null ? null : text);
                if (!empty && note != null) {
                    text.setContent(describe(note.orders()).text("\n").text(note.text()));
                    setAccessibleText(text.getText());
                } else {
                    setAccessibleText(null);
                }
            }
        });
        list.getSelectionModel().selectedItemProperty().addListener((observable, old, note) -> {
            if (note == null) return;
            orders.getSelectionModel().clearSelection();
            for (int index = 0; index < orders.getItems().size(); index++)
                if (note.orders().contains(MoveNotes.key(orders.getItems().get(index))))
                    orders.getSelectionModel().select(index);
        });
        Button edit = button("Edit...", "move-note-edit", () -> edit(list.getSelectionModel().getSelectedItem()));
        Button delete = button("Delete", "move-note-delete", this::delete);
        edit.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull().or(busy));
        delete.disableProperty().bind(edit.disableProperty());
        Button load = button("Load annotations...", "move-note-load", this::load);
        Button save = button("Save annotations...", "move-note-save", () -> save(book));
        load.disableProperty().bind(unavailable.or(busy));
        save.disableProperty().bind(unavailable.or(busy));
        summary.setId("move-note-summary");
        summary.setWrapText(true);
        VBox moves = new VBox(6, help, symbolButtons(), new FlowPane(6, 6, addButton(), edit, delete), list);
        VBox.setVgrow(list, Priority.ALWAYS);
        Label notesHelp = new Label("Game notes apply to the whole game; phase notes follow the selected position. "
                + "Edits remain in memory until Save annotations. Clear an editor to remove its note.");
        notesHelp.setWrapText(true);
        HBox editors = new HBox(10,
                noteEditor(gameNotes, gameHeading, gameError, "game-notes", false),
                noteEditor(phaseNotes, phaseHeading, phaseError, "phase-notes", true));
        editors.getChildren().forEach(editor -> HBox.setHgrow(editor, Priority.ALWAYS));
        VBox notes = new VBox(6, notesHelp, editors);
        VBox.setVgrow(editors, Priority.ALWAYS);
        TabPane sections = new TabPane(new Tab("Move annotations", moves), new Tab("Notes", notes));
        sections.setId("annotation-sections");
        sections.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        sections.setMinHeight(0);
        getChildren().addAll(new FlowPane(6, 6, load, save), sections, summary);
        VBox.setVgrow(sections, Priority.ALWAYS);
    }

    private VBox noteEditor(TextArea editor, Label heading, Label error, String id, boolean phase) {
        heading.setWrapText(true);
        heading.setLabelFor(editor);
        heading.setId(id + "-heading");
        editor.setId(id);
        editor.setAccessibleText(phase ? "Phase notes" : "Game notes");
        editor.setPromptText(phase ? "Notes for this phase..." : "Notes for the whole game...");
        editor.setWrapText(true);
        editor.setPrefRowCount(4);
        editor.setPrefColumnCount(20);
        editor.setMinHeight(60);
        editor.disableProperty().bind(unavailable.or(busy));
        error.setId(id + "-error");
        error.setStyle("-fx-text-fill: #a00000;");
        error.setWrapText(true);
        error.visibleProperty().bind(error.textProperty().isNotEmpty());
        error.managedProperty().bind(error.visibleProperty());
        editor.setTextFormatter(new TextFormatter<String>(change -> {
            if (change.getControlNewText().length() > MoveNotes.MAX_TEXT) {
                error.setText("Limit: " + MoveNotes.MAX_TEXT + " characters. The edit was not applied.");
                return null;
            }
            error.setText("");
            return change;
        }));
        editor.focusedProperty().addListener((observable, old, focused) -> {
            if (focused)
                pause.run();
        });
        editor.textProperty().addListener((observable, old, text) -> {
            if (refreshingNotes || book == null)
                return;
            pause.run();
            boolean changed = phase ? book.notes.setPhaseNote(turn, text) : book.notes.setGameNote(text);
            if (changed) {
                book.dirty = true;
                refreshSummary();
            }
        });
        Label count = new Label();
        count.textProperty().bind(Bindings.length(editor.textProperty()).asString("%d / " + MoveNotes.MAX_TEXT));
        VBox box = new VBox(4, heading, editor, error, count);
        box.setMinWidth(0);
        box.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(editor, Priority.ALWAYS);
        return box;
    }

    public ReadOnlyStringProperty tabTitleProperty() { return tabTitle; }

    public MoveNotes.Symbol symbol(GameHistory.Submission order) {
        return book == null ? null : book.notes.symbols(turn).get(MoveNotes.key(order));
    }

    public Map<String, String> textAnnotations() {
        Map<String, String> result = new LinkedHashMap<>();
        if (book != null)
            for (MoveNotes.Note note : book.notes.entries())
                if (note.turn() == turn)
                    for (String order : note.orders())
                        result.merge(order, note.text(), (first, next) -> first + "\n\n" + next);
        return Map.copyOf(result);
    }

    public FlowPane symbolButtons() {
        ToggleGroup group = new ToggleGroup();
        symbolGroups.add(group);
        FlowPane row = new FlowPane(6, 6);
        row.setRowValignment(javafx.geometry.VPos.CENTER);
        row.getChildren().add(new Label("Symbol:"));
        for (MoveNotes.Symbol symbol : MoveNotes.Symbol.values()) {
            ToggleButton button = new ToggleButton();
            button.setGraphic(DiplomacyText.compact(new DiplomacyText.Content().symbol(symbol), 24));
            button.setAccessibleText(symbol.text());
            button.setId("move-symbol-" + symbol.name().toLowerCase(Locale.ROOT));
            button.setUserData(symbol);
            button.setToggleGroup(group);
            button.setMinSize(40, 28);
            button.setPrefSize(40, 28);
            button.setMaxSize(40, 28);
            button.setAlignment(Pos.CENTER);
            button.setStyle("-fx-base: #f8f8f8;");
            button.setTooltip(DiplomacyText.tooltip(new DiplomacyText.Content().symbol(symbol)
                    .text(": " + symbol.name().toLowerCase(Locale.ROOT)
                            + ". Apply to selected orders; click again to clear.")));
            button.disableProperty().bind(noSelection.or(unavailable).or(busy));
            button.setOnAction(event -> setSymbol(button.isSelected() ? symbol : null));
            row.getChildren().add(button);
        }
        Button clear = button("Clear symbols", "move-symbol-clear", () -> setSymbol(null));
        clear.disableProperty().bind(nothingToClear.or(unavailable).or(busy));
        row.getChildren().add(clear);
        refreshSymbolButtons();
        return row;
    }

    private void setSymbol(MoveNotes.Symbol symbol) {
        pause.run();
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).distinct().toList();
        if (book.notes.setSymbol(turn, selected, symbol))
            book.dirty = true;
        refreshStatus();
    }

    private void refreshSymbolButtons() {
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).toList();
        Map<String, MoveNotes.Symbol> symbols = book == null ? Map.of() : book.notes.symbols(turn);
        noSelection.set(selected.isEmpty());
        nothingToClear.set(selected.stream().noneMatch(symbols::containsKey));
        MoveNotes.Symbol common = selected.isEmpty() ? null : symbols.get(selected.getFirst());
        if (selected.stream().anyMatch(key -> symbols.get(key) != common)) {
            for (ToggleGroup group : symbolGroups)
                group.selectToggle(null);
        } else {
            for (ToggleGroup group : symbolGroups)
                group.selectToggle(group.getToggles().stream()
                        .filter(toggle -> toggle.getUserData() == common).findFirst().orElse(null));
        }
    }

    public Button addButton() {
        Button add = button("Annotate selected...", "move-note-add", () -> edit(null));
        add.disableProperty().bind(Bindings.isEmpty(orders.getSelectionModel().getSelectedItems())
                .or(unavailable).or(busy));
        return add;
    }

    public void show(String title, GameHistory history, int turn) {
        show(title, history, turn, "");
    }

    public void show(String title, GameHistory history, int turn, String context) {
        if (this.history != history || !this.context.equals(context)) {
            MoveNotes candidate = new MoveNotes(history);
            book = books.computeIfAbsent(context + "/" + candidate.fingerprint(), key -> new Book(title, candidate));
            this.history = history;
            this.context = context;
        }
        this.turn = turn;
        unavailable.set(false);
        refresh();
    }

    /** Keeps sandbox annotations attached to their issuing units when orders change. */
    public void reviseSandbox(GameHistory next) {
        if (context.isEmpty() || next.positions().size() < history.positions().size())
            throw new IllegalStateException("Select a sandbox before revising its annotations.");
        Map<Integer, Map<String, String>> keysByTurn = new HashMap<>();
        for (int index = 0; index < history.positions().size(); index++) {
            Map<String, String> keys = new HashMap<>();
            for (var before : history.positions().get(index).orders())
                for (var after : next.positions().get(index).orders())
                    if (before.owner() == after.owner() && before.unitType() == after.unitType()
                            && domain.Province.equalsIgnoreCoast(before.origin(), after.origin()))
                        keys.put(MoveNotes.key(before), MoveNotes.key(after));
            keysByTurn.put(index, keys);
        }
        List<MoveNotes.Note> notes = new ArrayList<>();
        for (var note : book.notes.entries()) {
            Map<String, String> keys = keysByTurn.get(note.turn());
            var targets = note.orders().stream().map(keys::get).filter(Objects::nonNull).distinct().toList();
            if (!targets.isEmpty())
                notes.add(new MoveNotes.Note(note.id(), note.turn(), targets, note.text()));
        }
        var marks = book.notes.marks().stream()
                .filter(mark -> keysByTurn.get(mark.turn()).containsKey(mark.order()))
                .map(mark -> new MoveNotes.Mark(mark.turn(), keysByTurn.get(mark.turn()).get(mark.order()),
                        mark.symbol())).toList();
        MoveNotes revised = new MoveNotes(next);
        revised.replace(new MoveNotes.Content(notes, marks, book.notes.gameNote(), book.notes.phaseNotes()));
        Book replacement = new Book(book.title, revised);
        replacement.dirty = book.dirty || !notes.isEmpty() || !marks.isEmpty()
                || !revised.gameNote().isEmpty() || !revised.phaseNotes().isEmpty();
        books.remove(context + "/" + book.notes.fingerprint());
        books.put(context + "/" + revised.fingerprint(), replacement);
        book = replacement;
        history = next;
    }

    private void edit(MoveNotes.Note existing) {
        pause.run();
        List<String> selected = existing == null
                ? orders.getSelectionModel().getSelectedItems().stream().map(MoveNotes::key).distinct().sorted().toList()
                : existing.orders();
        if (selected.isEmpty())
            throw new IllegalStateException("Select at least one submitted order.");
        Dialog<String> dialog = new Dialog<>();
        dialog.initOwner(owner());
        dialog.setTitle(existing == null ? "Add move annotation" : "Edit move annotation");
        DiplomacyText targets = DiplomacyText.inline(describe(selected));
        targets.setId("move-note-targets");
        TextArea text = new TextArea(existing == null ? "" : existing.text());
        text.setId("move-note-text");
        text.setWrapText(true);
        text.setPrefRowCount(7);
        Label error = new Label();
        error.setStyle("-fx-text-fill: #a00000;");
        VBox content = new VBox(8, targets, text, error);
        content.setPrefWidth(520);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(ActionEvent.ACTION, event -> {
            if (text.getText().isBlank() || text.getText().strip().length() > MoveNotes.MAX_TEXT) {
                error.setText("Enter 1-" + MoveNotes.MAX_TEXT + " characters.");
                event.consume();
            }
        });
        dialog.setResultConverter(button -> button == ButtonType.OK ? text.getText().strip() : null);
        dialog.showAndWait().ifPresent(value -> {
            MoveNotes.Note note = new MoveNotes.Note(existing == null ? UUID.randomUUID() : existing.id(),
                    turn, selected, value);
            if (!note.equals(existing)) {
                book.notes.put(note);
                book.dirty = true;
                refresh();
                list.getSelectionModel().select(note);
            }
        });
    }

    private void delete() {
        pause.run();
        var note = list.getSelectionModel().getSelectedItem();
        if (confirm("Delete annotation?", note.text(), ButtonType.YES, ButtonType.NO) != ButtonType.YES)
            return;
        book.notes.remove(note);
        book.dirty = true;
        refresh();
    }

    private void load() {
        pause.run();
        FileChooser chooser = chooser("Load annotations for " + book.title);
        File file = chooser.showOpenDialog(owner());
        if (file == null) return;
        try {
            MoveNotes.Content loaded = book.notes.read(file.toPath());
            if (book.dirty && confirm("Replace unsaved annotations?",
                    "Loading will replace this game's move annotations, game notes and phase notes.",
                    ButtonType.YES, ButtonType.CANCEL)
                    != ButtonType.YES)
                return;
            book.notes.replace(loaded);
            book.file = file.toPath().toAbsolutePath();
            book.dirty = false;
            editorBook = null;
            refresh();
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept("Unable to load annotations", exception);
        }
    }

    private boolean save(Book target) {
        pause.run();
        FileChooser chooser = chooser("Save annotations for " + target.title);
        chooser.setInitialFileName(target.file == null ? "annotations.notes.json"
                : target.file.getFileName().toString());
        if (target.file != null && Files.isDirectory(target.file.getParent()))
            chooser.setInitialDirectory(target.file.getParent().toFile());
        File file = chooser.showSaveDialog(owner());
        if (file == null) return false;
        Path path = file.toPath().toAbsolutePath();
        if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".notes.json")) {
            path = path.resolveSibling(path.getFileName() + ".notes.json");
            if (Files.exists(path) && confirm("Replace annotation file?", path.toString(),
                    ButtonType.YES, ButtonType.NO) != ButtonType.YES)
                return false;
        }
        try {
            target.notes.write(path);
            target.file = path;
            target.dirty = false;
            refresh();
            return true;
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept("Unable to save annotations", exception);
            return false;
        }
    }

    public boolean confirmClose() {
        pause.run();
        List<Book> unsaved = books.values().stream().filter(value -> value.dirty).toList();
        if (unsaved.isEmpty()) return true;
        ButtonType saveAll = new ButtonType("Save all", ButtonBar.ButtonData.YES);
        ButtonType discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        ButtonType result = confirm("Unsaved annotations and notes",
                unsaved.size() + " game(s) have unsaved annotations or notes.", saveAll, discard, ButtonType.CANCEL);
        if (result == discard) return true;
        if (result != saveAll) return false;
        for (Book target : unsaved)
            if (!save(target)) return false;
        return true;
    }

    private void refresh() {
        list.getItems().setAll(book.notes.entries().stream().filter(note -> note.turn() == turn).toList());
        refreshingNotes = true;
        try {
            gameHeading.setText("Game notes - " + book.title);
            var position = history.positions().get(turn);
            phaseHeading.setText("Phase notes - " + position.moment().year() + " "
                    + position.moment().gamePhase().name().replace('_', ' ')
                    + (position.terminal() ? " [final]" : ""));
            showNote(gameNotes, book.notes.gameNote(), editorBook != book);
            showNote(phaseNotes, book.notes.phaseNote(turn), editorBook != book || editorTurn != turn);
            editorBook = book;
            editorTurn = turn;
            gameError.setText("");
            phaseError.setText("");
        } finally {
            refreshingNotes = false;
        }
        refreshStatus();
    }

    private static void showNote(TextArea editor, String text, boolean contextChanged) {
        // Reset undo even when different games or phases contain identical text.
        if (contextChanged)
            editor.clear();
        if (contextChanged || !editor.getText().equals(text))
            editor.setText(text);
    }

    private void refreshStatus() {
        refreshSummary();
        refreshSymbolButtons();
        list.refresh();
        symbolsChanged.accept(book.notes.symbols(turn));
    }

    private void refreshSummary() {
        int notes = list.getItems().size();
        Map<String, MoveNotes.Symbol> symbols = book.notes.symbols(turn);
        int generalNotes = (book.notes.gameNote().isEmpty() ? 0 : 1) + (book.notes.phaseNote(turn).isEmpty() ? 0 : 1);
        tabTitle.set("My annotations (" + (notes + symbols.size() + generalNotes) + ")" + (book.dirty ? " *" : ""));
        summary.setText(notes + " text note(s), " + symbols.size() + " symbol(s) this turn; "
                + book.notes.entries().size() + " text note(s), " + book.notes.marks().size()
                + " symbol(s) in this game. Game notes: " + (book.notes.gameNote().isEmpty() ? "none" : "present")
                + "; phase notes: " + book.notes.phaseNotes().size() + " phase(s). "
                + (book.dirty ? "Unsaved changes. " : "")
                + (book.file == null ? "No annotation file saved or loaded." : book.file.toString()));
    }

    private DiplomacyText.Content describe(List<String> keys) {
        DiplomacyText.Content content = new DiplomacyText.Content();
        for (var order : history.positions().get(turn).orders().stream()
                .filter(order -> keys.contains(MoveNotes.key(order)))
                .distinct().toList()) {
            if (!content.text().isEmpty())
                content.text("; ");
            content.text(DiplomacyText.orderText(order)).symbolSuffix(symbol(order));
        }
        return content;
    }

    private Window owner() { return getScene().getWindow(); }

    private ButtonType confirm(String title, String text, ButtonType... buttons) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "", buttons);
        alert.getDialogPane().setContent(DiplomacyText.inline(new DiplomacyText.Content().text(text)));
        alert.initOwner(owner());
        alert.setHeaderText(title);
        return alert.showAndWait().orElse(ButtonType.CANCEL);
    }

    private static FileChooser chooser(String title) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "JReferee annotations and notes", "*.notes.json"));
        return chooser;
    }

    private static Button button(String text, String id, Runnable action) {
        Button button = new Button(text);
        button.setId(id);
        button.setOnAction(event -> action.run());
        return button;
    }

}
