package ui.fx;

import domain.Nation;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Polygon;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Per-phase conversation threads with an optional game-wide viewing perspective. */
public final class PressLedger extends VBox {

    private static final String PAPER = "#f5f0d9";
    private enum Addressing {
        FROM("FROM another nation"), TO("TO another nation"), FULL("Full addresses");
        private final String label;
        Addressing(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record Conversation(List<Nation> participants) {
        static Conversation of(MoveNotes.Press message) {
            Set<Nation> participants = EnumSet.of(message.sender());
            participants.addAll(message.recipients());
            return new Conversation(List.copyOf(participants));
        }

        String label() {
            return participants.stream().map(DiplomacyText::countryName).collect(Collectors.joining(" / "));
        }
    }

    private final ComboBox<Nation> protagonist = nations("press-protagonist", true);
    private final ListView<Conversation> conversations = new ListView<>();
    private final Map<Conversation, List<MoveNotes.Press>> threads = new LinkedHashMap<>();
    private final ListView<MoveNotes.Press> messages = new ListView<>();
    private final Label heading = new Label("No game open.");
    private final Label summary = new Label();
    private final BooleanProperty unavailable = new SimpleBooleanProperty(true);
    private final StringProperty tabTitle = new SimpleStringProperty("Press");
    private final Runnable pause;
    private final Consumer<GameDocument> changed;
    private GameDocument document;
    private int turn;
    private String phaseLabel;
    private boolean refreshing;

    public PressLedger(ObservableBooleanValue busy, Runnable pause, DocumentDialogs files,
                       Consumer<GameDocument> changed) {
        super(6);
        this.pause = Objects.requireNonNull(pause);
        this.changed = Objects.requireNonNull(changed);
        setId("press-ledger");
        setPadding(new Insets(8));
        setStyle("-fx-background-color: " + PAPER + ";");
        protagonist.setAccessibleText("Protagonist nation for this game");
        protagonist.setTooltip(new Tooltip("Optional. Sent messages appear on the right, received messages on the left."
                + "\nChanging the protagonist preserves every message's sender and recipients."));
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
        Button add = button("Add press...", "press-add",
                () -> edit(null, conversations.getSelectionModel().getSelectedItem()));
        Button start = button("New thread...", "press-new-thread", () -> edit(null, null));
        Button edit = button("Edit...", "press-edit",
                () -> edit(messages.getSelectionModel().getSelectedItem(), null));
        Button delete = button("Delete", "press-delete", this::delete);
        Button save = button("Save annotations...", "press-save", () -> files.saveAnnotations(document));
        add.disableProperty().bind(unavailable.or(busy));
        start.disableProperty().bind(add.disableProperty());
        save.disableProperty().bind(add.disableProperty());
        edit.disableProperty().bind(add.disableProperty().or(messages.getSelectionModel().selectedItemProperty().isNull()));
        delete.disableProperty().bind(edit.disableProperty());
        FlowPane controls = new FlowPane(8, 6, new Label("Protagonist:"), protagonist, add, edit, delete, save);
        controls.setRowValignment(javafx.geometry.VPos.CENTER);
        heading.setId("press-heading");
        heading.setWrapText(true);
        heading.setStyle("-fx-font-weight: bold; -fx-text-fill: #403d2c;");
        messages.setId("press-messages");
        messages.setStyle("-fx-control-inner-background: " + PAPER + ";"
                + " -fx-control-inner-background-alt: " + PAPER + "; -fx-background-color: " + PAPER + ";");
        messages.setPlaceholder(new Label("Choose a thread, or record press to start a conversation."));
        messages.setCellFactory(list -> new PressCell());
        messages.disableProperty().bind(unavailable.or(busy));
        messages.focusedProperty().addListener((observable, old, focused) -> {
            if (focused)
                pause.run();
        });
        conversations.setId("press-threads");
        conversations.setAccessibleText("Conversation threads for this phase");
        conversations.setStyle(messages.getStyle());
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
        start.setMaxWidth(Double.MAX_VALUE);
        VBox threadPane = new VBox(6, new Label("Conversations"), conversations, start);
        threadPane.setMinWidth(120);
        VBox.setVgrow(conversations, Priority.ALWAYS);
        messages.setMinWidth(160);
        SplitPane ledger = new SplitPane(threadPane, messages);
        ledger.setId("press-thread-split");
        ledger.setDividerPositions(0.27);
        SplitPane.setResizableWithParent(threadPane, false);
        summary.setId("press-summary");
        summary.setWrapText(true);
        summary.setStyle("-fx-text-fill: #595441;");
        getChildren().addAll(controls, heading, ledger, summary);
        VBox.setVgrow(ledger, Priority.ALWAYS);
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
        tabTitle.set("Press");
    }

    private void refresh() {
        refreshing = true;
        try {
            heading.setText(document.title() + " / " + phaseLabel);
            protagonist.setValue(document.annotations().protagonist());
            var selected = messages.getSelectionModel().getSelectedItem();
            var conversation = conversations.getSelectionModel().getSelectedItem();
            var phasePress = document.annotations().press(turn);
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
            tabTitle.set("Press (" + phasePress.size() + ")" + (document.annotationsDirty() ? " *" : ""));
        } finally {
            refreshing = false;
        }
    }

    private void showConversation(MoveNotes.Press selected) {
        var conversation = conversations.getSelectionModel().getSelectedItem();
        var visible = threads.getOrDefault(conversation, List.of());
        if (!messages.getItems().equals(visible))
            messages.getItems().setAll(visible);
        messages.getSelectionModel().clearSelection();
        if (selected != null)
            visible.stream().filter(message -> message.id().equals(selected.id()))
                    .findFirst().ifPresent(message -> messages.getSelectionModel().select(message));
        messages.refresh();
        summary.setText(threads.size() + " thread(s) this phase; " + visible.size() + " message(s)"
                + (conversation == null ? "." : " in " + conversation.label() + ".")
                + (document.annotations().protagonist() == null
                ? " Full addresses; each exchange uses consistent sides. "
                : " Protagonist's received press on the left; sent press on the right. ")
                + "Included in annotation, sandbox and project saves."
                + (document.annotationsDirty() ? " Unsaved annotations." : ""));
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
        dialog.setTitle(existing == null ? "Record press" : "Edit press");
        dialog.setHeaderText(heading.getText());
        ComboBox<Addressing> mode = new ComboBox<>();
        mode.setId("press-addressing");
        mode.getItems().setAll(perspective == null ? List.of(Addressing.FULL) : List.of(Addressing.values()));
        Addressing initial = perspective == null ? Addressing.FULL : Addressing.FROM;
        if (existing != null || conversation != null)
            initial = perspective != null && initialSender == perspective && initialRecipients.size() == 1
                    ? Addressing.TO : perspective != null && initialRecipients.equals(List.of(perspective))
                    ? Addressing.FROM : Addressing.FULL;
        mode.setValue(initial);
        ComboBox<Nation> other = nations("press-other", false);
        other.getItems().remove(perspective);
        other.setPromptText("Choose nation");
        if ((existing != null || conversation != null) && initial != Addressing.FULL)
            other.setValue(initial == Addressing.FROM ? initialSender : initialRecipients.getFirst());
        ComboBox<Nation> sender = nations("press-sender", false);
        sender.setPromptText("Choose sender");
        sender.setValue(initialSender);
        Map<Nation, CheckBox> recipients = new EnumMap<>(Nation.class);
        FlowPane recipientChoices = new FlowPane(8, 6);
        for (Nation nation : Nation.values()) {
            CheckBox check = new CheckBox(DiplomacyText.countryName(nation));
            check.setId("press-to-" + nation.name().toLowerCase(Locale.ROOT));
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
        VBox full = new VBox(6, from, new Label("To (one or more nations):"), recipientChoices);
        full.visibleProperty().bind(mode.valueProperty().isEqualTo(Addressing.FULL));
        full.managedProperty().bind(full.visibleProperty());
        Label perspectiveHelp = new Label(perspective == null ? "Choose the sender and recipients."
                : "Protagonist: " + DiplomacyText.countryName(perspective)
                + ". FROM and TO fill in this nation's side of the exchange.");
        perspectiveHelp.setWrapText(true);
        TextArea text = new TextArea(existing == null ? "" : existing.text());
        text.setId("press-text");
        text.setPromptText("Record the message...");
        text.setWrapText(true);
        text.setPrefRowCount(8);
        Label count = new Label();
        count.textProperty().bind(Bindings.length(text.textProperty()).asString("%d / " + MoveNotes.MAX_TEXT));
        Label error = new Label();
        error.setId("press-error");
        error.setStyle("-fx-text-fill: #a00000;");
        error.setWrapText(true);
        error.visibleProperty().bind(error.textProperty().isNotEmpty());
        error.managedProperty().bind(error.visibleProperty());
        VBox content = new VBox(8, perspectiveHelp, mode, shorthand, full, text, count, error);
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        UUID id = existing == null ? UUID.randomUUID() : existing.id();
        Supplier<MoveNotes.Press> value = () -> {
            Nation author;
            List<Nation> addressees;
            if (mode.getValue() == Addressing.FULL) {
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
            return new MoveNotes.Press(id, phase, author, addressees, text.getText());
        };
        dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(ActionEvent.ACTION, event -> {
            try {
                value.get();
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

    private String address(MoveNotes.Press message) {
        Nation perspective = document.annotations().protagonist();
        String recipients = message.recipients().stream().map(DiplomacyText::countryName)
                .collect(Collectors.joining(", "));
        if (message.sender() == perspective)
            return "TO " + recipients;
        String from = "FROM " + DiplomacyText.countryName(message.sender());
        return perspective != null && message.recipients().equals(List.of(perspective))
                ? from : from + "  TO " + recipients;
    }

    private boolean onRight(MoveNotes.Press message) {
        Nation perspective = document.annotations().protagonist();
        if (message.sender() == perspective)
            return true;
        if (perspective != null && message.recipients().contains(perspective))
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
            setStyle("-fx-background-color: " + PAPER + "; -fx-padding: 6 8;");
            address.setWrapText(true);
            address.setStyle("-fx-font-weight: bold; -fx-text-fill: #24313c;");
            address.getStyleClass().add("press-address");
            bubble.getStyleClass().add("press-bubble");
            bubble.setPadding(new Insets(9, 12, 9, 12));
            bubble.setMinWidth(0);
            bubble.prefWidthProperty().bind(Bindings.max(100, widthProperty().subtract(44).multiply(0.8)));
            bubble.maxWidthProperty().bind(bubble.prefWidthProperty());
            HBox.setMargin(tail, new Insets(12, 0, 0, 0));
            row.prefWidthProperty().bind(Bindings.max(0, widthProperty().subtract(20)));
            row.setMinWidth(0);
            selectedProperty().addListener((observable, old, selected) -> paint());
            addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
                if (!isEmpty()) {
                    pause.run();
                    messages.getSelectionModel().select(getIndex());
                }
            });
        }

        @Override protected void updateItem(MoveNotes.Press message, boolean empty) {
            super.updateItem(message, empty);
            setText(null);
            setGraphic(empty || message == null ? null : row);
            if (empty || message == null) {
                setAccessibleText(null);
                return;
            }
            boolean right = onRight(message);
            row.setAlignment(right ? Pos.TOP_RIGHT : Pos.TOP_LEFT);
            row.getChildren().setAll(right ? List.of(bubble, tail) : List.of(tail, bubble));
            tail.getPoints().setAll(right ? List.of(0d, 0d, 10d, 0d, 0d, 12d)
                    : List.of(0d, 0d, 10d, 0d, 10d, 12d));
            address.setText(address(message));
            text.setText(message.text());
            setAccessibleText(address.getText() + "\n" + message.text());
            paint();
        }

        private void paint() {
            if (getItem() == null)
                return;
            Color nation = DiplomacyMap.color(getItem().sender());
            Color pastel = nation.interpolate(Color.WHITE, 0.8);
            bubble.setBackground(new Background(new BackgroundFill(pastel, new CornerRadii(12), Insets.EMPTY)));
            bubble.setBorder(new Border(new BorderStroke(isSelected() ? Color.web("#486e98")
                    : nation.interpolate(Color.WHITE, 0.5), BorderStrokeStyle.SOLID, new CornerRadii(12),
                    new BorderWidths(isSelected() ? 2 : 1))));
            tail.setFill(pastel);
        }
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