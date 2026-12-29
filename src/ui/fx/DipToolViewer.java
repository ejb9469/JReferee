package ui.fx;

import domain.Nation;
import domain.OrderType;
import domain.Province;
import domain.UnitType;
import game.GameMoment;
import game.record.GameHistory;
import io.catalog.CatalogSearch;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.concurrent.Task;
import javafx.collections.ListChangeListener;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.PixelFormat;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import ui.TrainingReplayLibrary;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/** Desktop history viewer with editable, adjudicated sandboxes. */
public final class DipToolViewer extends Application {

    private record ArchiveGame(ReplayArchive archive, ReplayArchive.Item item) {}
    private record ArchiveKey(Path directory, TrainingFilter filter) {}
    private record CatalogGame(Path database, String id) {
        String annotationId() { return "catalog:" + database.toAbsolutePath().normalize().toUri() + "#" + id; }
    }

    private record TrainingFilter(Integer round, Long seed) {
        static TrainingFilter parse(String roundText, String seedText) {
            try {
                Integer round = roundText.isBlank() ? null : Integer.valueOf(roundText.strip());
                Long seed = seedText.isBlank() ? null : Long.valueOf(seedText.strip());
                if (round != null && (round < 1 || round > 1000))
                    throw new IllegalArgumentException("Round must be 1..1000.");
                if (seed != null && seed < 0)
                    throw new IllegalArgumentException("Seed must be nonnegative.");
                return new TrainingFilter(round, seed);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("Enter a whole-number round and a seed up to "
                        + Long.MAX_VALUE + ", or leave the fields empty.", exception);
            }
        }
    }

    private sealed interface Entry permits RootEntry, ArchiveEntry, PendingGameEntry, GameEntry, PhaseEntry {
        String label();
    }
    private record RootEntry(String label) implements Entry {
        @Override public String toString() { return label; }
    }
    private static final class ArchiveEntry implements Entry {
        final ArchiveKey key;
        final String label;
        String selectedSource;

        ArchiveEntry(ArchiveKey key, String label) {
            this.key = key;
            this.label = label;
        }
        @Override public String label() { return label; }
        @Override public String toString() { return label; }
    }
    private record PendingGameEntry(ArchiveGame source) implements Entry {
        @Override public String label() { return source.item().title(); }
        @Override public String toString() { return label(); }
    }
    private record GameEntry(GameDocument document) implements Entry {
        @Override public String label() {
            return document.title() + (document instanceof EditableGameDocument
                    ? (document.dirty() ? " *" : "")
                    + (document.branchOrigin().isPresent() ? " [branch]" : " [sandbox]") : "");
        }
        @Override public String toString() { return label(); }
    }
    private record PhaseEntry(GameDocument document, int index, String label) implements Entry {
        PhaseEntry(GameDocument document, int index) {
            this(document, index, turnLabel(document.history().positions().get(index)));
        }
        @Override public String toString() { return label(); }
    }
    private final ViewerSession session = new ViewerSession();
    private final TreeItem<Entry> rootItem = new TreeItem<>(new RootEntry("JReferee"));
    private final TreeView<Entry> tree = new TreeView<>(rootItem);
    private final TableView<GameHistory.Submission> orders = new TableView<>();
    private final DiplomacyText positionText = new DiplomacyText();
    private final DiplomacyText orderText = new DiplomacyText();
    private final DiplomacyText inspector = new DiplomacyText();
    private final Label status = new Label();
    private final Label unavailable = new Label();
    private final Button first = button("|<", () -> go(0));
    private final Button previous = button("<", () -> go(currentIndex() - 1));
    private final Button next = button(">", () -> go(currentIndex() + 1));
    private final Button last = button(">|", () -> go(turnCount() - 1));
    private final Button play = button("Play", this::togglePlayback);
    private final Button open = button("Open archive...", this::chooseArchive);
    private final Button openDatabase = button("Open DB...", this::chooseDatabase);
    private final MenuItem openMenu = new MenuItem("Open replay directory...");
    private final MenuItem databaseMenu = new MenuItem("Open SQLite catalog...");
    private final MenuItem saveBoardMenu = new MenuItem("Save board image...");
    private final BooleanProperty busy = new SimpleBooleanProperty();
    private final ObjectProperty<GameLibrary.Page> page = new SimpleObjectProperty<>();
    private final ListView<GameLibrary.GameSummary> games = new ListView<>();
    private final TextField search = new TextField();
    private final TextField participantSearch = new TextField();
    private final ComboBox<CatalogSearch.MatchMode> participantMode = new ComboBox<>();
    private final Label participantInfo = new Label();
    private final Label databaseName = new Label();
    private final Label pageLabel = new Label();
    private final SplitPane sidebar = new SplitPane();
    private final Timeline playback = new Timeline(new KeyFrame(Duration.seconds(1), event -> {
        if (currentIndex() < turnCount() - 1)
            go(currentIndex() + 1);
        if (currentIndex() == turnCount() - 1)
            pause();
    }));
    private Stage stage;
    private DiplomacyMap map;
    private MoveAnnotations annotations;
    private DocumentDialogs documentFiles;
    private TreeItem<Entry> current;
    private Province selectedProvince;
    private Task<?> loading;
    private GameLibrary library;
    private GameLibrary.Query appliedQuery = GameLibrary.Query.textOnly("");
    private VBox catalogPane;
    private GameHistory.Submission selectionAnchor;
    private boolean selectingMapOrders;
    private final BooleanProperty sandboxAvailable = new SimpleBooleanProperty();
    private final BooleanProperty sandboxEditable = new SimpleBooleanProperty();
    private final BooleanProperty canBranch = new SimpleBooleanProperty();
    private final BooleanProperty hasBranchSource = new SimpleBooleanProperty();
    private final BooleanProperty canDuplicate = new SimpleBooleanProperty();
    private final BooleanProperty gameAvailable = new SimpleBooleanProperty();
    private boolean updatingTree;
    private final CheckBox enterOrders = new CheckBox("Enter orders");
    private final Label sandboxHint = new Label();
    private HBox sandboxBar;
    private int sandboxNumber;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        try {
            map = new DiplomacyMap(this::inspect, this::selectMapOrders);
        } catch (IOException exception) {
            failure("Unable to open the map", exception);
            Platform.exit();
            return;
        }
        playback.setCycleCount(Timeline.INDEFINITE);
        documentFiles = new DocumentDialogs(() -> stage, this::pause, this::failure,
                this::documentChanged, status::setText);
        annotations = new MoveAnnotations(orders, busy, this::pause, documentFiles, this::documentChanged, symbols -> {
            map.showAnnotations(symbols, annotations.textAnnotations());
            orders.refresh();
            refreshMoveText();
            if (selectedProvince != null)
                inspect(selectedProvince);
        });
        map.setOnOrderContextMenu((submitted, event) -> {
            if (current == null || busy.get())
                return;
            pause();
            if (Collections.disjoint(orders.getSelectionModel().getSelectedItems(), submitted))
                selectMapOrders(new DiplomacyMap.OrderSelection(submitted, false, false));
            annotations.showOrderMenu(map, event.getScreenX(), event.getScreenY());
        });
        stage.setOnCloseRequest(event -> {
            if (busy.get()) {
                status.setText("Please wait for the current operation to finish before closing.");
                event.consume();
            } else if (!confirmExit())
                event.consume();
        });
        map.disableProperty().bind(busy);
        map.setOnKeyPressed(event -> {
            EditableGameDocument sandbox = editableSandbox();
            if (sandbox == null || busy.get() || !enterOrders.isSelected()
                    || event.isControlDown() || event.isMetaDown() || event.isAltDown())
                return;
            try {
                switch (event.getCode()) {
                    case S -> sandbox.mode(OrderType.SUPPORT);
                    case C -> sandbox.mode(OrderType.CONVOY);
                    case ESCAPE -> sandbox.cancel();
                    case DELETE, BACK_SPACE -> {
                        clearSandboxOrder();
                        event.consume();
                        return;
                    }
                    default -> { return; }
                }
                refreshSandboxInput();
            } catch (IllegalArgumentException exception) {
                sandboxInputError(exception);
            }
            event.consume();
        });
        busy.addListener((observable, old, value) -> refreshSandboxInput());
        open.disableProperty().bind(busy);
        openMenu.disableProperty().bind(busy);
        openDatabase.disableProperty().bind(busy);
        databaseMenu.disableProperty().bind(busy);
        saveBoardMenu.disableProperty().bind(busy.or(map.visibleProperty().not()));
        tree.disableProperty().bind(busy);
        rootItem.setExpanded(true);
        rootItem.setGraphic(new Rectangle(11, 9, Color.NAVY));
        tree.setShowRoot(true);
        tree.setId("games");
        tree.setCellFactory(view -> new TreeCell<>() {
            private final MenuItem close = new MenuItem("Close game");
            private final MenuItem branch = new MenuItem("New branch from this phase...");
            private final MenuItem source = new MenuItem("Go to source phase");
            private final Menu alternatives = new Menu("Branches from this phase");
            private final ContextMenu menu = new ContextMenu(close, new SeparatorMenuItem(),
                    branch, source, alternatives);
            private TreeItem<Entry> closing;
            {
                close.setId("game-close");
                close.disableProperty().bind(busy);
                branch.setId("game-new-branch");
                source.setId("game-branch-source");
                alternatives.setId("game-branches");
                menu.setOnShowing(event -> {
                    closing = gameItem(getTreeItem());
                    branch.setDisable(true);
                    source.setDisable(true);
                    alternatives.getItems().clear();
                    if (closing != null && closing.getValue() instanceof GameEntry game) {
                        GameDocument document = game.document();
                        int turn = getItem() instanceof PhaseEntry phase ? phase.index() : session.turn(document);
                        branch.setDisable(busy.get() || !document.canBranch(turn));
                        branch.setOnAction(action -> newBranch(document, turn));
                        source.setDisable(busy.get() || document.branchOrigin().isEmpty());
                        source.setOnAction(action -> goToBranchSource(document));
                        populateBranches(alternatives, document, turn);
                    }
                });
                close.setOnAction(event -> {
                    TreeItem<Entry> target = closing;
                    closing = null;
                    closeGame(target);
                });
                addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED, event -> {
                    if (event.getButton() == javafx.scene.input.MouseButton.SECONDARY)
                        event.consume();
                });
            }
            @Override protected void updateItem(Entry entry, boolean empty) {
                super.updateItem(entry, empty);
                setText(empty || entry == null ? null : entry.label());
                setGraphic(empty || getTreeItem() == null ? null : getTreeItem().getGraphic());
                setTooltip(!empty && entry instanceof GameEntry game
                        ? game.document().branchOrigin().map(origin -> new Tooltip(branchDescription(origin)))
                        .orElse(null) : null);
                setContextMenu(empty || gameItem(getTreeItem()) == null ? null : menu);
            }
        });
        tree.getSelectionModel().selectedItemProperty().addListener((observable, old, item) -> {
            if (item == null || updatingTree)
                return;
            if (item.getValue() instanceof PendingGameEntry) {
                loadArchiveGame(item);
            } else if (item.getValue() instanceof GameEntry game) {
                if (item.isExpanded())
                    selectGame(item);
                else
                    display(item.getChildren().get(session.turn(game.document())));
            } else if (item.getValue() instanceof PhaseEntry) {
                display(item);
            }
        });

        orders.setId("orders");
        orders.setFixedCellSize(28);
        orders.setStyle("-fx-selection-bar: #dce8f8; -fx-selection-bar-non-focused: #edf2f7;");
        TableColumn<GameHistory.Submission, String> power = new TableColumn<>("Power");
        power.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(DiplomacyText.countryName(cell.getValue().owner())));
        power.setCellFactory(column -> DiplomacyText.cell(value -> new DiplomacyText.Content().text(value)));
        power.setPrefWidth(120);
        TableColumn<GameHistory.Submission, String> mark = new TableColumn<>("Symbol");
        mark.setCellValueFactory(cell -> {
            MoveNotes.Symbol symbol = annotations.symbol(cell.getValue());
            return new ReadOnlyStringWrapper(symbol == null ? "" : symbol.text());
        });
        mark.setPrefWidth(70);
        mark.setSortable(false);
        mark.setCellFactory(column -> DiplomacyText.cell(value -> value.isEmpty()
                ? new DiplomacyText.Content() : new DiplomacyText.Content().symbol(MoveNotes.Symbol.parse(value))));
        TableColumn<GameHistory.Submission, String> order = new TableColumn<>("Submitted order");
        order.setCellValueFactory(cell -> new ReadOnlyStringWrapper(submissionText(cell.getValue())));
        order.setCellFactory(column -> DiplomacyText.cell(value -> new DiplomacyText.Content().text(value)));
        order.setPrefWidth(600);
        orders.getColumns().add(power);
        orders.getColumns().add(mark);
        orders.getColumns().add(order);
        orders.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        orders.getSelectionModel().selectedItemProperty().addListener((observable, old, item) -> {
            if (!selectingMapOrders)
                selectionAnchor = item;
            if (item != null && item.origin() != null)
                map.select(item.origin());
        });
        orders.getSelectionModel().getSelectedItems().addListener(
                (ListChangeListener<GameHistory.Submission>) change ->
                        map.showOrderSelection(orders.getSelectionModel().getSelectedItems()));

        Slider zoom = new Slider(1, 3, 1);
        zoom.setPrefWidth(100);
        zoom.setAccessibleText("Map zoom");
        ScrollPane scroll = new ScrollPane(map);
        scroll.setPannable(true);
        map.prefWidthProperty().bind(Bindings.createDoubleBinding(
                () -> Math.max(1, scroll.getViewportBounds().getWidth()) * zoom.getValue(),
                scroll.viewportBoundsProperty(), zoom.valueProperty()));
        map.prefHeightProperty().bind(Bindings.createDoubleBinding(
                () -> Math.max(1, scroll.getViewportBounds().getHeight()) * zoom.getValue(),
                scroll.viewportBoundsProperty(), zoom.valueProperty()));

        CheckBox arrows = new CheckBox("Order arrows");
        arrows.setSelected(true);
        arrows.setTooltip(new Tooltip("Submitted moves, retreats, supports and convoys; "
                + "build and disband markers. Order graphics do not imply success."));
        arrows.selectedProperty().addListener((observable, old, value) -> map.showArrows(value));
        CheckBox labels = new CheckBox("Labels");
        labels.setSelected(true);
        labels.selectedProperty().addListener((observable, old, value) -> map.showLabels(value));
        first.setId("first");
        previous.setId("previous");
        next.setId("next");
        last.setId("last");
        play.setId("play");
        first.setAccessibleText("First position");
        previous.setAccessibleText("Previous position");
        next.setAccessibleText("Next position");
        last.setAccessibleText("Last position");
        Button newSandbox = button("New", this::addInitialPosition);
        newSandbox.setId("new-sandbox");
        newSandbox.disableProperty().bind(busy);
        ToolBar tools = new ToolBar(newSandbox, openDatabase, open,
                new Separator(), first, previous, next, last, play,
                new Separator(), arrows, labels, new Separator(), new Label("Zoom"), zoom,
                button("Fit", () -> zoom.setValue(1)));

        openMenu.setOnAction(event -> chooseArchive());
        openMenu.setAccelerator(new KeyCodeCombination(KeyCode.O, KeyCombination.SHORTCUT_DOWN));
        databaseMenu.setOnAction(event -> chooseDatabase());
        saveBoardMenu.setId("save-board-image");
        saveBoardMenu.setOnAction(event -> saveBoardImage());
        saveBoardMenu.setAccelerator(new KeyCodeCombination(
                KeyCode.S, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN));
        MenuItem initial = new MenuItem("New blank sandbox (1901)");
        initial.setOnAction(event -> addInitialPosition());
        initial.disableProperty().bind(busy);
        MenuItem duplicate = new MenuItem("Duplicate as sandbox");
        duplicate.setId("sandbox-duplicate");
        duplicate.disableProperty().bind(canDuplicate.not().or(busy));
        duplicate.setOnAction(event -> duplicateAsSandbox());
        MenuItem editFrom = new MenuItem("New branch from this phase...");
        editFrom.setId("sandbox-branch");
        editFrom.disableProperty().bind(canBranch.not().or(busy));
        editFrom.setOnAction(event -> newBranch(activeDocument(), currentIndex()));
        MenuItem sourcePhase = new MenuItem("Go to source phase");
        sourcePhase.setId("sandbox-branch-source");
        sourcePhase.disableProperty().bind(hasBranchSource.not().or(busy));
        sourcePhase.setOnAction(event -> goToBranchSource(activeDocument()));
        Menu alternatives = new Menu("Branches from this phase");
        alternatives.setId("sandbox-branches");
        alternatives.disableProperty().bind(gameAvailable.not().or(busy));
        alternatives.setOnShowing(event -> populateBranches(alternatives, activeDocument(), currentIndex()));
        MenuItem openSandbox = new MenuItem("Open sandbox...");
        openSandbox.setId("sandbox-open");
        openSandbox.disableProperty().bind(busy);
        openSandbox.setOnAction(event -> chooseSandbox());
        MenuItem saveSandbox = new MenuItem("Save sandbox...");
        saveSandbox.setId("sandbox-save");
        saveSandbox.disableProperty().bind(sandboxAvailable.not().or(busy));
        saveSandbox.setAccelerator(new KeyCodeCombination(KeyCode.S, KeyCombination.SHORTCUT_DOWN));
        saveSandbox.setOnAction(event -> documentFiles.save(activeSandbox()));
        MenuItem exportSandbox = new MenuItem("Export sandbox to database...");
        exportSandbox.setId("sandbox-export");
        exportSandbox.disableProperty().bind(sandboxAvailable.not().or(busy));
        exportSandbox.setOnAction(event -> exportSandbox());
        MenuItem exit = new MenuItem("Exit");
        exit.setId("viewer-exit");
        exit.disableProperty().bind(busy);
        exit.setOnAction(event -> stage.fireEvent(new WindowEvent(stage, WindowEvent.WINDOW_CLOSE_REQUEST)));
        Menu file = new Menu("File", null, openSandbox, saveSandbox, exportSandbox,
                new SeparatorMenuItem(), databaseMenu, openMenu, new SeparatorMenuItem(),
                saveBoardMenu, new SeparatorMenuItem(), exit);
        Menu gameMenu = new Menu("Game", null, initial, duplicate, editFrom, sourcePhase, alternatives);
        MenuItem adjudicate = new MenuItem("Adjudicate & next phase");
        adjudicate.setId("sandbox-adjudicate-menu");
        adjudicate.disableProperty().bind(sandboxEditable.not().or(busy));
        adjudicate.setOnAction(event -> adjudicateSandbox());
        gameMenu.getItems().addAll(new SeparatorMenuItem(), adjudicate);
        Menu turnMenu = new Menu("Turn");
        for (Button control : List.of(first, previous, next, last, play)) {
            MenuItem item = new MenuItem(control == play ? "Play / pause" : control.getAccessibleText());
            item.disableProperty().bind(control.disableProperty());
            item.setOnAction(event -> control.fire());
            turnMenu.getItems().add(item);
        }
        MenuItem about = new MenuItem("About");
        about.setOnAction(event -> {
            Alert alert = new Alert(Alert.AlertType.INFORMATION, "", ButtonType.OK);
            DiplomacyText.Content help = new DiplomacyText.Content().text(
                    "A JReferee / JavaFX viewer with editable sandboxes.\n\n"
                            + "Layout inspired by DipTool's game tree, map and orders.\n"
                            + "Map: JReferee's bundled jDip SVG, credited to Zach DelProposto "
                            + "and J. Fatula III; retain its GPL notice when redistributing.\n\n"
                            + "Browses JReferee SQLite catalogs without modifying them.\n");
            for (MoveNotes.Symbol symbol : MoveNotes.Symbol.values())
                help.symbol(symbol).text("  ");
            help.text("\nClear symbols removes them. Read-only text supports selection, Ctrl+A and Ctrl+C.");
            alert.getDialogPane().setContent(DiplomacyText.inline(help));
            alert.getDialogPane().setPrefWidth(640);
            alert.initOwner(stage);
            alert.setHeaderText("JReferee desktop viewer");
            alert.showAndWait();
        });

        inspector.setText("Select a province or an order.");
        tree.setMinWidth(190);
        catalogPane = catalogPane();
        sidebar.setOrientation(Orientation.VERTICAL);
        sidebar.getItems().add(tree);
        sidebar.setMinWidth(240);

        unavailable.setWrapText(true);
        unavailable.setMaxWidth(500);
        unavailable.setMouseTransparent(true);
        StackPane mapHost = new StackPane(scroll, unavailable);
        orderText.setId("order-text");
        positionText.setId("position-text");
        inspector.setId("province-text");
        VBox orderList = new VBox(5, orders, annotations.symbolButtons(), annotations.addButton());
        VBox.setVgrow(orders, Priority.ALWAYS);
        Tab annotationsTab = new Tab("My annotations", annotations);
        annotationsTab.textProperty().bind(annotations.tabTitleProperty());
        annotationsTab.disableProperty().bind(busy);
        TabPane details = new TabPane(new Tab("Orders", orderText.scrollPane()), new Tab("Order list", orderList),
                annotationsTab,
                new Tab("Position", positionText.scrollPane()),
                new Tab("Province", inspector.scrollPane()));
        details.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        SplitPane vertical = new SplitPane(mapHost, details);
        vertical.setOrientation(Orientation.VERTICAL);
        vertical.setDividerPositions(0.70);
        SplitPane horizontal = new SplitPane(sidebar, vertical);
        horizontal.setDividerPositions(0.29);

        status.setPadding(new Insets(6, 10, 6, 10));
        BorderPane window = new BorderPane(horizontal);
        enterOrders.setId("sandbox-enter-orders");
        enterOrders.setSelected(true);
        enterOrders.disableProperty().bind(busy.or(sandboxEditable.not()));
        enterOrders.selectedProperty().addListener((observable, old, value) -> {
            if (activeSandbox() != null)
                activeSandbox().cancel();
            refreshSandboxInput();
        });
        Button cancelOrder = button("Cancel order", () -> {
            activeSandbox().cancel();
            refreshSandboxInput();
        });
        Button clearOrder = button("Clear order", this::clearSandboxOrder);
        clearOrder.setId("sandbox-clear-order");
        cancelOrder.disableProperty().bind(busy.or(sandboxEditable.not()).or(enterOrders.selectedProperty().not()));
        clearOrder.disableProperty().bind(cancelOrder.disableProperty());
        sandboxHint.setId("sandbox-hint");
        sandboxHint.setWrapText(true);
        Button advance = button("Adjudicate & next phase", this::adjudicateSandbox);
        advance.setId("sandbox-adjudicate");
        advance.disableProperty().bind(adjudicate.disableProperty());
        Button branch = button("New branch...", () -> newBranch(activeDocument(), currentIndex()));
        branch.setId("sandbox-edit-phase");
        branch.disableProperty().bind(editFrom.disableProperty());
        sandboxBar = new HBox(8, enterOrders, cancelOrder, clearOrder, branch, advance, sandboxHint);
        sandboxBar.setPadding(new Insets(5, 10, 5, 10));
        sandboxBar.visibleProperty().bind(sandboxAvailable);
        sandboxBar.managedProperty().bind(sandboxBar.visibleProperty());
        HBox.setHgrow(sandboxHint, Priority.ALWAYS);
        window.setTop(new VBox(new MenuBar(file, gameMenu, turnMenu,
                new Menu("Help", null, about)), tools, sandboxBar));
        window.setBottom(status);
        window.setStyle("-fx-font-family: 'SansSerif'; -fx-font-size: 12px;"
                + " -fx-base: #d4d0c8; -fx-accent: #000080; -fx-focus-color: #000080;");
        stage.setScene(new Scene(window, 1180, 820));
        stage.setMinWidth(980);
        stage.setMinHeight(650);
        stage.setTitle("JReferee - Diplomacy viewer");
        stage.show();
        addInitialPosition();
        openArguments(getParameters().getRaw());
    }

    private VBox catalogPane() {
        databaseName.setMaxWidth(Double.MAX_VALUE);
        search.setId("catalog-search");
        search.setPromptText("Title, competition, source or ID");
        Button find = button("Search", () -> loadPage(searchQuery(), 0));
        find.setId("catalog-search-button");
        search.setOnAction(event -> find.fire());
        search.disableProperty().bind(busy);
        find.disableProperty().bind(busy);
        HBox query = new HBox(5, search, find);
        HBox.setHgrow(search, Priority.ALWAYS);

        participantSearch.setId("participant-search");
        participantSearch.setPromptText("Participants: Alice; Bob");
        participantSearch.setAccessibleText("Participant names separated by semicolons");
        participantSearch.setTooltip(new Tooltip("Whole names, case-insensitive; separate names with ;. "
                + "Combined with the title/source filter above."));
        participantSearch.disableProperty().bind(busy);
        participantSearch.setOnAction(event -> find.fire());
        participantMode.setId("participant-match");
        participantMode.getItems().setAll(CatalogSearch.MatchMode.values());
        participantMode.setValue(CatalogSearch.MatchMode.ALL);
        participantMode.setAccessibleText("Match all or any participant names");
        participantMode.setTooltip(new Tooltip("ALL: every named participant. ANY: at least one."));
        participantMode.disableProperty().bind(busy);
        HBox participants = new HBox(5, participantSearch, participantMode);
        HBox.setHgrow(participantSearch, Priority.ALWAYS);
        participantSearch.setMinWidth(0);
        participantInfo.setId("participant-info");
        participantInfo.setWrapText(true);
        participantInfo.setText("Exact names; separate with ;. Only stored participant names are searchable.");
        Button clear = button("Clear filters", () -> loadPage(GameLibrary.Query.textOnly(""), 0));
        clear.setId("catalog-clear");
        clear.disableProperty().bind(busy);

        games.setId("catalog-games");
        games.setPlaceholder(new Label("No matching games."));
        games.disableProperty().bind(busy);
        games.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(GameLibrary.GameSummary game, boolean empty) {
                super.updateItem(game, empty);
                setText(empty || game == null ? null : game.displayTitle() + "\n"
                        + game.source() + " / " + game.phaseCount() + " phases"
                        + (game.competition() == null ? "" : " / " + game.competition()));
                setTooltip(empty || game == null ? null : new Tooltip(game.displayTitle()
                        + "\nCatalog ID: " + game.id() + "\nSource ID: " + game.externalKey()));
            }
        });
        games.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2 && games.getSelectionModel().getSelectedItem() != null)
                openSelectedGame();
        });
        games.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER
                    && games.getSelectionModel().getSelectedItem() != null) {
                openSelectedGame();
                event.consume();
            }
        });
        Button openGame = button("Open selected game", this::openSelectedGame);
        openGame.setId("catalog-open");
        openGame.disableProperty().bind(busy.or(games.getSelectionModel().selectedItemProperty().isNull()));
        Button back = button("<", () -> loadPage(appliedQuery, page.get().offset() - GameLibrary.PAGE_SIZE));
        Button forward = button(">", () -> loadPage(appliedQuery, page.get().offset() + GameLibrary.PAGE_SIZE));
        back.setId("catalog-previous");
        forward.setId("catalog-next");
        back.setAccessibleText("Previous page of games");
        forward.setAccessibleText("Next page of games");
        back.disableProperty().bind(Bindings.createBooleanBinding(
                () -> busy.get() || page.get() == null || !page.get().hasPrevious(), busy, page));
        forward.disableProperty().bind(Bindings.createBooleanBinding(
                () -> busy.get() || page.get() == null || !page.get().hasNext(), busy, page));
        HBox paging = new HBox(6, back, forward, pageLabel);
        VBox box = new VBox(6, databaseName, query, participants, participantInfo,
                games, paging, new HBox(6, openGame, clear));
        box.setPadding(new Insets(8));
        box.setMinHeight(280);
        VBox.setVgrow(games, Priority.ALWAYS);
        return box;
    }

    private void chooseDatabase() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Open a JReferee SQLite catalog");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("SQLite databases", "*.sqlite", "*.sqlite3", "*.db", "*.db3"),
                new FileChooser.ExtensionFilter("All files", "*.*"));
        File file = chooser.showOpenDialog(stage);
        if (file != null)
            background("Opening database " + file.getName(), () -> {
                GameLibrary candidate = new GameLibrary(file.toPath());
                return new GameLibrary.Database(candidate, candidate.page("", 0));
            }, result -> showPage(result.library(), result.page(), GameLibrary.Query.textOnly("")));
    }

    private void saveBoardImage() {
        pause();
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save board image");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG image", "*.png"));
        chooser.setInitialFileName("board-" + position().moment().year() + "-"
                + position().moment().gamePhase().name().toLowerCase(Locale.ROOT) + ".png");
        File file = chooser.showSaveDialog(stage);
        if (file == null)
            return;
        Path target = file.toPath().toAbsolutePath();
        if (!file.getName().toLowerCase(Locale.ROOT).endsWith(".png")) {
            target = target.resolveSibling(file.getName() + ".png");
            // The chooser confirmed the original name, so check the appended filename separately.
            if (Files.exists(target)) {
                Alert replace = new Alert(Alert.AlertType.CONFIRMATION,
                        "Replace " + target + "?", ButtonType.YES, ButtonType.NO);
                replace.initOwner(stage);
                replace.setHeaderText("An image with this name already exists");
                if (replace.showAndWait().orElse(ButtonType.NO) != ButtonType.YES)
                    return;
            }
        }
        try {
            var snapshot = map.snapshotBoard();
            int width = (int) snapshot.getWidth(), height = (int) snapshot.getHeight();
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
            snapshot.getPixelReader().getPixels(0, 0, width, height,
                    PixelFormat.getIntArgbInstance(), pixels, 0, width);
            Path destination = target;
            background("Saving board image", () -> {
                writeBoardImage(destination, image);
                return destination;
            }, saved -> status.setText("Saved board image: " + saved));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            failure("Unable to capture the board", exception);
        }
    }

    private static void writeBoardImage(Path target, BufferedImage image) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".jreferee-board-", ".png");
        try {
            if (!ImageIO.write(image, "png", temporary.toFile()))
                throw new IOException("No PNG image writer is available");
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private GameLibrary.Query searchQuery() {
        List<String> names = participantSearch.getText().isBlank() ? List.of()
                : Arrays.stream(participantSearch.getText().split(";", -1)).map(String::strip).toList();
        return new GameLibrary.Query(search.getText().strip(), names, participantMode.getValue());
    }

    private void loadPage(GameLibrary.Query query, long offset) {
        GameLibrary currentLibrary = Objects.requireNonNull(library);
        background("Searching " + currentLibrary.path().getFileName(),
                () -> currentLibrary.page(query, offset),
                result -> showPage(currentLibrary, result, query));
    }

    private void showPage(GameLibrary library, GameLibrary.Page page, GameLibrary.Query query) {
        this.library = library;
        this.page.set(page);
        appliedQuery = query;
        search.setText(query.text());
        participantSearch.setText(String.join("; ", query.participants()));
        participantMode.setValue(query.mode());
        participantInfo.setText(query.participants().isEmpty()
                ? "Exact names; separate with ;. Only stored participant names are searchable."
                : query.mode() + " participant filter. " + page.withoutParticipantNames()
                + " game(s) matching the text filter have no stored names and were excluded.");
        games.getSelectionModel().clearSelection();
        games.getItems().setAll(page.games());
        if (!page.games().isEmpty())
            games.scrollTo(0);
        databaseName.setText(library.path().getFileName() + " (read-only)");
        databaseName.setTooltip(new Tooltip(library.path().toString()));
        pageLabel.setText(page.total() == 0 ? "0 games"
                : (page.offset() + 1) + "-" + (page.offset() + page.games().size()) + " of " + page.total());
        if (!sidebar.getItems().contains(catalogPane)) {
            sidebar.getItems().addFirst(catalogPane);
            sidebar.setDividerPositions(0.44);
        }
        status.setText("Catalog: " + library.path().getFileName()
                + "  |  " + page.total() + " matching games  |  Read-only");
    }

    private void openSelectedGame() {
        GameLibrary.GameSummary game = Objects.requireNonNull(games.getSelectionModel().getSelectedItem());
        GameLibrary currentLibrary = Objects.requireNonNull(library);
        CatalogGame key = new CatalogGame(currentLibrary.path(), game.id());
        var opened = session.findSource(key.annotationId());
        if (opened.isPresent()) {
            selectGame(documentItems(opened.get()).getFirst());
            return;
        }
        background("Opening " + game.displayTitle(), () -> currentLibrary.load(game.id()),
                loaded -> addHistory(loaded.title(), loaded.history(), key.annotationId()));
    }

    private void selectGame(TreeItem<Entry> game) {
        pause();
        for (var parent = game.getParent(); parent != null; parent = parent.getParent())
            parent.setExpanded(true);
        game.setExpanded(true);
        TreeItem<Entry> target = switch (game.getValue()) {
            case GameEntry entry -> game.getChildren().get(session.turn(entry.document()));
            case ArchiveEntry archive -> game.getChildren().stream()
                    .filter(child -> Objects.equals(sourceId(child.getValue()), archive.selectedSource))
                    .findFirst().orElse(game.getChildren().getFirst());
            default -> throw new IllegalArgumentException("Select a loaded game or archive.");
        };
        if (tree.getSelectionModel().getSelectedItem() == target && target.getValue() instanceof PhaseEntry)
            display(target);
        else
            tree.getSelectionModel().select(target);
    }

    private static TreeItem<Entry> gameItem(TreeItem<Entry> item) {
        if (item == null || item.getValue() == null)
            return null;
        if (item.getValue() instanceof PhaseEntry)
            return item.getParent();
        return item.getValue() instanceof GameEntry || item.getValue() instanceof PendingGameEntry ? item : null;
    }

    private void closeGame(TreeItem<Entry> game) {
        if (game == null || game.getParent() == null || busy.get())
            return;
        pause();
        GameDocument document = game.getValue() instanceof GameEntry entry ? entry.document() : null;
        boolean lastView = document != null && documentItems(document).size() == 1;
        if (lastView && !documentFiles.confirmClose(List.of(document), false))
            return;
        boolean displayed = current != null && current.getParent() == game;
        TreeItem<Entry> selection = tree.getSelectionModel().getSelectedItem();
        TreeItem<Entry> parent = game.getParent();
        updatingTree = true;
        try {
            if (displayed)
                current = null;
            if (document instanceof EditableGameDocument editable)
                editable.cancel();
            releaseBranches(game.getChildren());
            parent.getChildren().remove(game);
            if (parent.getValue() instanceof ArchiveEntry archive
                    && Objects.equals(archive.selectedSource, sourceId(game.getValue())))
                archive.selectedSource = null;
            if (lastView)
                session.close(document);
            if (parent.getValue() instanceof ArchiveEntry && parent.getChildren().isEmpty()) {
                rootItem.getChildren().remove(parent);
            }
            placeBranches();
            if (displayed) {
                clearDisplay();
                TreeItem<Entry> replacement = loadedGame(rootItem);
                if (replacement != null) {
                    GameDocument nextDocument = ((GameEntry) replacement.getValue()).document();
                    TreeItem<Entry> phase = replacement.getChildren().get(session.turn(nextDocument));
                    tree.getSelectionModel().select(replacement.isExpanded() ? phase : replacement);
                    display(phase);
                } else {
                    tree.getSelectionModel().clearSelection();
                }
            } else if (selection != null && (selection == rootItem || selection.getParent() != null)) {
                tree.getSelectionModel().select(selection);
            }
        } finally {
            updatingTree = false;
        }
    }

    private static TreeItem<Entry> loadedGame(TreeItem<Entry> parent) {
        for (var item : parent.getChildren()) {
            if (item.getValue() instanceof GameEntry)
                return item;
            TreeItem<Entry> nested = loadedGame(item);
            if (nested != null)
                return nested;
        }
        return null;
    }

    private void clearDisplay() {
        current = null;
        session.clearSelection();
        gameAvailable.set(false);
        selectedProvince = null;
        selectionAnchor = null;
        orders.getSelectionModel().clearSelection();
        orders.getItems().clear();
        orders.setPlaceholder(new Label("No game open."));
        annotations.clear();
        map.clear();
        orderText.setText("");
        positionText.setText("");
        inspector.setText("Open a game or create a sandbox.");
        unavailable.setText("No game open\nOpen a database game, archive or sandbox, or choose New.");
        unavailable.setVisible(true);
        for (Button button : List.of(first, previous, next, last, play))
            button.setDisable(true);
        refreshSandboxInput();
        status.setText("No game open.");
        stage.setTitle("JReferee - Diplomacy viewer");
    }

    /** Adds an imported or locally recorded history; call on the FX application thread. */
    public void addHistory(String title, GameHistory history) {
        addHistory(title, history, "recorded:" + title);
    }

    private void addHistory(String title, GameHistory history, String annotationId) {
        if (!Platform.isFxApplicationThread())
            throw new IllegalStateException("addHistory must run on the JavaFX application thread");
        GameDocument document = session.open(new RecordedGameDocument(title, history, annotationId));
        var existing = documentItems(document);
        if (!existing.isEmpty()) {
            selectGame(existing.getFirst());
            return;
        }
        pause();
        TreeItem<Entry> game = new TreeItem<>(new GameEntry(document),
                new Rectangle(11, 9, Color.DARKGREEN));
        populatePhases(game, document);
        rootItem.getChildren().add(game);
        placeBranches();
        game.setExpanded(true);
        tree.getSelectionModel().select(game.getChildren().getFirst());
    }

    private List<TreeItem<Entry>> documentItems(GameDocument document) {
        List<TreeItem<Entry>> result = new ArrayList<>();
        collectDocumentItems(rootItem, document, result);
        return result;
    }

    private static void collectDocumentItems(TreeItem<Entry> parent, GameDocument document,
                                             List<TreeItem<Entry>> result) {
        for (var item : parent.getChildren()) {
            if (item.getValue() instanceof GameEntry game && game.document() == document)
                result.add(item);
            collectDocumentItems(item, document, result);
        }
    }

    private void releaseBranches(Collection<TreeItem<Entry>> phases) {
        for (var phase : phases) {
            var branches = List.copyOf(phase.getChildren());
            phase.getChildren().clear();
            rootItem.getChildren().addAll(branches);
        }
    }

    /** Reuses game and phase nodes so moving a branch preserves its open state. */
    private void placeBranches() {
        boolean updating = updatingTree;
        TreeItem<Entry> selection = tree.getSelectionModel().getSelectedItem();
        updatingTree = true;
        try {
            for (GameDocument document : session.documents()) {
                if (document.branchOrigin().isEmpty())
                    continue;
                var items = documentItems(document);
                if (items.isEmpty())
                    continue;
                TreeItem<Entry> parent = session.branchSource(document)
                        .map(this::documentItems).filter(sources -> !sources.isEmpty())
                        .map(sources -> sources.getFirst().getChildren()
                                .get(document.branchOrigin().orElseThrow().turn()))
                        .orElse(rootItem);
                for (var item : items) {
                    if (item.getParent() == parent)
                        continue;
                    for (var ancestor = parent; ancestor != null; ancestor = ancestor.getParent())
                        if (ancestor == item)
                            throw new IllegalArgumentException("A branch cannot contain its own source game.");
                    if (item.getParent() != null)
                        item.getParent().getChildren().remove(item);
                    parent.getChildren().add(item);
                }
            }
            if (selection != null && (selection == rootItem || selection.getParent() != null))
                tree.getSelectionModel().select(selection);
        } finally {
            updatingTree = updating;
        }
    }

    private void populatePhases(TreeItem<Entry> game, GameDocument document) {
        List<TreeItem<Entry>> phases = new ArrayList<>();
        for (int index = 0; index < document.history().positions().size(); index++)
            phases.add(new TreeItem<>(new PhaseEntry(document, index), new Rectangle(11, 9, Color.ROYALBLUE)));
        game.getChildren().setAll(phases);
    }

    private static String sourceId(Entry entry) {
        return switch (entry) {
            case GameEntry game -> game.document().annotations().gameId();
            case PendingGameEntry game -> "archive:"
                    + game.source().item().directory().toAbsolutePath().normalize().toUri();
            default -> throw new IllegalArgumentException("Entry is not a game.");
        };
    }

    private void chooseArchive() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Select a campaign, completed TRAIN/VALIDATION cache, self-play game or match");
        File directory = chooser.showDialog(stage);
        if (directory == null)
            return;
        Dialog<TrainingFilter> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("Open replay directory");
        dialog.setHeaderText(directory.getAbsolutePath());
        TextField round = new TextField();
        TextField seed = new TextField();
        round.setPromptText("All published rounds");
        seed.setPromptText("All published seeds");
        Label help = new Label("Optional TRAIN/VALIDATION filters. Leave both empty for self-play games and matches.");
        help.setWrapText(true);
        Label error = new Label();
        error.setWrapText(true);
        error.setStyle("-fx-text-fill: #a00000;");
        GridPane fields = new GridPane();
        fields.setHgap(10);
        fields.setVgap(8);
        fields.addRow(0, new Label("Round"), round);
        fields.addRow(1, new Label("Seed"), seed);
        VBox content = new VBox(10, help, fields, error);
        content.setPrefWidth(440);
        dialog.getDialogPane().setContent(content);
        ButtonType accept = new ButtonType("Open", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(accept, ButtonType.CANCEL);
        dialog.getDialogPane().lookupButton(accept).addEventFilter(ActionEvent.ACTION, event -> {
            try {
                TrainingFilter.parse(round.getText(), seed.getText());
            } catch (IllegalArgumentException exception) {
                error.setText(exception.getMessage());
                event.consume();
            }
        });
        dialog.setResultConverter(button -> button == accept
                ? TrainingFilter.parse(round.getText(), seed.getText()) : null);
        dialog.showAndWait().ifPresent(filter -> openArchive(directory.toPath(), filter));
    }

    private void openArchive(Path directory, TrainingFilter filter) {
        background("Opening replay directory " + directory.getFileName(),
                () -> new ReplayArchive(directory, System.out::println, filter.round(), filter.seed()), archive -> {
                    ArchiveKey key = new ArchiveKey(archive.root(), filter);
                    TreeItem<Entry> existing = rootItem.getChildren().stream()
                            .filter(child -> child.getValue() instanceof ArchiveEntry entry && entry.key.equals(key))
                            .findFirst().orElse(null);
                    if (existing != null) {
                        for (var item : archive.items()) {
                            var entry = new PendingGameEntry(new ArchiveGame(archive, item));
                            if (existing.getChildren().stream().noneMatch(child ->
                                    sourceId(child.getValue()).equals(sourceId(entry))))
                                existing.getChildren().add(new TreeItem<>(
                                        entry, new Rectangle(11, 9, Color.DARKGREEN)));
                        }
                        if (!existing.getChildren().isEmpty())
                            selectGame(existing);
                        status.setText("This archive is already open; its games and annotations were retained.");
                        return;
                    }
                    TreeItem<Entry> collection = new TreeItem<>(
                            new ArchiveEntry(key, archive.root().getFileName() + " [archive]"),
                            new Rectangle(11, 9, Color.DARKGOLDENROD));
                    for (var item : archive.items())
                        collection.getChildren().add(new TreeItem<>(
                                new PendingGameEntry(new ArchiveGame(archive, item)),
                                new Rectangle(11, 9, Color.DARKGREEN)));
                    rootItem.getChildren().add(collection);
                    collection.setExpanded(true);
                    status.setText(archive.description());
                    if (!collection.getChildren().isEmpty())
                        selectGame(collection);
                });
    }

    private void loadArchiveGame(TreeItem<Entry> item) {
        ArchiveGame source = ((PendingGameEntry) item.getValue()).source();
        background("Loading " + item.getValue().label(), () -> source.archive().load(source.item()), history -> {
            GameDocument document = session.open(new RecordedGameDocument(
                    item.getValue().label(), history, sourceId(item.getValue())));
            item.setValue(new GameEntry(document));
            populatePhases(item, document);
            placeBranches();
            item.setExpanded(true);
            tree.getSelectionModel().select(item.getChildren().get(session.turn(document)));
        });
    }

    private void addInitialPosition() {
        addSandbox(Sandbox.createBlank("Sandbox " + (++sandboxNumber)));
    }

    private GameDocument activeDocument() {
        return session.selected().orElse(null);
    }

    private EditableGameDocument activeSandbox() {
        return activeDocument() instanceof EditableGameDocument editable ? editable : null;
    }

    private EditableGameDocument editableSandbox() {
        EditableGameDocument sandbox = activeSandbox();
        return sandbox != null && sandbox.canEdit(currentIndex()) ? sandbox : null;
    }

    private void duplicateAsSandbox() {
        if (!canDuplicate.get() || busy.get())
            return;
        pause();
        String title = current.getParent().getValue().label();
        title = title.substring(0, Math.min(title.length(), 180)) + " (copy)";
        int turn = currentIndex();
        try {
            Sandbox copy = Sandbox.duplicate(title, activeDocument().history(), annotations.content());
            addSandbox(copy);
            go(turn);
            status.setText("Copied the complete game and annotations. Choose New branch from this phase to start editing.");
        } catch (IllegalArgumentException exception) {
            failure("Unable to duplicate game", exception);
        }
    }

    private void newBranch(GameDocument source, int turn) {
        if (source == null || !source.canBranch(turn) || busy.get())
            return;
        pause();
        String base = source.title().substring(0, Math.min(source.title().length(), 160));
        TextInputDialog dialog = new TextInputDialog(base + " - alternative");
        dialog.initOwner(stage);
        dialog.setTitle("New sandbox branch");
        dialog.setHeaderText("Branch from " + turnLabel(source.history().positions().get(turn))
                + "\nThe source game and all its later phases will be preserved."
                + (source.history().positions().get(turn).ordersKnown() ? ""
                : "\nSubmitted orders are unavailable; the branch will start with an empty order list."));
        dialog.setContentText("Branch name (1-200 characters):");
        dialog.getDialogPane().lookupButton(ButtonType.OK).disableProperty().bind(
                Bindings.createBooleanBinding(() -> dialog.getEditor().getText().isBlank()
                                || dialog.getEditor().getText().strip().length() > 200,
                        dialog.getEditor().textProperty()));
        dialog.showAndWait().ifPresent(name -> background("Preparing branch",
                () -> source.branch(name, turn), this::addSandboxDocument));
    }

    private void populateBranches(Menu menu, GameDocument source, int turn) {
        menu.getItems().clear();
        for (GameDocument branch : session.branchesFrom(source, turn)) {
            MenuItem item = new MenuItem(branch.title());
            item.setOnAction(event -> selectDocumentPhase(branch, branch.branchOrigin().orElseThrow().turn()));
            menu.getItems().add(item);
        }
        if (menu.getItems().isEmpty()) {
            MenuItem empty = new MenuItem("No open branches from this phase");
            empty.setDisable(true);
            menu.getItems().add(empty);
        }
    }

    private void goToBranchSource(GameDocument branch) {
        var source = session.branchSource(branch);
        if (source.isPresent())
            selectDocumentPhase(source.get(), branch.branchOrigin().orElseThrow().turn());
        else
            failure("Source phase is unavailable", new IllegalArgumentException(
                    "Open the original game or sandbox to follow this link. "
                            + "Its history through the source phase must match the saved branch origin."));
    }

    private void selectDocumentPhase(GameDocument document, int turn) {
        pause();
        TreeItem<Entry> game = documentItems(document).getFirst();
        for (var item = game; item != null; item = item.getParent())
            item.setExpanded(true);
        TreeItem<Entry> phase = game.getChildren().get(turn);
        if (tree.getSelectionModel().getSelectedItem() == phase)
            display(phase);
        else
            tree.getSelectionModel().select(phase);
    }

    private static String branchDescription(BranchOrigin origin) {
        return "Branch from " + origin.title() + " / " + turnLabel(origin.moment())
                + " (phase " + (origin.turn() + 1) + ")";
    }

    public void addSandbox(Sandbox sandbox) {
        addSandboxDocument(new SandboxDocument(sandbox));
    }

    private void addSandboxDocument(EditableGameDocument sandbox) {
        if (!Platform.isFxApplicationThread())
            throw new IllegalStateException("addSandbox must run on the FX application thread");
        GameDocument document = session.open(sandbox);
        var existing = documentItems(document);
        if (!existing.isEmpty()) {
            selectDocumentPhase(document, document.history().positions().size() - 1);
            status.setText("This sandbox is already open; its current edits were retained.");
            return;
        }
        pause();
        TreeItem<Entry> game = new TreeItem<>(new GameEntry(document),
                new Rectangle(11, 9, Color.DARKORANGE));
        populatePhases(game, document);
        rootItem.getChildren().add(game);
        placeBranches();
        enterOrders.setSelected(true);
        selectDocumentPhase(document, document.history().positions().size() - 1);
    }

    private void documentChanged(GameDocument document) {
        tree.refresh();
        annotations.documentSaved(document);
        if (activeDocument() == document) {
            stage.setTitle("JReferee - " + new GameEntry(document).label() + "  /  " + turnLabel(position()));
            refreshMoveText();
        }
    }

    private void refreshSandboxInput() {
        EditableGameDocument sandbox = activeSandbox();
        sandboxAvailable.set(sandbox != null);
        sandboxEditable.set(editableSandbox() != null);
        canDuplicate.set(current != null && sandbox == null);
        canBranch.set(activeDocument() != null && activeDocument().canBranch(currentIndex()));
        hasBranchSource.set(activeDocument() != null && activeDocument().branchOrigin().isPresent());
        boolean editing = sandboxEditable.get() && enterOrders.isSelected() && !busy.get();
        map.setOrderInput(editing ? this::inputSandboxOrder : null);
        map.showInputSelection(editing ? sandbox.origin() : null);
        sandboxHint.setStyle("");
        sandboxHint.setText(sandbox == null ? "" : !sandboxEditable.get()
                ? sandbox.editable()
                ? "Recorded phase. Create a new branch, or use Last (>|) to return to the current phase."
                : sandbox.prompt()
                : editing ? sandbox.prompt()
                : "Order entry is off. Select units or order rows to attach annotations.");
    }

    private void sandboxInputError(IllegalArgumentException exception) {
        sandboxHint.setStyle("-fx-text-fill: #a00000;");
        sandboxHint.setText(exception.getMessage() + " " + activeSandbox().prompt());
        map.showInputSelection(activeSandbox().origin());
    }

    private void inputSandboxOrder(DiplomacyMap.OrderInput input) {
        Province clicked = input.province();
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox == null || busy.get() || !enterOrders.isSelected())
            return;
        try {
            if (sandbox.origin() == null && sandbox.isRetreat() && input.unit() && !input.dislodged())
                throw new IllegalArgumentException("Select the smaller, dislodged unit to enter a retreat.");
            if (sandbox.origin() == null && sandbox.isAdjustment() && sandbox.unitAt(clicked) == null) {
                chooseSandboxBuild(sandbox, clicked);
                return;
            }
            var destinations = sandbox.destinations(clicked);
            Province destination = destinations.getFirst();
            if (destinations.size() > 1) {
                ChoiceDialog<Province> dialog = new ChoiceDialog<>(destination, destinations);
                dialog.initOwner(stage);
                dialog.setHeaderText("Choose the fleet's destination coast");
                var chosen = dialog.showAndWait();
                if (chosen.isEmpty())
                    return;
                destination = chosen.get();
            }
            if (sandbox.click(destination))
                sandboxChanged(sandbox);
            refreshSandboxInput();
        } catch (IllegalArgumentException exception) {
            sandboxInputError(exception);
        }
    }

    private void clearSandboxOrder() {
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox != null)
            clearSandboxOrder(sandbox.origin() == null ? orders.getSelectionModel().getSelectedItem()
                    : sandbox.orderAt(sandbox.origin()));
    }

    private void clearSandboxOrder(Province province) {
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox != null)
            clearSandboxOrder(sandbox.orderAt(province));
    }

    private void clearSandboxOrder(GameHistory.Submission order) {
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox == null || busy.get() || !enterOrders.isSelected())
            return;
        if (order != null && (annotations.symbol(order) != null
                || annotations.textAnnotations().containsKey(MoveNotes.key(order)))) {
            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    "Clearing this order also removes its chess symbol and detaches its text annotations.",
                    ButtonType.OK, ButtonType.CANCEL);
            confirm.initOwner(stage);
            confirm.setHeaderText("Clear annotated order?");
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK)
                return;
        }
        try {
            sandbox.removeOrder(order);
            sandboxChanged(sandbox);
            refreshSandboxInput();
        } catch (IllegalArgumentException exception) {
            sandboxInputError(exception);
        }
    }

    private void sandboxChanged(EditableGameDocument sandbox) {
        TreeItem<Entry> game = current.getParent();
        int count = sandbox.history().positions().size();
        updatingTree = true;
        try {
            if (game.getChildren().size() > count) {
                releaseBranches(game.getChildren().subList(count, game.getChildren().size()));
                game.getChildren().remove(count, game.getChildren().size());
            }
            for (int index = 0; index < count; index++) {
                var entry = new PhaseEntry(sandbox, index);
                if (index < game.getChildren().size())
                    game.getChildren().get(index).setValue(entry);
                else
                    game.getChildren().add(new TreeItem<>(entry, new Rectangle(11, 9, Color.ROYALBLUE)));
            }
            placeBranches();
        } finally {
            updatingTree = false;
        }
        tree.refresh();
        var latest = game.getChildren().getLast();
        if (tree.getSelectionModel().getSelectedItem() == latest)
            display(latest);
        else
            tree.getSelectionModel().select(latest);
        map.requestFocus();
    }

    private void chooseSandboxBuild(EditableGameDocument sandbox, Province province) {
        var options = sandbox.buildOptions(province);
        var labels = new ArrayList<>(options.stream().map(DiplomacyText::orderText).toList());
        String clear = "Clear existing build";
        if (sandbox.orderAt(province) != null)
            labels.add(clear);
        ChoiceDialog<String> dialog = new ChoiceDialog<>(labels.getFirst(), labels);
        dialog.initOwner(stage);
        dialog.setHeaderText("Choose a build at " + Province.canonical(province).fullName);
        dialog.showAndWait().ifPresent(choice -> {
            if (choice.equals(clear))
                clearSandboxOrder(province);
            else if (sandbox.submit(options.get(labels.indexOf(choice))))
                sandboxChanged(sandbox);
        });
        refreshSandboxInput();
    }

    private void adjudicateSandbox() {
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox == null || busy.get())
            return;
        pause();
        try {
            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    sandbox.adjudicationSummary() + "\n\nThe resolved phase will remain available for review.",
                    ButtonType.OK, ButtonType.CANCEL);
            confirm.initOwner(stage);
            confirm.setHeaderText("Adjudicate " + turnLabel(sandbox.position()) + "?");
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK)
                return;
            background("Adjudicating orders", () -> {
                sandbox.adjudicate();
                return sandbox;
            }, this::sandboxChanged);
        } catch (IllegalArgumentException exception) {
            failure("Unable to adjudicate sandbox", exception);
        }
    }

    private void chooseSandbox() {
        FileChooser chooser = sandboxChooser("Open editable sandbox");
        File file = chooser.showOpenDialog(stage);
        if (file == null)
            return;
        background("Opening sandbox", () -> Sandbox.read(file.toPath()), this::addSandbox);
    }

    private static FileChooser sandboxChooser(String title) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "Editable JReferee sandbox", "*.sandbox.json"));
        return chooser;
    }

    private void exportSandbox() {
        EditableGameDocument sandbox = activeSandbox();
        ButtonType create = new ButtonType("New database");
        ButtonType append = new ButtonType("Existing database");
        Alert choice = new Alert(Alert.AlertType.CONFIRMATION,
                "Export a separate read-only snapshot. Existing games are preserved; annotations are saved separately.",
                create, append, ButtonType.CANCEL);
        choice.initOwner(stage);
        choice.setHeaderText("Export sandbox to a JReferee catalog");
        ButtonType action = choice.showAndWait().orElse(ButtonType.CANCEL);
        if (action != create && action != append)
            return;
        FileChooser chooser = new FileChooser();
        chooser.setTitle(action == create ? "Create export database" : "Append to existing catalog");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "SQLite catalog", "*.sqlite", "*.sqlite3", "*.db", "*.db3"));
        if (action == create)
            chooser.setInitialFileName("sandboxes.sqlite");
        File file = action == create ? chooser.showSaveDialog(stage) : chooser.showOpenDialog(stage);
        if (file == null)
            return;
        Path path = file.toPath().toAbsolutePath();
        if (action == create && Files.exists(path)) {
            failure("Choose a new database filename",
                    new IllegalArgumentException("Use Existing database to append; this file was not changed."));
            return;
        }
        background("Exporting sandbox", () -> {
            String id = sandbox.export(path);
            GameLibrary exported = new GameLibrary(path);
            return Map.entry(new CatalogGame(exported.path(), id), exported.load(id));
        }, loaded -> {
            addHistory(loaded.getValue().title(), loaded.getValue().history(), loaded.getKey().annotationId());
            status.setText("Exported read-only snapshot to " + path + ". The editable sandbox remains in the game tree.");
        });
    }

    private boolean confirmExit() {
        return documentFiles.confirmClose(session.documents(), true);
    }

    private void display(TreeItem<Entry> item) {
        if (current != null && current.getParent() != item.getParent())
            pause();
        if (activeSandbox() != null)
            activeSandbox().cancel();
        PhaseEntry phase = (PhaseEntry) item.getValue();
        session.select(phase.document(), phase.index());
        current = item;
        gameAvailable.set(true);
        if (item.getParent().getParent().getValue() instanceof ArchiveEntry archive)
            archive.selectedSource = phase.document().annotations().gameId();
        GameHistory.Position position = position();
        String title = item.getParent().getValue().label() + "  /  " + turnLabel(position);
        stage.setTitle("JReferee - " + title);
        orders.getSelectionModel().clearSelection();
        orders.getItems().setAll(position.orders());
        map.show(position);
        annotations.show(phase.document(), phase.index());
        refreshSandboxInput();
        orders.setPlaceholder(new Label(position.ordersKnown()
                ? "No submitted orders." : "Orders are unavailable for this position."));
        unavailable.setText(position.board() == null ? "Board unavailable\n" + position.boardError() : "");
        unavailable.setVisible(position.board() == null);
        positionText.setText(activeDocument().branchOrigin()
                .map(origin -> branchDescription(origin) + "\n\n").orElse("") + describe(position));
        first.setDisable(currentIndex() == 0);
        previous.setDisable(currentIndex() == 0);
        next.setDisable(currentIndex() == turnCount() - 1);
        last.setDisable(currentIndex() == turnCount() - 1);
        play.setDisable(turnCount() < 2);
        updateStatus();
        if (selectedProvince != null)
            inspect(selectedProvince);
    }

    private void refreshMoveText() {
        if (current == null)
            return;
        GameHistory.Position position = position();
        DiplomacyText.Content text = new DiplomacyText.Content()
                .text(current.getParent().getValue().label() + "  /  " + turnLabel(position) + "\n\n");
        Map<GameHistory.Submission, List<GameHistory.Annotation>> results = new LinkedHashMap<>();
        List<GameHistory.Annotation> unmatched = new ArrayList<>();
        boolean showResults = !position.moment().gamePhase().isRetreat();
        for (var result : position.annotations()) {
            if (!showResults || result.retreatOrder())
                continue;
            GameHistory.Submission order = matchingOrder(position, result);
            if (order == null)
                unmatched.add(result);
            else
                results.computeIfAbsent(order, key -> new ArrayList<>()).add(result);
        }
        for (Nation nation : Nation.values()) {
            var nationOrders = position.orders().stream().filter(order -> order.owner() == nation).toList();
            for (var order : nationOrders) {
                text.text(readableOrder(order)).symbolSuffix(annotations.symbol(order)).text("\n");
                var orderResults = results.getOrDefault(order, List.of());
                for (var result : orderResults)
                    text.text("\t" + resultText(position, result).replace("\n", "\n\t") + "\n");
            }
            if (!nationOrders.isEmpty())
                text.text("\n");
        }
        if (position.orders().isEmpty())
            text.text(position.ordersKnown() ? "No submitted orders.\n" : "Submitted orders unavailable.\n");
        if (!unmatched.isEmpty()) {
            text.text("\nOther results / notes (no unique submitted order):\n");
            for (var result : unmatched)
                text.text("\t" + DiplomacyText.countryName(result.nation()) + " "
                        + Objects.toString(result.origin(), "-")
                        + ": " + resultText(position, result).replace("\n", "\n\t") + "\n");
        }
        if (showResults && position.annotations().isEmpty())
            text.text("No source outcome annotations supplied.");
        orderText.setContent(text);
    }

    private static GameHistory.Submission matchingOrder(
            GameHistory.Position position, GameHistory.Annotation result) {
        // Location-free archive notes can describe implicit actions for an entire power.
        if (result.origin() == null && result.successful() == null)
            return null;
        var candidates = position.orders().stream()
                .filter(order -> order.owner() == result.nation()
                        && (order.orderType() == OrderType.RETREAT) == result.retreatOrder()).toList();
        var matches = candidates.stream()
                .filter(order -> order.origin() == result.origin()).toList();
        if (matches.isEmpty() && result.origin() != null)
            matches = candidates.stream().filter(order -> order.origin() != null
                    && (order.origin().parent == null || result.origin().parent == null)
                    && Province.equalsIgnoreCoast(order.origin(), result.origin())).toList();
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    private static String resultText(GameHistory.Position position, GameHistory.Annotation result) {
        Boolean successful = result.successful();
        String verdict = successful == null
                ? (position.status().equals("ARCHIVED") || position.status().contains(TrainingReplayLibrary.STATUS)
                ? "NOTE" : "UNREPORTED")
                : successful ? "SUCCESS" : "FAILED";
        return verdict + " - " + Objects.toString(result.reason(), "No reason supplied")
                .replace("\r\n", "\n").replace('\r', '\n');
    }

    private void selectMapOrders(DiplomacyMap.OrderSelection request) {
        if (current == null || busy.get())
            return;
        pause();
        var model = orders.getSelectionModel();
        List<Integer> indices = new ArrayList<>();
        for (int index = 0; index < orders.getItems().size(); index++)
            if (request.orders().contains(orders.getItems().get(index)))
                indices.add(index);
        if (indices.isEmpty()) {
            if (!request.toggle() && !request.range()) {
                model.clearSelection();
                selectionAnchor = null;
            }
            return;
        }
        int target = indices.getFirst();
        int anchor = orders.getItems().indexOf(selectionAnchor);
        boolean remove = model.getSelectedIndices().containsAll(indices);
        selectingMapOrders = true;
        try {
            if (!request.toggle())
                model.clearSelection();
            if (request.range() && anchor >= 0) {
                model.selectRange(Math.min(anchor, target), Math.max(anchor, target) + 1);
            } else {
                for (int index : indices)
                    if (request.toggle() && !request.range() && remove)
                        model.clearSelection(index);
                    else
                        model.select(index);
            }
            if (!request.range() || anchor < 0)
                selectionAnchor = orders.getItems().get(target);
            orders.getFocusModel().focus(target);
            orders.scrollTo(target);
        } finally {
            selectingMapOrders = false;
        }
    }

    private void inspect(Province province) {
        selectedProvince = Province.canonical(province);
        if (current == null)
            return;
        var position = position();
        StringBuilder text = new StringBuilder(selectedProvince.fullName)
                .append(" (").append(selectedProvince).append(")\n");
        if (position.board() == null) {
            inspector.setText(text + "\nBoard unavailable: " + position.boardError());
            return;
        }
        if (selectedProvince.supplyCenter) {
            boolean known = position.reportedCenters() == null
                    || position.reportedCenters().contains(selectedProvince);
            text.append("Supply center: ").append(known
                    ? position.board().ownerOf(selectedProvince) == null ? "neutral"
                    : DiplomacyText.countryName(position.board().ownerOf(selectedProvince))
                    : "ownership unavailable").append("\n");
        }
        position.board().locations().forEach((unit, location) -> {
            if (Province.canonical(location) == selectedProvince)
                text.append(DiplomacyText.unitText(unit, location)).append("\n");
        });
        position.dislodged().forEach((unit, location) -> {
            if (Province.canonical(location) == selectedProvince)
                text.append("Dislodged: ").append(DiplomacyText.unitText(unit, location)).append("\n");
        });
        DiplomacyText.Content content = new DiplomacyText.Content().text(text.toString());
        for (var order : position.orders())
            if (order.origin() != null && Province.canonical(order.origin()) == selectedProvince)
                content.text(submissionText(order)).symbolSuffix(annotations.symbol(order)).text("\n");
        inspector.setContent(content);
        updateStatus();
    }

    private void updateStatus() {
        status.setText("Position " + (currentIndex() + 1) + " of " + turnCount()
                + "  |  " + position().status() + (activeSandbox() == null ? "  |  Read-only"
                : editableSandbox() == null ? "  |  Resolved sandbox phase" : "  |  Editable sandbox")
                + (position().dislodgementsKnown() ? "" : "  |  Dislodgement data unavailable")
                + (selectedProvince == null ? "" : "  |  " + selectedProvince.fullName));
    }

    private static String describe(GameHistory.Position position) {
        StringBuilder text = new StringBuilder(turnLabel(position))
                .append("\nStatus: ").append(position.status()).append("\n");
        if (position.board() == null)
            return text.append("Board unavailable: ").append(position.boardError()).toString();
        boolean partial = position.reportedCenters() != null && Arrays.stream(Province.values())
                .anyMatch(p -> p.parent == null && p.supplyCenter && !position.reportedCenters().contains(p));
        text.append("\nPOWER          UNITS  CENTERS\n");
        for (Nation nation : Nation.values()) {
            long units = position.board().locations().keySet().stream()
                    .filter(unit -> unit.owner() == nation).count();
            long centers = position.board().owners().values().stream().filter(owner -> owner == nation).count();
            text.append(String.format(Locale.ROOT, "%-14s %5d  %s%d%n",
                    DiplomacyText.countryName(nation), units, partial ? ">=" : "", centers));
        }
        text.append("\nA = army; F = fleet. Dashed red tokens are dislodged units.\n")
                .append("Click units to select their orders for annotations. Ctrl/Cmd-click toggles units; ")
                .append("Shift-click selects a range in the Order list. Orange outlines show selected units.\n")
                .append("Right-click a unit to toggle chess symbols or add a text note to the selected orders.\n")
                .append("Arrows show submitted orders; dashed S/C arrows mark support/convoy destinations.\n")
                .append("Pink arrows mark retreats; other arrows use their nation's color. A circled X marks a disband.\n")
                .append("Retreat orders are shown without outcome messages.\n")
                .append("Reported outcomes appear beneath their orders in Orders; an arrow does not imply success.\n");
        if (partial)
            text.append("Center ownership is partially reported; counts are lower bounds.\n");
        if (!position.dislodgementsKnown())
            text.append("Dislodgement data is unavailable from this source.\n");
        if (!position.ordersKnown())
            text.append("Submitted orders are unavailable.\n");
        if (position.terminal())
            text.append("Final recorded position.\n");
        if (position.status().equals("ARCHIVED"))
            text.append("Archive submissions and verified boards are shown. "
                    + "Implicit non-retreat actions appear under Other results / notes in Orders.\n");
        if (position.status().contains(TrainingReplayLibrary.STATUS))
            text.append("Bootstrap snapshots: provenance, manifest, request and history receipts checked.\n")
                    .append("Replay was verified during collection. The viewer does not re-adjudicate these games.\n")
                    .append("Implicit non-retreat actions appear under Other results / notes in Orders.\n");
        return text.toString();
    }

    private void openArguments(List<String> args) {
        if (args.isEmpty())
            return;
        try {
            Path path = Path.of(args.getFirst());
            String round = "", seed = "";
            Set<String> seen = new HashSet<>();
            for (int index = 1; index < args.size(); index += 2) {
                String option = args.get(index);
                if (!Set.of("--round", "--seed").contains(option)
                        || !seen.add(option) || index + 1 == args.size())
                    throw new IllegalArgumentException("Usage: DipToolViewer <directory-or-db> "
                            + "[--round number] [--seed number]");
                if (option.equals("--round"))
                    round = args.get(index + 1);
                else
                    seed = args.get(index + 1);
            }
            openPath(path, TrainingFilter.parse(round, seed));
        } catch (IllegalArgumentException exception) {
            failure("Unable to open the supplied path", exception);
        }
    }

    private void openPath(Path path, TrainingFilter filter) {
        if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sandbox.json")) {
            if (filter.round() != null || filter.seed() != null)
                throw new IllegalArgumentException("Round and seed filters apply only to training directories.");
            background("Opening sandbox", () -> Sandbox.read(path), this::addSandbox);
        } else if (Files.isDirectory(path)) {
            openArchive(path, filter);
        } else {
            if (filter.round() != null || filter.seed() != null)
                throw new IllegalArgumentException("Round and seed filters apply only to training directories.");
            background("Opening database " + path.getFileName(), () -> {
                GameLibrary candidate = new GameLibrary(path);
                return new GameLibrary.Database(candidate, candidate.page("", 0));
            }, result -> showPage(result.library(), result.page(), GameLibrary.Query.textOnly("")));
        }
    }

    private <T> void background(String message, Callable<T> action, Consumer<T> success) {
        if (busy.get())
            throw new IllegalStateException("Another file or database operation is still running");
        pause();
        busy.set(true);
        status.setText(message + "...");
        Task<T> task = new Task<>() {
            @Override protected T call() throws Exception {
                return action.call();
            }
        };
        loading = task;
        task.setOnSucceeded(event -> {
            busy.set(false);
            success.accept(task.getValue());
        });
        task.setOnFailed(event -> {
            busy.set(false);
            if (current != null)
                tree.getSelectionModel().select(current);
            status.setText(message + " failed.");
            failure(message + " failed", task.getException());
        });
        task.setOnCancelled(event -> busy.set(false));
        Thread thread = new Thread(task, "jreferee-viewer-io");
        thread.setDaemon(true);
        thread.start();
    }

    private void go(int index) {
        if (!busy.get() && current != null && index >= 0 && index < turnCount())
            tree.getSelectionModel().select(current.getParent().getChildren().get(index));
    }

    private void togglePlayback() {
        if (busy.get())
            return;
        if (playback.getStatus() == Timeline.Status.RUNNING) {
            pause();
        } else if (turnCount() > 1) {
            if (currentIndex() == turnCount() - 1)
                go(0);
            play.setText("Pause");
            playback.play();
        }
    }

    private void pause() {
        playback.stop();
        play.setText("Play");
    }

    private int currentIndex() { return activeDocument() == null ? 0 : session.turn(activeDocument()); }
    private int turnCount() { return activeDocument() == null ? 0 : activeDocument().history().positions().size(); }
    private GameHistory.Position position() {
        return Objects.requireNonNull(activeDocument(), "No game selected").history().positions().get(currentIndex());
    }

    private static String turnLabel(GameHistory.Position position) {
        return turnLabel(position.moment()) + (position.terminal() ? " [final]" : "");
    }

    private static String turnLabel(GameMoment moment) {
        String phase = switch (moment.gamePhase()) {
            case SPRING_MOVEMENT -> "Spring %d Movement";
            case SPRING_RETREAT -> "Spring %d Retreat";
            case FALL_MOVEMENT -> "Fall %d Movement";
            case FALL_RETREAT -> "Fall %d Retreat";
            case WINTER_ADJUSTMENT -> "Winter %d Adjustment";
        };
        return phase.formatted(moment.year());
    }

    private static String submissionText(GameHistory.Submission order) {
        return DiplomacyText.orderText(order);
    }

    private static String readableOrder(GameHistory.Submission order) {
        String power = DiplomacyText.countryName(order.owner());
        if (order.orderType() == OrderType.WAIVE)
            return power + ": WAIVE";
        String unit = order.unitType() == UnitType.ARMY ? "Army " : "Fleet ";
        String target = order.target() == null ? "?" : order.target().fullName;
        String auxiliary = order.auxiliaryTarget() == null ? "" : " -> " + order.auxiliaryTarget().fullName;
        return power + ": " + unit + order.origin().fullName + switch (order.orderType()) {
            case MOVE -> " -> " + target
                    + (Boolean.TRUE.equals(order.viaConvoy()) ? " VIA CONVOY" : "");
            case HOLD -> " HOLD";
            case SUPPORT -> " SUPPORT " + target + auxiliary;
            case CONVOY -> " CONVOY " + target + auxiliary;
            case RETREAT -> order.target() == null ? " DISBAND" : " RETREAT -> " + target;
            case BUILD -> " BUILD";
            case DESTROY -> " DISBAND";
            case WAIVE -> throw new IllegalStateException("Waive already formatted");
        };
    }

    private static Button button(String label, Runnable action) {
        Button button = new Button(label);
        button.setOnAction(event -> action.run());
        return button;
    }

    private void failure(String message, Throwable exception) {
        exception.printStackTrace(System.err);
        Alert alert = new Alert(Alert.AlertType.ERROR,
                Objects.toString(exception.getMessage(), exception.getClass().getSimpleName()),
                ButtonType.OK);
        if (stage.isShowing())
            alert.initOwner(stage);
        alert.setHeaderText(message);
        alert.showAndWait();
    }

    @Override
    public void stop() {
        pause();
        if (map != null)
            map.showAnnotations(Map.of());
        if (loading != null)
            loading.cancel();
    }

}