package ui.fx;

import contracts.PressForm;
import domain.Nation;
import game.press.PublicPress;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.shape.Polygon;
import javafx.scene.shape.Rectangle;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Per-phase private conversations or public broadcasts. */
public final class PressPane extends VBox {

    private enum Addressing {
        FROM("FROM another nation"), TO("TO another nation"), FULL("Full addresses");
        private final String label;
        Addressing(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record Conversation(List<Nation> participants) {
        static Conversation of(PressForm message) {
            return new Conversation(List.copyOf(message.participants()));
        }

        String label() {
            return participants.stream().map(DiplomacyText::countryName).collect(Collectors.joining(" / "));
        }
    }

    private final ComboBox<Nation> protagonist;
    private final boolean publicPress;
    private final String title;
    private final ListView<Conversation> conversations = new ListView<>();
    private final Map<Conversation, List<MoveNotes.Press>> threads = new LinkedHashMap<>();
    private final ListView<MoveNotes.Press> messages = new ListView<>();
    private final Label heading = new Label("No game open.");
    private final Label summary = new Label();
    private final BooleanProperty unavailable = new SimpleBooleanProperty(true);
    private final StringProperty tabTitle = new SimpleStringProperty("Press");
    private final Runnable pause;
    private final Consumer<GameDocument> changed;
    private final ObservableBooleanValue busy;
    private GameDocument document;
    private int turn;
    private String phaseLabel;
    private boolean refreshing;

    public PressPane(ObservableBooleanValue busy, Runnable pause, DocumentDialogs files,
                     Consumer<GameDocument> changed) {
        this(busy, pause, files, changed, false);
    }

    public PressPane(ObservableBooleanValue busy, Runnable pause, DocumentDialogs files,
                     Consumer<GameDocument> changed, boolean publicPress) {
        super(6);
        this.publicPress = publicPress;
        title = publicPress ? "Public Press" : "Press";
        tabTitle.set(title);
        protagonist = nations(id("protagonist"), true);
        this.pause = Objects.requireNonNull(pause);
        this.changed = Objects.requireNonNull(changed);
        this.busy = Objects.requireNonNull(busy);
        setId(id("ledger"));
        setPadding(new Insets(8));
        protagonist.setAccessibleText("Protagonist nation for this game");
        protagonist.setTooltip(new Tooltip("Optional POV nation. Received: left; sent: right."));
        protagonist.disableProperty().bind(unavailable.or(busy));
        protagonist.setOnShowing(event -> pause.run());
        protagonist.valueProperty().addListener((observable, old, nation) -> {
            if (!refreshing && document != null) {
                pause.run();
                if (document.annotations().setProtagonist(nation)) {
                    changed.accept(document);
                    refresh();
                }
            }
        });
        Button add = button("Add press...", id("add"),
                () -> edit(null, conversations.getSelectionModel().getSelectedItem()));
        Button start = button("New thread...", id("new-thread"), () -> edit(null, null));
        Button edit = button("Edit...", id("edit"),
                () -> edit(messages.getSelectionModel().getSelectedItem(), null));
        Button delete = button("Delete", id("delete"), this::delete);
        Button save = button("Save annotations...", id("save"), () -> files.saveAnnotations(document));
        add.disableProperty().bind(unavailable.or(busy));
        start.disableProperty().bind(add.disableProperty());
        save.disableProperty().bind(add.disableProperty());
        edit.disableProperty().bind(add.disableProperty().or(messages.getSelectionModel().selectedItemProperty().isNull()));
        delete.disableProperty().bind(edit.disableProperty());
        FlowPane controls = new FlowPane(8, 6, add, edit, delete, save);
        if (!publicPress)
            controls.getChildren().addAll(0, List.of(new Label("Protagonist:"), protagonist));
        controls.setRowValignment(javafx.geometry.VPos.CENTER);
        heading.setId(id("heading"));
        heading.setWrapText(true);
        messages.setId(id("messages"));
        messages.setPlaceholder(new Label("No messages."));
        messages.setCellFactory(list -> new PressCell());
        messages.disableProperty().bind(unavailable.or(busy));
        messages.focusedProperty().addListener((observable, old, focused) -> {
            if (focused)
                pause.run();
        });
        conversations.setId(id("threads"));
        conversations.setAccessibleText("Conversation threads for this phase");
        conversations.setPlaceholder(new Label("No threads this phase."));
        conversations.setPrefWidth(210);
        conversations.setCellFactory(list -> new ListCell<>() {
            {
                setPrefWidth(0);
                setWrapText(true);
            }

            @Override protected void updateItem(Conversation conversation, boolean empty) {
                super.updateItem(conversation, empty);
                String label = empty || conversation == null ? null : conversation.label() + "\n"
                        + threads.getOrDefault(conversation, List.of()).size() + " message(s)";
                setText(label);
                setAccessibleText(label);
            }
        });
        conversations.disableProperty().bind(unavailable.or(busy));
        conversations.getSelectionModel().selectedItemProperty().addListener((observable, old, conversation) -> {
            if (!refreshing && document != null) {
                pause.run();
                showConversation(null);
            }
        });
        messages.setMinWidth(160);
        summary.setId(id("summary"));
        summary.setWrapText(true);
        if (publicPress) {
            getChildren().addAll(controls, heading, messages);
            VBox.setVgrow(messages, Priority.ALWAYS);
        } else {
            start.setMaxWidth(Double.MAX_VALUE);
            VBox threadPane = new VBox(6, new Label("Conversations"), conversations, start);
            threadPane.setMinWidth(120);
            VBox.setVgrow(conversations, Priority.ALWAYS);
            SplitPane ledger = new SplitPane(threadPane, messages);
            ledger.setId(id("thread-split"));
            ledger.setDividerPositions(0.27);
            SplitPane.setResizableWithParent(threadPane, false);
            getChildren().addAll(controls, heading, ledger, summary);
            VBox.setVgrow(ledger, Priority.ALWAYS);
        }
    }

    private String id(String suffix) {
        return (publicPress ? "public-press-" : "press-") + suffix;
    }

    public ReadOnlyStringProperty tabTitleProperty() { return tabTitle; }

    public void show(GameDocument document, int turn, String phase) {
        Objects.checkIndex(turn, document.history().positions().size());
        if (this.document != document || this.turn != turn) {
            refreshing = true;
            try {
                conversations.getSelectionModel().clearSelection();
                messages.getSelectionModel().clearSelection();
            } finally {
                refreshing = false;
            }
        }
        this.document = Objects.requireNonNull(document);
        this.turn = turn;
        phaseLabel = phase;
        unavailable.set(false);
        refresh();
    }

    public void documentChanged(GameDocument changed) {
        if (document == changed)
            refresh();
    }

    public void clear() {
        document = null;
        phaseLabel = null;
        turn = 0;
        unavailable.set(true);
        protagonist.setValue(null);
        threads.clear();
        conversations.getItems().clear();
        messages.getItems().clear();
        heading.setText("No game open.");
        summary.setText("");
        tabTitle.set(title);
    }

    private void refresh() {
        refreshing = true;
        try {
            heading.setText(document.title() + " / " + phaseLabel);
            protagonist.setValue(document.annotations().protagonist());
            var selected = messages.getSelectionModel().getSelectedItem();
            var conversation = conversations.getSelectionModel().getSelectedItem();
            var phasePress = document.annotations().press(turn);
            if (publicPress) {
                PublicPress transcript = document.annotations().publicPress();
                Set<UUID> ids = transcript.at(document.history().positions().get(turn).moment()).stream()
                        .map(PressForm::id).collect(Collectors.toSet());
                showMessages(phasePress.stream().filter(message -> ids.contains(message.id())).toList(), selected);
                tabTitle.set(title + " (" + messages.getItems().size() + ")"
                        + (document.annotationsDirty() ? " *" : ""));
                return;
            }
            phasePress = phasePress.stream().filter(message -> !message.broadcast()).toList();
            // Protagonist controls the editor layout; all recorded conversations stay editable.
            threads.clear();
            for (var message : phasePress)
                threads.computeIfAbsent(Conversation.of(message), key -> new ArrayList<>()).add(message);
            if (selected != null)
                conversation = phasePress.stream().filter(message -> message.id().equals(selected.id()))
                        .map(Conversation::of).findFirst().orElse(conversation);
            var available = List.copyOf(threads.keySet());
            if (!conversations.getItems().equals(available))
                conversations.getItems().setAll(available);
            if (conversation != null && threads.containsKey(conversation))
                conversations.getSelectionModel().select(conversation);
            else
                conversations.getSelectionModel().selectFirst();
            conversations.refresh();
            showConversation(selected);
            tabTitle.set(title + " (" + phasePress.size() + ")" + (document.annotationsDirty() ? " *" : ""));
        } finally {
            refreshing = false;
        }
    }

    private void showConversation(MoveNotes.Press selected) {
        var conversation = conversations.getSelectionModel().getSelectedItem();
        var visible = threads.getOrDefault(conversation, List.of());
        showMessages(visible, selected);
        summary.setText(threads.size() + " thread(s) this phase | " + visible.size() + " message(s)"
                + (document.annotationsDirty() ? " | Unsaved annotations" : ""));
    }

    private void showMessages(List<MoveNotes.Press> visible, MoveNotes.Press selected) {
        if (!messages.getItems().equals(visible))
            messages.getItems().setAll(visible);
        messages.getSelectionModel().clearSelection();
        if (selected != null)
            visible.stream().filter(message -> message.id().equals(selected.id()))
                    .findFirst().ifPresent(message -> messages.getSelectionModel().select(message));
        messages.refresh();
    }

    private void edit(MoveNotes.Press existing, Conversation conversation) {
        pause.run();
        GameDocument target = document;
        int phase = turn;
        Nation perspective = target.annotations().protagonist();
        List<Nation> participants = conversation == null ? List.of() : conversation.participants();
        Nation initialSender = existing != null ? existing.sender()
                : participants.isEmpty() ? perspective
                : perspective != null && participants.contains(perspective) ? perspective : participants.getFirst();
        List<Nation> initialRecipients = existing != null ? existing.recipients()
                : participants.stream().filter(nation -> nation != initialSender).toList();
        Dialog<MoveNotes.Press> dialog = new Dialog<>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle(existing == null ? publicPress ? "Record public press" : "Record press"
                : publicPress ? "Edit public press" : "Edit press");
        dialog.setHeaderText(heading.getText());
        ComboBox<Addressing> mode = new ComboBox<>();
        mode.setId(id("addressing"));
        mode.getItems().setAll(perspective == null ? List.of(Addressing.FULL) : List.of(Addressing.values()));
        Addressing initial = perspective == null ? Addressing.FULL : Addressing.FROM;
        if (existing != null || conversation != null)
            initial = perspective != null && initialSender == perspective && initialRecipients.size() == 1
                    ? Addressing.TO : perspective != null && initialRecipients.equals(List.of(perspective))
                    ? Addressing.FROM : Addressing.FULL;
        mode.setValue(initial);
        ComboBox<Nation> other = nations(id("other"), false);
        other.getItems().remove(perspective);
        other.setPromptText("Choose nation");
        if ((existing != null || conversation != null) && initial != Addressing.FULL)
            other.setValue(initial == Addressing.FROM ? initialSender : initialRecipients.getFirst());
        ComboBox<Nation> sender = nations(id("sender"), false);
        sender.setPromptText("Choose sender");
        sender.setValue(initialSender);
        Map<Nation, CheckBox> recipients = new EnumMap<>(Nation.class);
        FlowPane recipientChoices = new FlowPane(8, 6);
        for (Nation nation : Nation.values()) {
            CheckBox check = new CheckBox(DiplomacyText.countryName(nation));
            check.setId(id("to-" + nation.name().toLowerCase(Locale.ROOT)));
            check.setSelected(initialRecipients.contains(nation));
            recipients.put(nation, check);
            recipientChoices.getChildren().add(check);
        }
        HBox shorthand = new HBox(8, new Label("Nation:"), other);
        shorthand.setAlignment(Pos.CENTER_LEFT);
        shorthand.visibleProperty().bind(mode.valueProperty().isNotEqualTo(Addressing.FULL));
        shorthand.managedProperty().bind(shorthand.visibleProperty());
        HBox from = new HBox(8, new Label("From:"), sender);
        from.setAlignment(Pos.CENTER_LEFT);
        VBox full = new VBox(6);
        if (!publicPress)
            full.getChildren().addAll(from, new Label("To:"), recipientChoices);
        full.visibleProperty().bind(mode.valueProperty().isEqualTo(Addressing.FULL));
        full.managedProperty().bind(full.visibleProperty());
        TextArea text = new TextArea(existing == null ? "" : existing.text());
        text.setId(id("text"));
        text.setPromptText("Record the message...");
        text.setWrapText(true);
        text.setPrefRowCount(8);
        Label count = new Label();
        count.textProperty().bind(Bindings.length(text.textProperty()).asString("%d / " + MoveNotes.MAX_TEXT));
        Label error = new Label();
        error.setId(id("error"));
        error.getStyleClass().add("viewer-error");
        error.setWrapText(true);
        error.visibleProperty().bind(error.textProperty().isNotEmpty());
        error.managedProperty().bind(error.visibleProperty());
        VBox content = publicPress ? new VBox(8, from, text, count, error)
                : new VBox(8, mode, shorthand, full, text, count, error);
        if (!publicPress && perspective != null)
            content.getChildren().addFirst(new Label("Protagonist: " + DiplomacyText.countryName(perspective)));
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        UUID id = existing == null ? UUID.randomUUID() : existing.id();
        Supplier<MoveNotes.Press> value = () -> {
            Nation author;
            List<Nation> addressees;
            if (publicPress) {
                author = sender.getValue();
                addressees = List.of(Nation.values());
            } else if (mode.getValue() == Addressing.FULL) {
                author = sender.getValue();
                addressees = recipients.entrySet().stream().filter(entry -> entry.getValue().isSelected())
                        .map(Map.Entry::getKey).toList();
            } else {
                if (other.getValue() == null)
                    throw new IllegalArgumentException("Choose the other nation.");
                author = mode.getValue() == Addressing.FROM ? other.getValue() : perspective;
                addressees = List.of(mode.getValue() == Addressing.FROM ? perspective : other.getValue());
            }
            if (author == null)
                throw new IllegalArgumentException("Choose the sender.");
            if (existing != null)
                return existing.revised(author, addressees, text.getText());
            return publicPress ? MoveNotes.Press.broadcast(id, phase, author, text.getText())
                    : new MoveNotes.Press(id, phase, author, addressees, text.getText());
        };
        dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(ActionEvent.ACTION, event -> {
            try {
                MoveNotes.Press revised = value.get();
                int removed = existing == null ? 0 : existing.annotations().size() - revised.annotations().size();
                if (removed > 0) {
                    Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                            "This edit would remove " + removed + " annotation(s) whose text ranges cannot be preserved."
                                    + " Other annotations are retained.",
                            ButtonType.OK, ButtonType.CANCEL);
                    confirm.initOwner(dialog.getDialogPane().getScene().getWindow());
                    confirm.setHeaderText("Remove annotations affected by the text edit?");
                    if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK)
                        event.consume();
                }
            } catch (IllegalArgumentException exception) {
                error.setText(exception.getMessage());
                event.consume();
            }
        });
        dialog.setResultConverter(button -> button == ButtonType.OK ? value.get() : null);
        dialog.showAndWait().ifPresent(message -> {
            if (!message.equals(existing)) {
                target.annotations().putPress(message);
                changed.accept(target);
                refresh();
                if (!publicPress)
                    conversations.getSelectionModel().select(Conversation.of(message));
                messages.getSelectionModel().select(message);
                messages.scrollTo(message);
            }
        });
    }

    private void delete() {
        pause.run();
        MoveNotes.Press message = messages.getSelectionModel().getSelectedItem();
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "Remove this message from the phase ledger?",
                ButtonType.YES, ButtonType.NO);
        confirm.initOwner(getScene().getWindow());
        confirm.setHeaderText("Delete press message?");
        if (confirm.showAndWait().orElse(ButtonType.NO) == ButtonType.YES) {
            document.annotations().removePress(message);
            changed.accept(document);
            refresh();
        }
    }

    private void editAnnotation(MoveNotes.Press message, int start, int end, MoveNotes.PressAnnotation existing) {
        if (document == null || busy.get())
            return;
        pause.run();
        GameDocument target = document;
        Dialog<String> dialog = new Dialog<>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle(existing == null ? "Add press annotation" : "Edit press annotation");
        TextArea quote = new TextArea(message.text().substring(start, end));
        quote.setId(id("annotation-quote"));
        quote.setEditable(false);
        quote.setWrapText(true);
        quote.setPrefRowCount(3);
        TextArea note = new TextArea(existing == null ? "" : existing.text());
        note.setId(id("annotation-text"));
        note.setWrapText(true);
        note.setPrefRowCount(6);
        ComboBox<MoveNotes.PressColor> color = new ComboBox<>();
        color.setId(id("annotation-color"));
        color.setAccessibleText("Annotation underline color");
        color.getItems().setAll(MoveNotes.PressColor.values());
        color.setCellFactory(list -> pressColorCell());
        color.setButtonCell(pressColorCell());
        color.setValue(existing == null ? MoveNotes.PressColor.GREY : existing.color());
        HBox colorRow = new HBox(8, new Label("Underline color:"), color);
        colorRow.setAlignment(Pos.CENTER_LEFT);
        Label error = new Label();
        error.setId(id("annotation-error"));
        error.getStyleClass().add("viewer-error");
        error.setWrapText(true);
        VBox content = new VBox(8, new Label("Selected text:"), quote, new Label("Annotation:"), note, colorRow, error);
        content.setPrefWidth(520);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(ActionEvent.ACTION, event -> {
            if (note.getText().isBlank() || note.getText().strip().length() > MoveNotes.MAX_TEXT) {
                error.setText("Enter 1-" + MoveNotes.MAX_TEXT + " characters for the annotation.");
                event.consume();
            } else if (color.getValue() == null) {
                error.setText("Choose an underline color.");
                event.consume();
            }
        });
        dialog.setResultConverter(button -> button == ButtonType.OK ? note.getText().strip() : null);
        dialog.setOnShown(event -> note.requestFocus());
        dialog.showAndWait().ifPresent(value -> {
            var annotation = new MoveNotes.PressAnnotation(existing == null ? UUID.randomUUID() : existing.id(),
                    start, end, quote.getText(), value, color.getValue());
            var notes = new ArrayList<>(message.annotations());
            if (existing == null)
                notes.add(annotation);
            else
                notes.set(notes.indexOf(existing), annotation);
            replaceAnnotatedMessage(target, message, message.withAnnotations(notes));
        });
    }

    private void deleteAnnotation(MoveNotes.Press message, MoveNotes.PressAnnotation note) {
        if (document == null || busy.get())
            return;
        pause.run();
        GameDocument target = document;
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "Remove the annotation for:\n" + note.quote(),
                ButtonType.YES, ButtonType.NO);
        confirm.initOwner(getScene().getWindow());
        confirm.setHeaderText("Delete press annotation?");
        if (confirm.showAndWait().orElse(ButtonType.NO) == ButtonType.YES) {
            var notes = new ArrayList<>(message.annotations());
            notes.remove(note);
            replaceAnnotatedMessage(target, message, message.withAnnotations(notes));
        }
    }

    private void replaceAnnotatedMessage(GameDocument target, MoveNotes.Press before, MoveNotes.Press after) {
        if (before.equals(after))
            return;
        target.annotations().putPress(after);
        changed.accept(target);
        refresh();
        messages.getSelectionModel().select(after);
    }

    private List<MenuItem> annotationActions(PressCell cell, int index) {
        MoveNotes.Press message = cell.getItem();
        if (message == null || document == null)
            return List.of();
        pause.run();
        int start = cell.text.selectionStart(), end = cell.text.selectionEnd();
        MenuItem add = new MenuItem("Annotate selected text...");
        add.setId(id("annotation-add"));
        add.setDisable(start == end || busy.get());
        var exact = message.annotations().stream().filter(note -> note.start() == start && note.end() == end)
                .findFirst().orElse(null);
        if (exact != null)
            add.setText("Edit selected annotation...");
        add.setOnAction(event -> editAnnotation(message, start, end, exact));
        List<MenuItem> actions = new ArrayList<>(List.of(add));
        for (var note : message.annotations()) {
            if (!(start < end && start < note.end() && end > note.start())
                    && !(index >= note.start() && index < note.end()))
                continue;
            String preview = note.text().replace('\n', ' ');
            if (preview.length() > 60)
                preview = preview.substring(0, 60) + "...";
            Menu annotation = new Menu(preview);
            annotation.setId(id("annotation"));
            MenuItem edit = new MenuItem("Edit annotation...");
            edit.setId(id("annotation-edit"));
            edit.setOnAction(event -> editAnnotation(message, note.start(), note.end(), note));
            MenuItem delete = new MenuItem("Delete annotation");
            delete.setId(id("annotation-delete"));
            delete.setOnAction(event -> deleteAnnotation(message, note));
            annotation.getItems().addAll(edit, delete);
            annotation.setDisable(busy.get());
            actions.add(annotation);
        }
        return actions;
    }

    private String address(PressForm message) {
        if (publicPress)
            return DiplomacyText.countryName(message.sender());
        Nation perspective = document.annotations().protagonist();
        String recipients = message.recipients().stream().map(DiplomacyText::countryName)
                .collect(Collectors.joining(", "));
        if (message.sender() == perspective)
            return "TO " + recipients;
        String from = "FROM " + DiplomacyText.countryName(message.sender());
        return perspective != null && message.recipients().size() == 1
                && message.recipients().contains(perspective)
                ? from : from + "  TO " + recipients;
    }

    private boolean onRight(PressForm message) {
        Nation perspective = document.annotations().protagonist();
        if (message.sender() == perspective)
            return true;
        if (perspective != null && message.isVisibleTo(perspective))
            return false;
        if (publicPress)
            return false;
        Nation first = message.recipients().stream().min(Comparator.naturalOrder()).orElseThrow();
        return message.sender().compareTo(first) > 0;
    }

    private final class PressCell extends ListCell<MoveNotes.Press> {
        private final Label address = new Label();
        private final DiplomacyText text = new DiplomacyText();
        private final VBox bubble = new VBox(5, address, text);
        private final Polygon tail = new Polygon();
        private final HBox row = new HBox(-1);

        PressCell() {
            setPrefWidth(0);
            getStyleClass().add("press-cell");
            address.setWrapText(true);
            address.getStyleClass().add("press-address");
            bubble.getStyleClass().add("press-bubble");
            tail.getStyleClass().add("press-tail");
            bubble.setPadding(new Insets(9, 12, 9, 12));
            bubble.setMinWidth(0);
            bubble.prefWidthProperty().bind(Bindings.max(100, widthProperty().subtract(44).multiply(0.8)));
            bubble.maxWidthProperty().bind(bubble.prefWidthProperty());
            HBox.setMargin(tail, new Insets(12, 0, 0, 0));
            row.prefWidthProperty().bind(Bindings.max(0, widthProperty().subtract(20)));
            row.setMinWidth(0);
            text.setContextActions(index -> annotationActions(this, index));
            addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
                if (!isEmpty()) {
                    pause.run();
                    messages.getSelectionModel().select(getIndex());
                }
            });
        }

        @Override protected void updateItem(MoveNotes.Press message, boolean empty) {
            MoveNotes.Press previous = getItem();
            super.updateItem(message, empty);
            row.getStyleClass().removeIf(name -> name.startsWith("press-nation-"));
            setText(null);
            setGraphic(empty || message == null ? null : row);
            if (empty || message == null) {
                text.setText("");
                text.setTextAnnotations(List.of());
                setAccessibleText(null);
                return;
            }
            boolean right = onRight(message);
            row.setAlignment(right ? Pos.TOP_RIGHT : Pos.TOP_LEFT);
            row.getChildren().setAll(right ? List.of(bubble, tail) : List.of(tail, bubble));
            tail.getPoints().setAll(right ? List.of(0d, 0d, 10d, 0d, 0d, 12d)
                    : List.of(0d, 0d, 10d, 0d, 10d, 12d));
            address.setText(address(message));
            text.setText(message.body());
            if (previous == null || !previous.id().equals(message.id()))
                text.selectRange(0, 0);
            text.setTextAnnotations(message.annotations().stream().map(note ->
                    new DiplomacyText.TextAnnotation(note.start(), note.end(), note.text(), note.color())).toList());
            setAccessibleText(address.getText() + "\n" + message.body());
            row.getStyleClass().add("press-nation-" + message.sender().name().toLowerCase(Locale.ROOT));
        }
    }

    private static ListCell<MoveNotes.PressColor> pressColorCell() {
        return new ListCell<>() {
            private final Rectangle swatch = new Rectangle(22, 4);

            @Override protected void updateItem(MoveNotes.PressColor color, boolean empty) {
                super.updateItem(color, empty);
                setText(empty || color == null ? null : color.label());
                setGraphic(empty || color == null ? null : swatch);
                if (!empty && color != null)
                    swatch.setFill(DiplomacyText.underlineColor(color));
            }
        };
    }

    private static ComboBox<Nation> nations(String id, boolean includeNone) {
        ComboBox<Nation> choices = new ComboBox<>();
        choices.setId(id);
        choices.setPromptText(includeNone ? "None (full addresses)" : "Choose nation");
        if (includeNone)
            choices.getItems().add(null);
        choices.getItems().addAll(Nation.values());
        choices.setCellFactory(list -> nationCell(includeNone));
        choices.setButtonCell(nationCell(includeNone));
        return choices;
    }

    private static ListCell<Nation> nationCell(boolean includeNone) {
        return new ListCell<>() {
            @Override protected void updateItem(Nation nation, boolean empty) {
                super.updateItem(nation, empty);
                setText(empty ? null : nation != null ? DiplomacyText.countryName(nation)
                        : includeNone ? "None (full addresses)" : "");
            }
        };
    }

    private static Button button(String text, String id, Runnable action) {
        Button button = new Button(text);
        button.setId(id);
        button.setOnAction(event -> action.run());
        return button;
    }

}