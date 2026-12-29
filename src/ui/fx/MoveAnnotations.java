package ui.fx;

import game.record.GameHistory;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import javafx.collections.ListChangeListener;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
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
        MoveNotes notes;
        final Sandbox sandbox;
        Path file;
        MoveNotes.Content savedContent;

        Book(String title, MoveNotes notes) {
            this(title, notes, null);
        }

        Book(String title, MoveNotes notes, Sandbox sandbox) {
            this.title = title;
            this.notes = notes;
            this.sandbox = sandbox;
            savedContent = notes.content();
        }

        boolean unsaved() {
            return sandbox == null ? !notes.content().equals(savedContent) : sandbox.annotationsDirty();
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
    private final ContextMenu orderMenu = new ContextMenu();
    private final StringProperty tabTitle = new SimpleStringProperty("My annotations");
    private GameHistory history;
    private Book book;
    private Book editorBook;
    private int turn;
    private int editorTurn = -1;
    private boolean refreshingNotes;
    private String context = "";
    private Consumer<Sandbox> sandboxChanged = sandbox -> {};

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
                + "Right-click a map unit to toggle symbols or add a text annotation to the selected orders. "
                + "Each text note can cover several orders. A symbol button sets one chess annotation "
                + "on each selected order; click it again or use Clear symbols to remove it. "
                + "Mixed selections leave all symbol buttons unselected. Save annotations stores "
                + "this game's notes and symbols in its own .notes.json file. Sandbox saves also include "
                + "all of their annotations. "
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
                + "Use Save sandbox to include notes with the sandbox, or Save annotations for a separate "
                + "file for this game. Clear an editor to remove its note.");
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
        configureOrderMenu();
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
                changed();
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

    public MoveNotes.Content content() {
        if (book == null)
            throw new IllegalStateException("Select a game before copying its annotations.");
        return book.notes.content();
    }

    public void setOnSandboxChanged(Consumer<Sandbox> listener) {
        sandboxChanged = Objects.requireNonNull(listener);
    }

    public void sandboxSaved(Sandbox sandbox) {
        if (book != null && book.sandbox == sandbox)
            refreshSummary();
    }

    private void changed() {
        if (book.sandbox != null)
            sandboxChanged.accept(book.sandbox);
    }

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

    private void configureOrderMenu() {
        orderMenu.setId("unit-annotation-menu");
        MenuItem noOrder = new MenuItem("This unit has no submitted order to annotate.");
        noOrder.setDisable(true);
        noOrder.visibleProperty().bind(noSelection);
        orderMenu.getItems().add(noOrder);
        for (MoveNotes.Symbol symbol : MoveNotes.Symbol.values()) {
            CheckMenuItem item = new CheckMenuItem(symbol.name().substring(0, 1)
                    + symbol.name().substring(1).toLowerCase(Locale.ROOT));
            item.setId("unit-symbol-" + symbol.name().toLowerCase(Locale.ROOT));
            item.setGraphic(DiplomacyText.compact(new DiplomacyText.Content().symbol(symbol), 24));
            item.setUserData(symbol);
            item.disableProperty().bind(noSelection.or(unavailable).or(busy));
            item.setOnAction(event -> setSymbol(commonSymbol() == symbol ? null : symbol));
            orderMenu.getItems().add(item);
        }
        MenuItem clear = new MenuItem("Clear chess annotations");
        clear.setId("unit-symbol-clear");
        clear.disableProperty().bind(nothingToClear.or(unavailable).or(busy));
        clear.setOnAction(event -> setSymbol(null));
        MenuItem add = new MenuItem("Add annotation...");
        add.setId("unit-annotation-add");
        add.disableProperty().bind(noSelection.or(unavailable).or(busy));
        add.setOnAction(event -> edit(null));
        orderMenu.getItems().addAll(clear, new SeparatorMenuItem(), add);
    }

    public void showOrderMenu(Node owner, double screenX, double screenY) {
        pause.run();
        orderMenu.hide();
        refreshSymbolButtons();
        orderMenu.show(owner, screenX, screenY);
    }

    private MoveNotes.Symbol commonSymbol() {
        var selected = orders.getSelectionModel().getSelectedItems();
        if (selected.isEmpty() || book == null)
            return null;
        Map<String, MoveNotes.Symbol> symbols = book.notes.symbols(turn);
        MoveNotes.Symbol common = symbols.get(MoveNotes.key(selected.getFirst()));
        return selected.stream().allMatch(order -> symbols.get(MoveNotes.key(order)) == common) ? common : null;
    }

    private void setSymbol(MoveNotes.Symbol symbol) {
        pause.run();
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).distinct().toList();
        if (book.notes.setSymbol(turn, selected, symbol))
            changed();
        refreshStatus();
    }

    private void refreshSymbolButtons() {
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).toList();
        Map<String, MoveNotes.Symbol> symbols = book == null ? Map.of() : book.notes.symbols(turn);
        noSelection.set(selected.isEmpty());
        nothingToClear.set(selected.stream().noneMatch(symbols::containsKey));
        MoveNotes.Symbol common = commonSymbol();
        for (ToggleGroup group : symbolGroups)
            group.selectToggle(group.getToggles().stream()
                    .filter(toggle -> toggle.getUserData() == common).findFirst().orElse(null));
        for (MenuItem item : orderMenu.getItems())
            if (item instanceof CheckMenuItem check)
                check.setSelected(check.getUserData() == common);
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
        orderMenu.hide();
        if (this.history != history || !this.context.equals(context)) {
            MoveNotes candidate = new MoveNotes(history, context);
            book = books.computeIfAbsent(candidate.gameId() + "/" + candidate.fingerprint(),
                    key -> new Book(title, candidate));
            this.history = history;
            this.context = context;
        }
        this.turn = turn;
        unavailable.set(false);
        refresh();
    }

    public void showSandbox(Sandbox sandbox, int turn) {
        orderMenu.hide();
        context = sandbox.annotations().gameId();
        book = books.computeIfAbsent(context,
                key -> new Book(sandbox.title(), sandbox.annotations(), sandbox));
        book.notes = sandbox.annotations();
        history = sandbox.history();
        this.turn = turn;
        unavailable.set(false);
        refresh();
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
                changed();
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
        changed();
        refresh();
    }

    private void load() {
        pause.run();
        FileChooser chooser = chooser("Load annotations for " + book.title);
        File file = chooser.showOpenDialog(owner());
        if (file == null) return;
        try {
            MoveNotes.Content loaded = book.notes.read(file.toPath());
            if (book.unsaved() && confirm("Replace unsaved annotations?",
                    "Loading will replace this game's move annotations, game notes and phase notes.",
                    ButtonType.YES, ButtonType.CANCEL)
                    != ButtonType.YES)
                return;
            book.notes.replace(loaded);
            book.file = file.toPath().toAbsolutePath();
            book.savedContent = book.notes.content();
            if (book.sandbox != null)
                sandboxChanged.accept(book.sandbox);
            editorBook = null;
            refresh();
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept("Unable to load annotations", exception);
        }
    }

    private boolean save(Book target) {
        pause.run();
        FileChooser chooser = chooser("Save annotations for " + target.title);
        chooser.setInitialFileName(target.file == null ? target.notes.fileName(target.title)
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
            target.savedContent = target.notes.content();
            refresh();
            return true;
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept("Unable to save annotations", exception);
            return false;
        }
    }

    private List<Book> unsavedGames() {
        return books.values().stream().filter(value -> value.sandbox == null && value.unsaved()).toList();
    }

    public int unsavedGameCount() {
        return unsavedGames().size();
    }

    public boolean saveUnsavedGames() {
        pause.run();
        for (Book target : unsavedGames())
            if (!save(target)) return false;
        return true;
    }

    public boolean confirmClose() {
        pause.run();
        int count = unsavedGameCount();
        if (count == 0) return true;
        ButtonType saveAll = new ButtonType("Save all", ButtonBar.ButtonData.YES);
        ButtonType discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        ButtonType result = confirm("Unsaved annotations and notes",
                count + " game(s) have unsaved annotations or notes.", saveAll, discard, ButtonType.CANCEL);
        if (result == discard) return true;
        return result == saveAll && saveUnsavedGames();
    }

    public boolean closeGame(String gameId) {
        pause.run();
        List<Book> closing = books.values().stream()
                .filter(value -> value.notes.gameId().equals(gameId)).toList();
        for (Book target : closing) {
            if (target.sandbox != null || !target.unsaved())
                continue;
            ButtonType save = new ButtonType("Save annotations", ButtonBar.ButtonData.YES);
            ButtonType discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
            ButtonType answer = confirm("Close game with unsaved annotations?",
                    target.title + " has unsaved annotations or notes.", save, discard, ButtonType.CANCEL);
            if (answer != discard && (answer != save || !save(target)))
                return false;
        }
        books.values().removeAll(closing);
        if (closing.contains(book))
            clear();
        return true;
    }

    public void clear() {
        orderMenu.hide();
        book = null;
        history = null;
        editorBook = null;
        editorTurn = -1;
        turn = 0;
        context = "";
        unavailable.set(true);
        list.getItems().clear();
        gameNotes.clear();
        phaseNotes.clear();
        gameHeading.setText("Game notes");
        phaseHeading.setText("Phase notes");
        gameError.setText("");
        phaseError.setText("");
        tabTitle.set("My annotations");
        summary.setText("No game open.");
        refreshSymbolButtons();
        symbolsChanged.accept(Map.of());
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
        tabTitle.set("My annotations (" + (notes + symbols.size() + generalNotes) + ")" + (book.unsaved() ? " *" : ""));
        summary.setText(notes + " text note(s), " + symbols.size() + " symbol(s) this turn; "
                + book.notes.entries().size() + " text note(s), " + book.notes.marks().size()
                + " symbol(s) in this game. Game notes: " + (book.notes.gameNote().isEmpty() ? "none" : "present")
                + "; phase notes: " + book.notes.phaseNotes().size() + " phase(s). "
                + (book.unsaved() ? "Unsaved changes. " : "")
                + (book.sandbox == null ? "" : "Included with Save sandbox. ")
                + (book.file == null ? book.sandbox == null ? "No annotation file saved or loaded."
                        : book.sandbox.file() == null ? "Sandbox has not been saved." : book.sandbox.file().toString()
                        : book.file.toString()));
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
