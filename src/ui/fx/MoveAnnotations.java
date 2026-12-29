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
import javafx.stage.Window;

import java.util.*;
import java.util.function.Consumer;

/** Optional per-game annotation editor; source histories remain unchanged. */
public final class MoveAnnotations extends VBox {

    private final TableView<GameHistory.Submission> orders;
    private final ObservableBooleanValue busy;
    private final Runnable pause;
    private final DocumentDialogs files;
    private final Consumer<GameDocument> documentChanged;
    private Consumer<GameDocument> notesChanged;
    private final Consumer<Map<String, MoveNotes.Symbol>> symbolsChanged;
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
    private final ContextMenu textMenu = new ContextMenu();
    private final MenuItem editText = new MenuItem("Add/edit annotation");
    private final StringProperty tabTitle = new SimpleStringProperty("My annotations");
    private GameDocument document;
    private GameDocument editorDocument;
    private int turn;
    private int editorTurn = -1;
    private boolean refreshingNotes;

    public MoveAnnotations(TableView<GameHistory.Submission> orders, ObservableBooleanValue busy,
                           Runnable pause, DocumentDialogs files, Consumer<GameDocument> documentChanged,
                           Consumer<Map<String, MoveNotes.Symbol>> symbolsChanged) {
        super(6);
        this.orders = orders;
        this.busy = busy;
        this.pause = pause;
        this.files = Objects.requireNonNull(files);
        this.documentChanged = Objects.requireNonNull(documentChanged);
        notesChanged = this.documentChanged;
        this.symbolsChanged = Objects.requireNonNull(symbolsChanged);
        setId("move-annotations");
        setPadding(new Insets(8));
        orders.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        orders.getSelectionModel().getSelectedItems().addListener(
                (ListChangeListener<GameHistory.Submission>) change -> refreshSymbolButtons());
        Label help = new Label("Select orders in Order list with Ctrl/Shift, then choose Annotate selected. "
                + "Right-click a map unit to toggle symbols or add a text annotation to the selected orders. "
                + "Right-click a map chess symbol to add or edit its text annotation. "
                + "Each text note can cover several orders. A symbol button sets one chess annotation "
                + "on each selected order; click it again or use Clear symbols to remove it. "
                + "Mixed selections leave all symbol buttons unselected. Save annotations stores "
                + "this game's notes and symbols in its own .notes.json file. Sandbox saves also include "
                + "all of their annotations. Annotation files also include press and the protagonist nation. "
                + "Hover over a map symbol to read the text notes attached to that order.");
        help.setWrapText(true);
        list.setId("move-note-list");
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
        Button save = button("Save annotations...", "move-note-save", () -> {
            files.saveAnnotations(document);
            refreshSummary();
        });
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
        textMenu.setId("map-text-annotation-menu");
        editText.setId("map-text-annotation-edit");
        editText.disableProperty().bind(unavailable.or(busy));
        textMenu.getItems().add(editText);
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
        error.getStyleClass().add("viewer-error");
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
            if (refreshingNotes || document == null)
                return;
            pause.run();
            boolean changed = phase ? document.annotations().setPhaseNote(turn, text)
                    : document.annotations().setGameNote(text);
            if (changed) {
                notesChanged.accept(document);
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

    public void setOnNotesChanged(Consumer<GameDocument> changed) {
        notesChanged = Objects.requireNonNull(changed);
    }

    public void setUndoActions(Runnable undo, Runnable redo, Runnable selectionChanged,
                               ObservableBooleanValue canUndo, ObservableBooleanValue canRedo) {
        for (TextArea editor : List.of(gameNotes, phaseNotes)) {
            editor.anchorProperty().addListener(observable -> selectionChanged.run());
            editor.caretPositionProperty().addListener(observable -> selectionChanged.run());
            MenuItem undoItem = new MenuItem("Undo");
            MenuItem redoItem = new MenuItem("Redo");
            undoItem.disableProperty().bind(Bindings.not(canUndo).or(busy));
            redoItem.disableProperty().bind(Bindings.not(canRedo).or(busy));
            undoItem.setOnAction(event -> undo.run());
            redoItem.setOnAction(event -> redo.run());
            MenuItem cut = new MenuItem("Cut"), copy = new MenuItem("Copy"), paste = new MenuItem("Paste");
            MenuItem all = new MenuItem("Select all");
            cut.setOnAction(event -> editor.cut());
            copy.setOnAction(event -> editor.copy());
            paste.setOnAction(event -> editor.paste());
            all.setOnAction(event -> editor.selectAll());
            cut.disableProperty().bind(editor.selectedTextProperty().isEmpty().or(busy));
            copy.disableProperty().bind(editor.selectedTextProperty().isEmpty());
            paste.disableProperty().bind(busy);
            ContextMenu menu = new ContextMenu(undoItem, redoItem, new SeparatorMenuItem(), cut, copy, paste, all);
            menu.setOnShowing(event -> editor.requestFocus());
            editor.setContextMenu(menu);
        }
    }

    public MoveNotes.Content content() {
        if (document == null)
            throw new IllegalStateException("Select a game before copying its annotations.");
        return document.annotations().content();
    }

    public void documentSaved(GameDocument saved) {
        if (document == saved) {
            gameHeading.setText("Game notes - " + document.title());
            refreshSummary();
        }
    }

    private void changed() {
        documentChanged.accept(document);
    }

    public MoveNotes.Symbol symbol(GameHistory.Submission order) {
        return document == null ? null : document.annotations().symbols(turn).get(MoveNotes.key(order));
    }

    public Map<String, String> textAnnotations() {
        Map<String, String> result = new LinkedHashMap<>();
        if (document != null)
            for (MoveNotes.Note note : document.annotations().entries())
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
            button.getStyleClass().add("symbol-button");
            button.setTooltip(DiplomacyText.tooltip(new DiplomacyText.Content().symbol(symbol)
                    .text(": " + symbol.label().toLowerCase(Locale.ROOT)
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
            CheckMenuItem item = new CheckMenuItem(symbol.label());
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
        textMenu.hide();
        orderMenu.hide();
        refreshSymbolButtons();
        orderMenu.show(owner, screenX, screenY);
    }

    public void showTextMenu(Node owner, String order, double screenX, double screenY) {
        pause.run();
        orderMenu.hide();
        textMenu.hide();
        editText.setOnAction(event -> {
            textMenu.hide();
            editOrderText(order);
        });
        textMenu.show(owner, screenX, screenY);
    }

    private void editOrderText(String order) {
        var matches = document.annotations().entries().stream()
                .filter(note -> note.turn() == turn && note.orders().contains(order)).toList();
        if (matches.isEmpty()) {
            edit(null, List.of(order));
        } else if (matches.size() == 1) {
            edit(matches.getFirst());
        } else {
            List<String> choices = new ArrayList<>();
            for (int index = 0; index < matches.size(); index++) {
                String text = matches.get(index).text().replaceAll("\\s+", " ");
                choices.add((index + 1) + ". " + (text.length() > 100 ? text.substring(0, 100) + "..." : text));
            }
            ChoiceDialog<String> dialog = new ChoiceDialog<>(choices.getFirst(), choices);
            dialog.initOwner(owner());
            dialog.setTitle("Edit move annotation");
            dialog.setHeaderText("Choose the text annotation to edit for this order.");
            dialog.getDialogPane().setId("map-text-annotation-choice");
            dialog.showAndWait().ifPresent(choice -> edit(matches.get(choices.indexOf(choice))));
        }
    }

    private MoveNotes.Symbol commonSymbol() {
        var selected = orders.getSelectionModel().getSelectedItems();
        if (selected.isEmpty() || document == null)
            return null;
        Map<String, MoveNotes.Symbol> symbols = document.annotations().symbols(turn);
        MoveNotes.Symbol common = symbols.get(MoveNotes.key(selected.getFirst()));
        return selected.stream().allMatch(order -> symbols.get(MoveNotes.key(order)) == common) ? common : null;
    }

    private void setSymbol(MoveNotes.Symbol symbol) {
        pause.run();
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).distinct().toList();
        if (document.annotations().setSymbol(turn, selected, symbol))
            changed();
        refreshStatus();
    }

    private void refreshSymbolButtons() {
        List<String> selected = orders.getSelectionModel().getSelectedItems().stream()
                .map(MoveNotes::key).toList();
        Map<String, MoveNotes.Symbol> symbols = document == null ? Map.of() : document.annotations().symbols(turn);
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

    public void show(GameDocument document, int turn) {
        orderMenu.hide();
        textMenu.hide();
        Objects.checkIndex(turn, document.history().positions().size());
        this.document = Objects.requireNonNull(document);
        this.turn = turn;
        unavailable.set(false);
        refresh();
    }

    private void edit(MoveNotes.Note existing) {
        List<String> selected = existing == null
                ? orders.getSelectionModel().getSelectedItems().stream().map(MoveNotes::key).distinct().sorted().toList()
                : existing.orders();
        edit(existing, selected);
    }

    private void edit(MoveNotes.Note existing, List<String> selected) {
        pause.run();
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
        error.getStyleClass().add("viewer-error");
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
                document.annotations().put(note);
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
        document.annotations().remove(note);
        changed();
        refresh();
    }

    private void load() {
        if (files.loadAnnotations(document)) {
            editorDocument = null;
            refresh();
        }
    }

    public void clear() {
        orderMenu.hide();
        textMenu.hide();
        document = null;
        editorDocument = null;
        editorTurn = -1;
        turn = 0;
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
        list.getItems().setAll(document.annotations().entries().stream().filter(note -> note.turn() == turn).toList());
        refreshingNotes = true;
        try {
            gameHeading.setText("Game notes - " + document.title());
            var position = document.history().positions().get(turn);
            phaseHeading.setText("Phase notes - " + position.moment().year() + " "
                    + position.moment().gamePhase().name().replace('_', ' ')
                    + (position.terminal() ? " [final]" : ""));
            showNote(gameNotes, document.annotations().gameNote(), editorDocument != document);
            showNote(phaseNotes, document.annotations().phaseNote(turn), editorDocument != document || editorTurn != turn);
            editorDocument = document;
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
        symbolsChanged.accept(document.annotations().symbols(turn));
    }

    private void refreshSummary() {
        int notes = list.getItems().size();
        MoveNotes annotations = document.annotations();
        Map<String, MoveNotes.Symbol> symbols = annotations.symbols(turn);
        int generalNotes = (annotations.gameNote().isEmpty() ? 0 : 1) + (annotations.phaseNote(turn).isEmpty() ? 0 : 1);
        boolean sandbox = document.saveKind() == GameDocument.SaveKind.SANDBOX;
        var file = document.annotationFile().path();
        tabTitle.set("My annotations (" + (notes + symbols.size() + generalNotes) + ")"
                + (document.annotationsDirty() ? " *" : ""));
        summary.setText(notes + " text note(s), " + symbols.size() + " symbol(s) this turn; "
                + annotations.entries().size() + " text note(s), " + annotations.marks().size()
                + " symbol(s) in this game. Game notes: " + (annotations.gameNote().isEmpty() ? "none" : "present")
                + "; phase notes: " + annotations.phaseNotes().size() + " phase(s); press: "
                + annotations.press().size() + " message(s). "
                + (document.annotationsDirty() ? "Unsaved changes. " : "")
                + (sandbox ? "Included with Save sandbox. " : "")
                + (file == null ? !sandbox ? "No annotation file saved or loaded."
                : document.file() == null ? "Sandbox has not been saved." : document.file().toString()
                : file.toString()));
    }

    private DiplomacyText.Content describe(List<String> keys) {
        DiplomacyText.Content content = new DiplomacyText.Content();
        for (var order : document.history().positions().get(turn).orders().stream()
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

    private static Button button(String text, String id, Runnable action) {
        Button button = new Button(text);
        button.setId(id);
        button.setOnAction(event -> action.run());
        return button;
    }

}