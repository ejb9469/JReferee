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
import javafx.beans.InvalidationListener;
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
import javafx.scene.Node;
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

    private sealed interface Entry permits RootEntry, PackageEntry, ArchiveEntry, PendingGameEntry, GameEntry, PhaseEntry {
        String label();
    }
    private record RootEntry(String label) implements Entry {
        @Override public String toString() { return label; }
    }
    private record PackageEntry(String label) implements Entry {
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
    private record PendingGameEntry(ReplayArchive.Source source) implements Entry {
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
    private record DocumentEdit(GameDocument document, GameDocument.EditState state) {}
    private record EditView(GameDocument document, int turn, String folder, String editor, int anchor, int caret) {}
    private record WorkspaceEdit(List<DocumentEdit> documents, List<ViewerProject.Node> packages,
                                 ViewerProject.Catalog catalog, GameLibrary library, GameLibrary.Page page,
                                 GameLibrary.Query query, EditView view) {
        boolean sameContent(WorkspaceEdit other) {
            return documents.equals(other.documents) && packages.equals(other.packages)
                    && Objects.equals(catalog, other.catalog);
        }
    }
    private final EditHistory<WorkspaceEdit> editHistory = new EditHistory<>(WorkspaceEdit::sameContent);
    private final MenuItem undoMenu = new MenuItem("Undo");
    private final MenuItem redoMenu = new MenuItem("Redo");
    private final BooleanProperty undoAvailable = new SimpleBooleanProperty();
    private final BooleanProperty redoAvailable = new SimpleBooleanProperty();
    private final InvalidationListener textUndoChanged = observable -> refreshUndoActions();
    private TextInputControl nativeUndoEditor;
    private UndoShortcuts undoShortcuts;
    private boolean historyReady;
    private boolean restoringEdit;
    private final TreeItem<Entry> rootItem = new TreeItem<>(new RootEntry("Packages"));
    private final TreeView<Entry> tree = new TreeView<>(rootItem);
    private TreeItem<Entry> activePackage;
    private final TableView<GameHistory.Submission> orders = new TableView<>();
    private final DiplomacyText positionText = new DiplomacyText();
    private final DiplomacyText orderText = new DiplomacyText();
    private final DiplomacyText inspector = new DiplomacyText();
    private final Label status = new Label();
    private final Label unavailable = new Label();
    private final Button first = button("|<", () -> go(firstIndex()));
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
    private final Slider zoom = new Slider(1, 3, 1);
    private final CheckBox arrows = new CheckBox("Order arrows");
    private final CheckBox labels = new CheckBox("Labels");
    private ScrollPane mapScroll;
    private SplitPane horizontal;
    private SplitPane vertical;
    private TabPane details;
    private Path projectFile;
    private String savedProjectState;
    private ViewerProject.Catalog unavailableCatalog;
    private final Timeline playback = new Timeline(new KeyFrame(Duration.seconds(1), event -> {
        if (currentIndex() < turnCount() - 1)
            go(currentIndex() + 1);
        if (currentIndex() == turnCount() - 1)
            pause();
    }));
    private Stage stage;
    private ViewerTheme theme;
    private DiplomacyMap map;
    private MoveAnnotations annotations;
    private PressLedger press;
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
    private final BooleanProperty sandboxAdjudicable = new SimpleBooleanProperty();
    private final BooleanProperty sandboxDraft = new SimpleBooleanProperty();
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
        press = new PressLedger(busy, this::pause, documentFiles,
                document -> documentChanged(document, "Edit press"));
        annotations.setOnNotesChanged(document -> documentChanged(document, "Edit notes"));
        map.setOnOrderContextMenu((submitted, event) -> {
            if (current == null || busy.get())
                return;
            pause();
            if (Collections.disjoint(orders.getSelectionModel().getSelectedItems(), submitted))
                selectMapOrders(new DiplomacyMap.OrderSelection(submitted, false, false));
            annotations.showOrderMenu(map, event.getScreenX(), event.getScreenY());
        });
        map.setOnAnnotationContextMenu((order, event) -> {
            if (current == null || busy.get())
                return;
            annotations.showTextMenu(map, order, event.getScreenX(), event.getScreenY());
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
                    || event.isControlDown() || event.isMetaDown() || event.isAltDown()
                    || !Set.of(KeyCode.S, KeyCode.C, KeyCode.ESCAPE, KeyCode.DELETE, KeyCode.BACK_SPACE)
                        .contains(event.getCode()))
                return;
            try {
                switch (event.getCode()) {
                    case S -> prepareSandboxEdit().mode(OrderType.SUPPORT);
                    case C -> prepareSandboxEdit().mode(OrderType.CONVOY);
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
        tree.setShowRoot(false);
        activePackage = createPackage("Games");
        tree.setId("games");
        tree.setCellFactory(view -> new TreeCell<>() {
            private final MenuItem close = new MenuItem("Close game");
            private final MenuItem rename = new MenuItem("Rename sandbox...");
            private final Menu move = new Menu("Move to package");
            private final MenuItem branch = new MenuItem("New branch from this phase...");
            private final MenuItem source = new MenuItem("Go to source phase");
            private final Menu alternatives = new Menu("Branches from this phase");
            private final SeparatorMenuItem separator = new SeparatorMenuItem();
            private final ContextMenu menu = new ContextMenu(close, rename, move, separator,
                    branch, source, alternatives);
            private final ContextMenu packages = new ContextMenu(new MenuItem("New package..."));
            private TreeItem<Entry> closing;
            {
                close.setId("game-close");
                close.disableProperty().bind(busy);
                rename.setId("game-rename-sandbox");
                rename.disableProperty().bind(busy);
                move.setId("game-move-package");
                branch.setId("game-new-branch");
                source.setId("game-branch-source");
                alternatives.setId("game-branches");
                packages.setOnShowing(event -> packages.getItems().setAll(packageActions(getTreeItem())));
                menu.setOnShowing(event -> {
                    closing = gameItem(getTreeItem());
                    close.setVisible(closing != null);
                    boolean loaded = closing != null && closing.getValue() instanceof GameEntry;
                    rename.setVisible(loaded && ((GameEntry) closing.getValue()).document() instanceof EditableGameDocument);
                    rename.setOnAction(null);
                    separator.setVisible(loaded);
                    branch.setVisible(loaded);
                    source.setVisible(loaded);
                    alternatives.setVisible(loaded);
                    populatePackageMoves(move, getTreeItem());
                    branch.setDisable(true);
                    source.setDisable(true);
                    alternatives.getItems().clear();
                    if (closing != null && closing.getValue() instanceof GameEntry game) {
                        GameDocument document = game.document();
                        if (document instanceof EditableGameDocument sandbox)
                            rename.setOnAction(action -> renameSandbox(sandbox));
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
                setContextMenu(empty || entry == null ? null : entry instanceof PackageEntry ? packages
                        : entry instanceof ArchiveEntry || gameItem(getTreeItem()) != null ? menu : null);
            }
        });
        tree.getSelectionModel().selectedItemProperty().addListener((observable, old, item) -> {
            if (item == null || updatingTree)
                return;
            activePackage = packageOf(item);
            if (item.getValue() instanceof PackageEntry folder) {
                pause();
                status.setText("Package: " + folder.label() + ". New games will open here.");
            } else if (item.getValue() instanceof PendingGameEntry) {
                loadArchiveGame(item);
            } else if (item.getValue() instanceof GameEntry game) {
                if (item.isExpanded())
                    selectGame(item);
                else
                    display(phaseItem(item, session.turn(game.document())));
            } else if (item.getValue() instanceof PhaseEntry) {
                display(item);
            }
        });

        orders.setId("orders");
        orders.setFixedCellSize(28);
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

        zoom.setPrefWidth(100);
        zoom.setAccessibleText("Map zoom");
        ScrollPane scroll = new ScrollPane(map);
        mapScroll = scroll;
        scroll.setPannable(true);
        map.prefWidthProperty().bind(Bindings.createDoubleBinding(
                () -> Math.max(1, scroll.getViewportBounds().getWidth()) * zoom.getValue(),
                scroll.viewportBoundsProperty(), zoom.valueProperty()));
        map.prefHeightProperty().bind(Bindings.createDoubleBinding(
                () -> Math.max(1, scroll.getViewportBounds().getHeight()) * zoom.getValue(),
                scroll.viewportBoundsProperty(), zoom.valueProperty()));

        arrows.setSelected(true);
        arrows.setTooltip(new Tooltip("Submitted moves, retreats, supports and convoys; "
                + "build and disband markers. Order graphics do not imply success."));
        arrows.selectedProperty().addListener((observable, old, value) -> map.showArrows(value));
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
        MenuItem rename = new MenuItem("Rename sandbox...");
        rename.setId("sandbox-rename");
        rename.disableProperty().bind(sandboxAvailable.not().or(busy));
        rename.setOnAction(event -> renameSandbox(activeSandbox()));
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
        MenuItem openProject = new MenuItem("Open project...");
        openProject.setId("project-open");
        openProject.disableProperty().bind(busy);
        openProject.setOnAction(event -> chooseProject());
        MenuItem saveProject = new MenuItem("Save project");
        saveProject.setId("project-save");
        saveProject.disableProperty().bind(busy);
        saveProject.setAccelerator(new KeyCodeCombination(KeyCode.S,
                KeyCombination.SHORTCUT_DOWN, KeyCombination.ALT_DOWN));
        saveProject.setOnAction(event -> saveProject(false, () -> {}));
        MenuItem saveProjectAs = new MenuItem("Save project as...");
        saveProjectAs.setId("project-save-as");
        saveProjectAs.disableProperty().bind(busy);
        saveProjectAs.setOnAction(event -> saveProject(true, () -> {}));
        Menu file = new Menu("File", null, openProject, saveProject, saveProjectAs, new SeparatorMenuItem(),
                openSandbox, saveSandbox, exportSandbox,
                new SeparatorMenuItem(), databaseMenu, openMenu, new SeparatorMenuItem(),
                saveBoardMenu, new SeparatorMenuItem(), exit);
        Menu gameMenu = new Menu("Game", null, initial, duplicate, rename, editFrom, sourcePhase, alternatives);
        Menu packagesMenu = new Menu("Packages");
        packagesMenu.setId("packages");
        packagesMenu.disableProperty().bind(busy);
        packagesMenu.getItems().setAll(packageActions(activePackage));
        packagesMenu.setOnShowing(event -> packagesMenu.getItems().setAll(packageActions(activePackage)));
        MenuItem adjudicate = new MenuItem("Adjudicate & next phase");
        adjudicate.setId("sandbox-adjudicate-menu");
        adjudicate.disableProperty().bind(sandboxAdjudicable.not().or(busy));
        adjudicate.setOnAction(event -> adjudicateSandbox());
        gameMenu.getItems().addAll(new SeparatorMenuItem(), adjudicate);
        Menu turnMenu = new Menu("Turn");
        for (Button control : List.of(first, previous, next, last, play)) {
            MenuItem item = new MenuItem(control == play ? "Play / pause" : control.getAccessibleText());
            item.disableProperty().bind(control.disableProperty());
            item.setOnAction(event -> control.fire());
            turnMenu.getItems().add(item);
        }
        CheckMenuItem darkMode = new CheckMenuItem("Dark mode");
        darkMode.setId("viewer-dark-mode");
        darkMode.selectedProperty().addListener((observable, old, selected) -> theme.setDark(selected));
        Menu viewMenu = new Menu("View", null, darkMode);
        undoMenu.setId("viewer-undo");
        redoMenu.setId("viewer-redo");
        undoMenu.setAccelerator(new KeyCodeCombination(KeyCode.Z, KeyCombination.SHORTCUT_DOWN));
        redoMenu.setAccelerator(new KeyCodeCombination(KeyCode.Z,
                KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN));
        undoMenu.disableProperty().bind(busy.or(undoAvailable.not()));
        redoMenu.disableProperty().bind(busy.or(redoAvailable.not()));
        undoMenu.setOnAction(event -> undoOrRedo(false));
        redoMenu.setOnAction(event -> undoOrRedo(true));
        Menu editMenu = new Menu("Edit", null, undoMenu, redoMenu);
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
            help.text("\nClear symbols removes them. Read-only text supports selection, Ctrl+A and Ctrl+C."
                    + "\n\nUndo: Ctrl+Z. Redo: Ctrl+Shift+Z or Ctrl+Y."
                    + "\nEdit history retains up to 100 workspace actions for this session."
                    + "\nOpening a project starts a fresh history. Saved files are preserved when undoing edits.");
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
        Tab pressTab = new Tab("Press", press);
        pressTab.setId("press-tab");
        pressTab.textProperty().bind(press.tabTitleProperty());
        pressTab.disableProperty().bind(busy);
        details = new TabPane(new Tab("Orders", orderText.scrollPane()), new Tab("Order list", orderList),
                annotationsTab,
                new Tab("Position", positionText.scrollPane()),
                new Tab("Province", inspector.scrollPane()), pressTab);
        details.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        vertical = new SplitPane(mapHost, details);
        vertical.setOrientation(Orientation.VERTICAL);
        vertical.setDividerPositions(0.70);
        horizontal = new SplitPane(sidebar, vertical);
        horizontal.setDividerPositions(0.29);

        status.setPadding(new Insets(6, 10, 6, 10));
        BorderPane window = new BorderPane(horizontal);
        enterOrders.setId("sandbox-enter-orders");
        enterOrders.setSelected(true);
        enterOrders.disableProperty().bind(busy.or(sandboxEditable.not()));
        enterOrders.selectedProperty().addListener((observable, old, value) -> {
            if (editableSandbox() != null)
                editableSandbox().cancel();
            refreshSandboxInput();
        });
        Button cancelOrder = button("Cancel order", () -> {
            editableSandbox().cancel();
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
        Button discard = button("Discard draft", this::discardSandboxDraft);
        discard.setId("sandbox-discard-draft");
        discard.disableProperty().bind(busy.or(sandboxDraft.not()));
        sandboxBar = new HBox(8, enterOrders, cancelOrder, clearOrder, branch, advance, discard, sandboxHint);
        sandboxBar.setPadding(new Insets(5, 10, 5, 10));
        sandboxBar.visibleProperty().bind(sandboxAvailable);
        sandboxBar.managedProperty().bind(sandboxBar.visibleProperty());
        HBox.setHgrow(sandboxHint, Priority.ALWAYS);
        window.setTop(new VBox(new MenuBar(file, editMenu, packagesMenu, gameMenu, turnMenu, viewMenu,
                new Menu("Help", null, about)), tools, sandboxBar));
        window.setBottom(status);
        stage.setScene(new Scene(window, 1180, 820));
        undoShortcuts = new UndoShortcuts(stage, this::undoOrRedo);
        stage.getScene().focusOwnerProperty().addListener((observable, old, focus) -> {
            editHistory.endGroup();
            if (nativeUndoEditor != null) {
                nativeUndoEditor.undoableProperty().removeListener(textUndoChanged);
                nativeUndoEditor.redoableProperty().removeListener(textUndoChanged);
            }
            nativeUndoEditor = textEditor(focus);
            if (nativeUndoEditor != null) {
                nativeUndoEditor.undoableProperty().addListener(textUndoChanged);
                nativeUndoEditor.redoableProperty().addListener(textUndoChanged);
            }
            rememberEditView();
            refreshUndoActions();
        });
        annotations.setUndoActions(() -> undoOrRedo(false), () -> undoOrRedo(true), this::rememberEditView,
                undoAvailable, redoAvailable);
        theme = new ViewerTheme(stage);
        stage.setMinWidth(980);
        stage.setMinHeight(650);
        stage.setTitle("JReferee - Diplomacy viewer");
        stage.show();
        addInitialPosition();
        stage.getScene().getRoot().applyCss();
        stage.getScene().getRoot().layout();
        savedProjectState = captureProject().stateKey();
        resetEditHistory();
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
        unavailableCatalog = null;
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
        recordEdit("Open catalog");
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
            case GameEntry entry -> phaseItem(game, session.turn(entry.document()));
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

    private static TreeItem<Entry> packageOf(TreeItem<Entry> item) {
        for (var parent = item; parent != null; parent = parent.getParent())
            if (parent.getValue() instanceof PackageEntry)
                return parent;
        throw new IllegalArgumentException("Entry does not belong to an open package.");
    }

    private List<MenuItem> packageActions(TreeItem<Entry> folder) {
        MenuItem create = new MenuItem("New package...");
        create.setId("package-new");
        create.setDisable(busy.get());
        create.setOnAction(event -> newPackage());
        MenuItem rename = new MenuItem("Rename package...");
        rename.setId("package-rename");
        rename.setDisable(busy.get());
        rename.setOnAction(event -> choosePackageName(folder).ifPresent(name -> renamePackage(folder, name)));
        MenuItem remove = new MenuItem("Remove empty package");
        remove.setId("package-remove");
        remove.setDisable(busy.get() || !canRemovePackage(folder));
        remove.setOnAction(event -> removePackage(folder));
        return List.of(create, rename, remove);
    }

    private boolean validPackageName(String name, TreeItem<Entry> except) {
        String label = name.strip();
        return !label.isEmpty() && label.length() <= 100
                && label.chars().noneMatch(Character::isISOControl)
                && rootItem.getChildren().stream().noneMatch(item -> item != except
                        && item.getValue().label().equalsIgnoreCase(label));
    }

    private Optional<String> choosePackageName(TreeItem<Entry> folder) {
        if (busy.get())
            return Optional.empty();
        pause();
        String initial = folder == null ? "Package 1" : folder.getValue().label();
        if (folder == null)
            for (int number = 2; !validPackageName(initial, null); number++)
                initial = "Package " + number;
        TextInputDialog dialog = new TextInputDialog(initial);
        dialog.initOwner(stage);
        dialog.setTitle(folder == null ? "New package" : "Rename package");
        dialog.setHeaderText("Organize games in a top-level folder for this viewer session.");
        dialog.setContentText("Unique package name (1-100 characters):");
        dialog.getDialogPane().lookupButton(ButtonType.OK).disableProperty().bind(
                Bindings.createBooleanBinding(() -> !validPackageName(dialog.getEditor().getText(), folder),
                        dialog.getEditor().textProperty()));
        return dialog.showAndWait().map(String::strip);
    }

    private TreeItem<Entry> createPackage(String name) {
        if (!validPackageName(name, null))
            throw new IllegalArgumentException("Package names must be unique and contain 1-100 printable characters.");
        TreeItem<Entry> folder = new TreeItem<>(new PackageEntry(name.strip()),
                new Rectangle(13, 10, Color.NAVY));
        folder.setExpanded(true);
        rootItem.getChildren().add(folder);
        return folder;
    }

    private void newPackage() {
        choosePackageName(null).ifPresent(name -> {
            tree.getSelectionModel().select(createPackage(name));
            recordEdit("Create package");
        });
    }

    private void renamePackage(TreeItem<Entry> folder, String name) {
        if (!validPackageName(name, folder))
            throw new IllegalArgumentException("Package names must be unique and contain 1-100 printable characters.");
        folder.setValue(new PackageEntry(name.strip()));
        status.setText("Package renamed to " + name.strip() + ".");
        recordEdit("Rename package");
    }

    private boolean canRemovePackage(TreeItem<Entry> folder) {
        return folder != null && folder.getParent() == rootItem
                && folder.getChildren().isEmpty() && rootItem.getChildren().size() > 1;
    }

    private void removePackage(TreeItem<Entry> folder) {
        if (busy.get() || !canRemovePackage(folder))
            return;
        pause();
        TreeItem<Entry> selection = tree.getSelectionModel().getSelectedItem();
        updatingTree = true;
        try {
            rootItem.getChildren().remove(folder);
            if (activePackage == folder)
                activePackage = rootItem.getChildren().getFirst();
            tree.getSelectionModel().select(selection == folder ? activePackage : selection);
        } finally {
            updatingTree = false;
        }
        status.setText("Removed empty package " + folder.getValue().label() + ".");
        recordEdit("Remove package");
    }

    private static TreeItem<Entry> movableItem(TreeItem<Entry> item) {
        TreeItem<Entry> target = item.getValue() instanceof ArchiveEntry ? item : gameItem(item);
        while (target != null && target.getParent() != null
                && target.getParent().getValue() instanceof PhaseEntry)
            target = target.getParent().getParent();
        return target;
    }

    private void populatePackageMoves(Menu menu, TreeItem<Entry> item) {
        TreeItem<Entry> target = movableItem(item);
        menu.setText(target != null && target != gameItem(item) && target.getValue() instanceof GameEntry
                ? "Move source game and branches to package" : "Move to package");
        menu.setDisable(busy.get() || target == null);
        menu.getItems().clear();
        if (target == null)
            return;
        for (var folder : rootItem.getChildren()) {
            MenuItem destination = new MenuItem(folder.getValue().label());
            destination.setDisable(target.getParent() == folder);
            destination.setOnAction(event -> moveToPackage(target, folder));
            menu.getItems().add(destination);
        }
        MenuItem create = new MenuItem("New package...");
        create.setOnAction(event -> choosePackageName(null)
                .ifPresent(name -> moveToPackage(target, createPackage(name))));
        menu.getItems().addAll(new SeparatorMenuItem(), create);
    }

    private void moveToPackage(TreeItem<Entry> item, TreeItem<Entry> folder) {
        if (busy.get())
            return;
        TreeItem<Entry> target = movableItem(item);
        if (target == null || folder.getParent() != rootItem || !(folder.getValue() instanceof PackageEntry))
            throw new IllegalArgumentException("Choose an open game or archive and a destination package.");
        if (target.getParent() == folder)
            return;
        pause();
        TreeItem<Entry> selection = tree.getSelectionModel().getSelectedItem();
        TreeItem<Entry> parent = target.getParent();
        updatingTree = true;
        try {
            parent.getChildren().remove(target);
            if (parent.getValue() instanceof ArchiveEntry archive
                    && Objects.equals(archive.selectedSource, sourceId(target.getValue())))
                archive.selectedSource = null;
            folder.getChildren().add(target);
            folder.setExpanded(true);
            removeEmptyArchive(parent);
            TreeItem<Entry> restored = selection != null && selection.getParent() != null ? selection : folder;
            tree.getSelectionModel().select(restored);
            activePackage = packageOf(restored);
        } finally {
            updatingTree = false;
        }
        status.setText("Moved " + target.getValue().label() + " to package " + folder.getValue().label() + ".");
        recordEdit("Move to package");
    }

    private static void removeEmptyArchive(TreeItem<Entry> item) {
        if (item.getValue() instanceof ArchiveEntry && item.getChildren().isEmpty())
            item.getParent().getChildren().remove(item);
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
            removeEmptyArchive(parent);
            placeBranches();
            if (displayed) {
                clearDisplay();
                TreeItem<Entry> replacement = loadedGame(rootItem);
                if (replacement != null) {
                    GameDocument nextDocument = ((GameEntry) replacement.getValue()).document();
                    TreeItem<Entry> phase = phaseItem(replacement, session.turn(nextDocument));
                    tree.getSelectionModel().select(replacement.isExpanded() ? phase : replacement);
                    display(phase);
                } else {
                    tree.getSelectionModel().clearSelection();
                }
            } else if (selection != null && selection.getParent() != null) {
                tree.getSelectionModel().select(selection);
            }
            if (tree.getSelectionModel().getSelectedItem() != null)
                activePackage = packageOf(tree.getSelectionModel().getSelectedItem());
        } finally {
            updatingTree = false;
        }
        recordEdit("Close game");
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
        press.clear();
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
        activePackage.getChildren().add(game);
        activePackage.setExpanded(true);
        placeBranches();
        game.setExpanded(true);
        tree.getSelectionModel().select(game.getChildren().getFirst());
        recordEdit("Open game");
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
            TreeItem<Entry> folder = packageOf(phase);
            var branches = List.copyOf(phase.getChildren());
            phase.getChildren().clear();
            folder.getChildren().addAll(branches);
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
                        .map(sources -> phaseItem(sources.getFirst(), document.branchOrigin().orElseThrow().turn()))
                        .orElse(null);
                for (var item : items) {
                    TreeItem<Entry> destination = parent == null ? packageOf(item) : parent;
                    if (item.getParent() == destination)
                        continue;
                    for (var ancestor = destination; ancestor != null; ancestor = ancestor.getParent())
                        if (ancestor == item)
                            throw new IllegalArgumentException("A branch cannot contain its own source game.");
                    if (item.getParent() != null)
                        item.getParent().getChildren().remove(item);
                    destination.getChildren().add(item);
                }
            }
            if (selection != null && selection.getParent() != null) {
                tree.getSelectionModel().select(selection);
                activePackage = packageOf(selection);
            }
        } finally {
            updatingTree = updating;
        }
    }

    private void populatePhases(TreeItem<Entry> game, GameDocument document) {
        List<TreeItem<Entry>> phases = new ArrayList<>();
        for (int index = document.firstTurn(); index < document.history().positions().size(); index++)
            phases.add(new TreeItem<>(new PhaseEntry(document, index), new Rectangle(11, 9, Color.ROYALBLUE)));
        game.getChildren().setAll(phases);
    }

    private static TreeItem<Entry> phaseItem(TreeItem<Entry> game, int turn) {
        GameDocument document = ((GameEntry) game.getValue()).document();
        return game.getChildren().get(turn - document.firstTurn());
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
        error.getStyleClass().add("viewer-error");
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
                            .flatMap(folder -> folder.getChildren().stream())
                            .filter(child -> child.getValue() instanceof ArchiveEntry entry && entry.key.equals(key))
                            .findFirst().orElse(null);
                    if (existing != null) {
                        for (var item : archive.items()) {
                            var entry = new PendingGameEntry(new ReplayArchive.LiveSource(archive, item));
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
                                new PendingGameEntry(new ReplayArchive.LiveSource(archive, item)),
                                new Rectangle(11, 9, Color.DARKGREEN)));
                    activePackage.getChildren().add(collection);
                    activePackage.setExpanded(true);
                    collection.setExpanded(true);
                    status.setText(archive.description());
                    if (!collection.getChildren().isEmpty())
                        selectGame(collection);
                });
    }

    private void loadArchiveGame(TreeItem<Entry> item) {
        ReplayArchive.Source source = ((PendingGameEntry) item.getValue()).source();
        background("Loading " + item.getValue().label(), source::load, history -> {
            GameDocument document = session.open(new RecordedGameDocument(
                    item.getValue().label(), history, sourceId(item.getValue())));
            item.setValue(new GameEntry(document));
            populatePhases(item, document);
            placeBranches();
            item.setExpanded(true);
            tree.getSelectionModel().select(phaseItem(item, session.turn(document)));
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
        return sandbox != null && sandbox.canEdit(currentIndex())
                ? sandbox.phaseView(currentIndex()) : null;
    }

    private GameDocument phaseDocument() {
        return activeDocument() == null ? null : activeDocument().phaseView(currentIndex());
    }

    private EditableGameDocument prepareSandboxEdit() {
        GameDocument previous = phaseDocument();
        EditableGameDocument editor = activeSandbox().editPhase(currentIndex());
        if (previous != editor)
            display(current);
        return editor;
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
            status.setText("Copied the complete game and annotations. Edit orders in any available phase.");
        } catch (IllegalArgumentException exception) {
            failure("Unable to duplicate game", exception);
        }
    }

    private void renameSandbox(EditableGameDocument sandbox) {
        if (sandbox == null || busy.get())
            return;
        pause();
        TextInputDialog dialog = new TextInputDialog(sandbox.title());
        dialog.initOwner(stage);
        dialog.setTitle("Rename sandbox");
        dialog.setHeaderText(sandbox.title());
        dialog.setContentText("Sandbox name (1-200 characters):");
        dialog.getDialogPane().lookupButton(ButtonType.OK).disableProperty().bind(
                Bindings.createBooleanBinding(() -> dialog.getEditor().getText().isBlank()
                        || dialog.getEditor().getText().strip().length() > 200,
                        dialog.getEditor().textProperty()));
        dialog.showAndWait().ifPresent(name -> {
            String title = sandbox.title();
            try {
                sandbox.rename(name);
                if (!sandbox.title().equals(title)) {
                    documentChanged(sandbox, "Rename sandbox");
                    if (activeDocument() != null)
                        positionText.setText(activeDocument().branchOrigin()
                                .map(origin -> branchDescription(origin) + "\n\n").orElse("") + describe(position()));
                    status.setText("Sandbox renamed to " + sandbox.title() + ". Save the sandbox or project to keep it.");
                }
            } catch (IllegalArgumentException exception) {
                failure("Unable to rename sandbox", exception);
            }
        });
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
                    "Open the source sandbox with a matching history and a visible source phase."));
    }

    private void selectDocumentPhase(GameDocument document, int turn) {
        pause();
        TreeItem<Entry> game = documentItems(document).getFirst();
        for (var item = game; item != null; item = item.getParent())
            item.setExpanded(true);
        TreeItem<Entry> phase = phaseItem(game, turn);
        if (tree.getSelectionModel().getSelectedItem() == phase)
            display(phase);
        else
            tree.getSelectionModel().select(phase);
    }

    private String branchDescription(BranchOrigin origin) {
        String title = session.find(origin.documentId()).map(GameDocument::title).orElse(origin.title());
        return "Branch from " + title + " / " + turnLabel(origin.moment())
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
        activePackage.getChildren().add(game);
        activePackage.setExpanded(true);
        placeBranches();
        enterOrders.setSelected(true);
        selectDocumentPhase(document, document.history().positions().size() - 1);
        recordEdit("Add sandbox or branch");
    }

    private void documentChanged(GameDocument document) {
        documentChanged(document, "Edit annotations");
    }

    private void documentChanged(GameDocument document, String label) {
        tree.refresh();
        annotations.documentSaved(document);
        press.documentChanged(document);
        if (activeDocument() == document || phaseDocument() == document) {
            stage.setTitle("JReferee - " + new GameEntry(activeDocument()).label() + "  /  " + turnLabel(position())
                    + (phaseDocument() == activeDocument() ? "" : " [order draft]"));
            refreshMoveText();
        }
        Node focus = stage.getScene().getFocusOwner();
        Object group = label.equals("Edit notes") && focus instanceof TextInputControl editor
                && modelNoteEditor(editor) ? editor : null;
        recordEdit(group == null ? label : "Edit notes", group);
    }

    private void refreshSandboxInput() {
        EditableGameDocument sandbox = activeSandbox();
        sandboxAvailable.set(sandbox != null);
        sandboxEditable.set(editableSandbox() != null);
        sandboxAdjudicable.set(sandbox != null && sandbox.canAdjudicate(currentIndex()));
        sandboxDraft.set(sandbox != null && phaseDocument() != sandbox);
        canDuplicate.set(current != null && sandbox == null);
        canBranch.set(activeDocument() != null && activeDocument().canBranch(currentIndex()));
        hasBranchSource.set(activeDocument() != null && activeDocument().branchOrigin().isPresent());
        boolean editing = sandboxEditable.get() && enterOrders.isSelected() && !busy.get();
        map.setOrderInput(editing ? this::inputSandboxOrder : null);
        EditableGameDocument editor = editableSandbox();
        map.showInputSelection(editing ? editor.origin() : null);
        sandboxHint.getStyleClass().remove("viewer-error");
        sandboxHint.setText(sandbox == null ? "" : !sandboxEditable.get()
                ? "This phase cannot be edited; its board or dislodgements are unavailable."
                : editing ? (currentIndex() < turnCount() - 1
                    ? "Historical draft: change orders, then adjudicate to create a branch. " : "")
                    + (editor == sandbox && currentIndex() < turnCount() - 1 || !editor.editable()
                        ? "Click a unit to enter its order." : editor.prompt())
                : "Order entry is off. Select units or order rows to attach annotations.");
    }

    private void sandboxInputError(IllegalArgumentException exception) {
        if (!sandboxHint.getStyleClass().contains("viewer-error"))
            sandboxHint.getStyleClass().add("viewer-error");
        EditableGameDocument editor = editableSandbox();
        sandboxHint.setText(exception.getMessage() + (editor == null ? "" : " " + editor.prompt()));
        map.showInputSelection(editor == null ? null : editor.origin());
    }

    private void inputSandboxOrder(DiplomacyMap.OrderInput input) {
        Province clicked = input.province();
        EditableGameDocument sandbox = editableSandbox();
        if (sandbox == null || busy.get() || !enterOrders.isSelected())
            return;
        try {
            sandbox = prepareSandboxEdit();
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
        if (order == null) {
            sandbox.cancel();
            refreshSandboxInput();
            return;
        }
        if (annotations.symbol(order) != null
                || annotations.textAnnotations().containsKey(MoveNotes.key(order))) {
            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    "Clearing this order also removes its chess symbol and detaches its text annotations.",
                    ButtonType.OK, ButtonType.CANCEL);
            confirm.initOwner(stage);
            confirm.setHeaderText("Clear annotated order?");
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK)
                return;
        }
        try {
            sandbox = prepareSandboxEdit();
            sandbox.removeOrder(order);
            sandboxChanged(sandbox);
            refreshSandboxInput();
        } catch (IllegalArgumentException exception) {
            sandboxInputError(exception);
        }
    }

    private void sandboxChanged(EditableGameDocument sandbox) {
        if (sandbox != activeSandbox()) {
            tree.refresh();
            display(current);
            map.requestFocus();
            recordEdit("Edit phase orders");
            return;
        }
        TreeItem<Entry> game = current.getParent();
        int firstTurn = sandbox.firstTurn();
        int count = sandbox.history().positions().size() - firstTurn;
        updatingTree = true;
        try {
            if (game.getChildren().size() > count) {
                releaseBranches(game.getChildren().subList(count, game.getChildren().size()));
                game.getChildren().remove(count, game.getChildren().size());
            }
            for (int index = 0; index < count; index++) {
                var entry = new PhaseEntry(sandbox, firstTurn + index);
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
        recordEdit("Edit sandbox orders");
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
        EditableGameDocument source = activeSandbox();
        if (source == null || busy.get() || !source.canAdjudicate(currentIndex()))
            return;
        pause();
        try {
            int turn = currentIndex();
            boolean branching = turn < turnCount() - 1;
            EditableGameDocument editor = prepareSandboxEdit();
            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    editor.adjudicationSummary() + (branching
                        ? "\n\nThis will create a new branch beneath the source phase. The original timeline is preserved."
                        : "\n\nThis will continue the current sandbox. The resolved phase remains available for review."),
                    ButtonType.OK, ButtonType.CANCEL);
            confirm.initOwner(stage);
            confirm.setHeaderText("Adjudicate " + turnLabel(editor.position()) + "?");
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK)
                return;
            background("Adjudicating orders", () -> source.adjudicatePhase(turn), result -> {
                if (result == source)
                    sandboxChanged(source);
                else
                    addSandboxDocument(result);
            });
        } catch (IllegalArgumentException exception) {
            failure("Unable to adjudicate sandbox", exception);
        }
    }

    private void discardSandboxDraft() {
        EditableGameDocument source = activeSandbox();
        if (source == null || !sandboxDraft.get() || busy.get())
            return;
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                "Discard this phase's draft orders, annotations and press and return to its original content?",
                ButtonType.OK, ButtonType.CANCEL);
        confirm.initOwner(stage);
        confirm.setHeaderText("Discard phase draft?");
        if (confirm.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
            source.discardPhaseEdits(currentIndex());
            tree.refresh();
            display(current);
            recordEdit("Discard phase draft");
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
        if (!projectDirty())
            return true;
        confirmProjectTransition(true, stage::close);
        return false;
    }

    private boolean projectDirty() {
        return !captureProject().stateKey().equals(savedProjectState);
    }

    private void confirmProjectTransition(boolean exiting, Runnable proceed) {
        pause();
        if (!projectDirty()) {
            proceed.run();
            return;
        }
        ButtonType save = new ButtonType("Save project", ButtonBar.ButtonData.YES);
        ButtonType individual = new ButtonType("Save game files only", ButtonBar.ButtonData.OTHER);
        ButtonType discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        List<GameDocument> unsaved = session.dirtyDocuments().stream()
                .sorted(Comparator.comparing(document -> document.saveKind() != GameDocument.SaveKind.SANDBOX))
                .toList();
        long sandboxes = unsaved.stream()
                .filter(document -> document.saveKind() == GameDocument.SaveKind.SANDBOX).count();
        long notes = unsaved.size() - sandboxes;
        String changes = (sandboxes == 0 ? "" : sandboxes + " sandbox(es) have unsaved names, phases, orders, annotations or press.\n")
                + (notes == 0 ? "" : notes + " game(s) have unsaved annotations, notes or press.\n");
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                "Save this workspace before " + (exiting ? "exiting" : "opening another project") + "?\n\n"
                        + changes
                        + "A project includes packages, open games and archives, sandbox orders, all annotations, "
                        + "and press. Interface settings remain local to the viewer. Original game files are unchanged.\n\n"
                        + "Save game files only writes unsaved sandboxes and annotation files; workspace changes "
                        + "will be discarded.", save, individual, discard, ButtonType.CANCEL);
        alert.initOwner(stage);
        alert.setTitle(exiting ? "Exit viewer" : "Open project");
        alert.setHeaderText("Unsaved changes");
        ButtonType answer = alert.showAndWait().orElse(ButtonType.CANCEL);
        if (answer == save)
            saveProject(false, proceed);
        else if (answer == discard)
            proceed.run();
        else if (answer == individual) {
            for (GameDocument document : unsaved)
                if (!documentFiles.save(document))
                    return;
            proceed.run();
        }
    }

    private static FileChooser projectChooser(String title) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "JReferee viewer project", "*.project.json"));
        return chooser;
    }

    private void saveProject(boolean saveAs, Runnable afterSave) {
        if (busy.get())
            return;
        pause();
        Path path = projectFile;
        if (saveAs || path == null) {
            FileChooser chooser = projectChooser("Save viewer project");
            chooser.setInitialFileName(path == null ? "workspace.project.json" : path.getFileName().toString());
            if (path != null && Files.isDirectory(path.getParent()))
                chooser.setInitialDirectory(path.getParent().toFile());
            File chosen = chooser.showSaveDialog(stage);
            if (chosen == null)
                return;
            path = chosen.toPath().toAbsolutePath().normalize();
            if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".project.json")) {
                path = path.resolveSibling(path.getFileName() + ".project.json");
                if (Files.exists(path)) {
                    Alert replace = new Alert(Alert.AlertType.CONFIRMATION,
                            "Replace " + path + "?", ButtonType.YES, ButtonType.CANCEL);
                    replace.initOwner(stage);
                    replace.setHeaderText("Replace existing project?");
                    if (replace.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.YES)
                        return;
                }
            }
        }
        writeProject(path, afterSave);
    }

    private void writeProject(Path path, Runnable afterSave) {
        ViewerProject project = captureProject();
        String baseline = project.stateKey();
        background("Saving project", () -> {
            project.write(path);
            return path.toAbsolutePath().normalize();
        }, saved -> {
            projectFile = saved;
            savedProjectState = baseline;
            status.setText("Saved complete workspace: " + saved);
            afterSave.run();
        }, false);
    }

    private void chooseProject() {
        File chosen = projectChooser("Open viewer project").showOpenDialog(stage);
        if (chosen != null)
            openProject(chosen.toPath());
    }

    private record PreparedProject(ViewerProject.Loaded loaded, GameLibrary.Database database, String warning) {}

    private void openProject(Path path) {
        openProject(path, false);
    }

    private void openProject(Path path, boolean initial) {
        background("Opening project", () -> {
            ViewerProject.Loaded loaded = ViewerProject.read(path);
            ViewerProject.Catalog catalog = loaded.project().catalog();
            GameLibrary.Database database = null;
            String warning = null;
            if (catalog != null) {
                try {
                    GameLibrary library = new GameLibrary(catalog.path());
                    database = new GameLibrary.Database(library, library.page("", 0));
                } catch (IOException | java.sql.SQLException exception) {
                    warning = "The saved catalog is unavailable: " + catalog.path() + "\n"
                            + exception.getMessage() + "\nEmbedded games and archives remain available.";
                }
            }
            return new PreparedProject(loaded, database, warning);
        }, prepared -> {
            if (initial)
                restoreProject(path, prepared);
            else
                confirmProjectTransition(false, () -> restoreProject(path, prepared));
        }, false);
    }

    private static boolean modelNoteEditor(TextInputControl editor) {
        return "game-notes".equals(editor.getId()) || "phase-notes".equals(editor.getId());
    }

    private static TextInputControl textEditor(Node focus) {
        for (Node node = focus; node != null; node = node.getParent())
            if (node instanceof TextInputControl editor)
                return modelNoteEditor(editor) ? null : editor;
        return null;
    }

    private void refreshUndoActions() {
        TextInputControl editor = nativeUndoEditor;
        boolean text = editor != null;
        undoAvailable.set(text ? editor.isEditable() && !editor.isDisabled() && editor.isUndoable() : editHistory.canUndo());
        redoAvailable.set(text ? editor.isEditable() && !editor.isDisabled() && editor.isRedoable() : editHistory.canRedo());
        undoMenu.setText(text || !editHistory.canUndo() ? "Undo" : "Undo " + editHistory.undoLabel());
        redoMenu.setText(text || !editHistory.canRedo() ? "Redo" : "Redo " + editHistory.redoLabel());
    }

    private void undoOrRedo(boolean redo) {
        if (busy.get())
            return;
        pause();
        if (nativeUndoEditor != null) {
            if (nativeUndoEditor.isEditable() && !nativeUndoEditor.isDisabled()) {
                if (redo) nativeUndoEditor.redo();
                else nativeUndoEditor.undo();
            }
        } else {
            String label = redo ? editHistory.redoLabel() : editHistory.undoLabel();
            if (label.isEmpty())
                return;
            try {
                if (redo) editHistory.redo(this::restoreEdit);
                else editHistory.undo(this::restoreEdit);
                status.setText((redo ? "Redid " : "Undid ") + label.toLowerCase(Locale.ROOT) + ".");
            } catch (IllegalArgumentException | IllegalStateException exception) {
                failure(redo ? "Unable to redo" : "Unable to undo", exception);
            }
        }
        refreshUndoActions();
    }

    private WorkspaceEdit captureEdit() {
        List<DocumentEdit> documents = session.documents().stream()
                .map(document -> new DocumentEdit(document, document.editState())).toList();
        List<ViewerProject.Node> packages = rootItem.getChildren().stream().map(this::captureNode).toList();
        ViewerProject.Catalog catalog = library == null ? unavailableCatalog : new ViewerProject.Catalog(library.path());
        Node focus = stage.getScene().getFocusOwner();
        TextInputControl editor = focus instanceof TextInputControl input && modelNoteEditor(input) ? input : null;
        EditView view = new EditView(activeDocument(), currentIndex(),
                activePackage == null ? "" : activePackage.getValue().label(),
                editor == null ? null : editor.getId(), editor == null ? 0 : editor.getAnchor(),
                editor == null ? 0 : editor.getCaretPosition());
        return new WorkspaceEdit(documents, packages, catalog, library, page.get(), appliedQuery, view);
    }

    private void resetEditHistory() {
        editHistory.reset(captureEdit());
        historyReady = true;
        refreshUndoActions();
    }

    private void recordEdit(String label) { recordEdit(label, null); }

    private void recordEdit(String label, Object group) {
        if (!historyReady || restoringEdit || updatingTree)
            return;
        if (group == null)
            editHistory.endGroup();
        editHistory.record(label, captureEdit(), group);
        refreshUndoActions();
    }

    private void rememberEditView() {
        if (historyReady && !restoringEdit && !busy.get() && !updatingTree)
            editHistory.refreshContext(captureEdit());
    }

    private void restoreEdit(WorkspaceEdit edit) {
        WorkspaceEdit previous = captureEdit();
        Map<GameDocument, Integer> turns = new IdentityHashMap<>();
        session.documents().forEach(document -> turns.put(document, session.turn(document)));
        pause();
        restoringEdit = true;
        updatingTree = true;
        busy.set(true);
        try {
            clearDisplay();
            for (DocumentEdit document : edit.documents())
                if (!document.state().equals(document.document().editState()))
                    document.state().restore();
            for (GameDocument document : session.documents())
                session.close(document);
            Map<String, GameDocument> documents = new LinkedHashMap<>();
            for (DocumentEdit saved : edit.documents()) {
                GameDocument document = session.open(saved.document());
                documents.put(document.id(), document);
                session.select(document, Math.clamp(turns.getOrDefault(document, document.firstTurn()),
                        document.firstTurn(), document.history().positions().size() - 1));
            }
            session.clearSelection();
            if (!previous.packages().equals(edit.packages()))
                rootItem.getChildren().setAll(edit.packages().stream()
                        .map(node -> restoreNode(node, null, documents)).toList());
            activePackage = rootItem.getChildren().stream()
                    .filter(folder -> folder.getValue().label().equals(edit.view().folder()))
                    .findFirst().orElse(rootItem.getChildren().getFirst());
            if (!Objects.equals(previous.catalog(), edit.catalog())) {
                library = null;
                page.set(null);
                games.getItems().clear();
                unavailableCatalog = edit.catalog();
                if (edit.library() != null)
                    showPage(edit.library(), edit.page(), edit.query());
                else
                    sidebar.getItems().setAll(tree);
            }
            placeBranches();
            GameDocument selected = edit.view().document();
            if (selected != null && session.find(selected.id()).isPresent()) {
                int turn = Math.clamp(edit.view().turn(), selected.firstTurn(), selected.history().positions().size() - 1);
                selectDocumentPhase(selected, turn);
                // Selection listeners are suspended while rebuilding the tree.
                display(phaseItem(documentItems(selected).getFirst(), turn));
            } else {
                tree.getSelectionModel().select(activePackage);
            }
            tree.refresh();
        } finally {
            updatingTree = false;
            busy.set(false);
            restoringEdit = false;
        }
        Node editor = edit.view().editor() == null ? null : stage.getScene().lookup("#" + edit.view().editor());
        if (editor instanceof TextInputControl input) {
            input.requestFocus();
            input.selectRange(Math.min(edit.view().anchor(), input.getLength()),
                    Math.min(edit.view().caret(), input.getLength()));
        } else {
            map.requestFocus();
        }
    }

    private ViewerProject captureProject() {
        List<ViewerProject.Document> documents = session.documents().stream()
                .map(ViewerProject.Document::new).toList();
        List<ViewerProject.Node> packages = rootItem.getChildren().stream().map(this::captureNode).toList();
        ViewerProject.Catalog catalog = library == null ? unavailableCatalog : new ViewerProject.Catalog(library.path());
        return new ViewerProject(documents, packages, catalog);
    }

    private ViewerProject.Node captureNode(TreeItem<Entry> item) {
        List<ViewerProject.Node> children = item.getChildren().stream().map(this::captureNode).toList();
        return switch (item.getValue()) {
            case PackageEntry folder -> new ViewerProject.Folder(folder.label(), children);
            case ArchiveEntry archive -> new ViewerProject.Archive(archive.key.directory(),
                    archive.key.filter().round(), archive.key.filter().seed(), archive.label, children);
            case GameEntry game -> new ViewerProject.Game(game.document().id(), children);
            case PhaseEntry phase -> new ViewerProject.Phase(phase.index(), children);
            case PendingGameEntry pending -> new ViewerProject.Pending(pending.source());
            case RootEntry ignored -> throw new IllegalArgumentException("The hidden root is not a package.");
        };
    }

    private TreeItem<Entry> restoreNode(ViewerProject.Node node, GameDocument owner,
                                        Map<String, GameDocument> documents) {
        Entry entry = switch (node) {
            case ViewerProject.Folder folder -> new PackageEntry(folder.name());
            case ViewerProject.Archive archive -> new ArchiveEntry(new ArchiveKey(archive.directory(),
                    new TrainingFilter(archive.round(), archive.seed())), archive.label());
            case ViewerProject.Game game -> new GameEntry(documents.get(game.document()));
            case ViewerProject.Phase phase -> new PhaseEntry(Objects.requireNonNull(owner), phase.index());
            case ViewerProject.Pending pending -> new PendingGameEntry(pending.source());
        };
        Color color = switch (entry) {
            case PackageEntry ignored -> Color.NAVY;
            case ArchiveEntry ignored -> Color.DARKGOLDENROD;
            case PhaseEntry ignored -> Color.ROYALBLUE;
            case GameEntry game -> game.document() instanceof EditableGameDocument ? Color.DARKORANGE : Color.DARKGREEN;
            default -> Color.DARKGREEN;
        };
        var item = new TreeItem<>(entry, new Rectangle(11, 9, color));
        GameDocument document = entry instanceof GameEntry game ? game.document() : owner;
        for (ViewerProject.Node child : node.children())
            item.getChildren().add(restoreNode(child, document, documents));
        item.setExpanded(node instanceof ViewerProject.Folder);
        return item;
    }

    private void restoreProject(Path path, PreparedProject prepared) {
        var loaded = prepared.loaded();
        var project = loaded.project();
        List<TreeItem<Entry>> folders = project.packages().stream()
                .map(node -> restoreNode(node, null, loaded.documents())).toList();
        pause();
        busy.set(true);
        updatingTree = true;
        try {
            clearDisplay();
            for (GameDocument document : session.documents())
                session.close(document);
            for (ViewerProject.Document state : project.documents())
                session.open(loaded.documents().get(state.id()));
            session.clearSelection();
            rootItem.getChildren().setAll(folders);
            activePackage = folders.getFirst();
            // Older projects include the copied prefix in each branch's tree.
            for (GameDocument document : session.documents()) {
                for (TreeItem<Entry> game : documentItems(document)) {
                    int start = ((PhaseEntry) game.getChildren().getFirst().getValue()).index();
                    int hidden = document.firstTurn() - start;
                    if (hidden <= 0)
                        continue;
                    var prefix = game.getChildren().subList(0, hidden);
                    releaseBranches(prefix);
                    game.getChildren().remove(0, hidden);
                }
            }
            placeBranches();
            library = null;
            page.set(null);
            games.getItems().clear();
            unavailableCatalog = project.catalog();
            if (prepared.database() != null) {
                showPage(prepared.database().library(), prepared.database().page(), GameLibrary.Query.textOnly(""));
            } else {
                sidebar.getItems().setAll(tree);
            }
            TreeItem<Entry> game = loadedGame(rootItem);
            if (game != null) {
                TreeItem<Entry> displayed = game.getChildren().getFirst();
                for (var ancestor = game; ancestor != null; ancestor = ancestor.getParent())
                    ancestor.setExpanded(true);
                activePackage = packageOf(game);
                display(displayed);
                tree.getSelectionModel().select(displayed);
            } else {
                tree.getSelectionModel().select(activePackage);
            }
            projectFile = path.toAbsolutePath().normalize();
            savedProjectState = captureProject().stateKey();
            status.setText("Opened project: " + projectFile
                    + (prepared.warning() == null ? "" : " (catalog unavailable)"));
        } finally {
            updatingTree = false;
            busy.set(false);
        }
        resetEditHistory();
        if (prepared.warning() != null)
            Platform.runLater(() -> failure("Project opened with an unavailable catalog",
                    new IOException(prepared.warning())));
    }

    private void display(TreeItem<Entry> item) {
        if (current != null && current.getParent() != item.getParent())
            pause();
        if (editableSandbox() != null)
            editableSandbox().cancel();
        PhaseEntry phase = (PhaseEntry) item.getValue();
        session.select(phase.document(), phase.index());
        current = item;
        gameAvailable.set(true);
        if (item.getParent().getParent().getValue() instanceof ArchiveEntry archive)
            archive.selectedSource = phase.document().annotations().gameId();
        GameHistory.Position position = position();
        String title = item.getParent().getValue().label() + "  /  " + turnLabel(position);
        stage.setTitle("JReferee - " + title + (phaseDocument() == activeDocument() ? "" : " [order draft]"));
        orders.getSelectionModel().clearSelection();
        orders.getItems().setAll(position.orders());
        map.show(position);
        annotations.show(phaseDocument(), phase.index());
        press.show(phaseDocument(), phase.index(), turnLabel(position));
        refreshSandboxInput();
        orders.setPlaceholder(new Label(position.ordersKnown()
                ? "No submitted orders." : "Orders are unavailable for this position."));
        unavailable.setText(position.board() == null ? "Board unavailable\n" + position.boardError() : "");
        unavailable.setVisible(position.board() == null);
        positionText.setText(activeDocument().branchOrigin()
                .map(origin -> branchDescription(origin) + "\n\n").orElse("") + describe(position));
        first.setDisable(currentIndex() == firstIndex());
        previous.setDisable(currentIndex() == firstIndex());
        next.setDisable(currentIndex() == turnCount() - 1);
        last.setDisable(currentIndex() == turnCount() - 1);
        play.setDisable(turnCount() - firstIndex() < 2);
        updateStatus();
        if (selectedProvince != null)
            inspect(selectedProvince);
        editHistory.endGroup();
        rememberEditView();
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
            text.text("No annotations supplied.");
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
        status.setText("Position " + (currentIndex() - firstIndex() + 1) + " of " + (turnCount() - firstIndex())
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
                .append("Pink arrows mark retreats; other arrows use their nation's color.\n");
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
        if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".project.json")) {
            if (filter.round() != null || filter.seed() != null)
                throw new IllegalArgumentException("Round and seed filters apply only to training directories.");
            openProject(path, true);
        } else if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sandbox.json")) {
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
        background(message, action, success, true);
    }

    private <T> void background(String message, Callable<T> action, Consumer<T> success, boolean selectCurrentOnFailure) {
        if (busy.get())
            throw new IllegalStateException("Another file or database operation is still running");
        pause();
        editHistory.endGroup();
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
            recordEdit(message);
        });
        task.setOnFailed(event -> {
            busy.set(false);
            if (selectCurrentOnFailure && current != null)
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
        if (!busy.get() && current != null && index >= firstIndex() && index < turnCount())
            tree.getSelectionModel().select(phaseItem(current.getParent(), index));
    }

    private void togglePlayback() {
        if (busy.get())
            return;
        if (playback.getStatus() == Timeline.Status.RUNNING) {
            pause();
        } else if (turnCount() - firstIndex() > 1) {
            if (currentIndex() == turnCount() - 1)
                go(firstIndex());
            play.setText("Pause");
            playback.play();
        }
    }

    private void pause() {
        playback.stop();
        play.setText("Play");
    }

    private int currentIndex() { return activeDocument() == null ? 0 : session.turn(activeDocument()); }
    private int firstIndex() { return activeDocument() == null ? 0 : activeDocument().firstTurn(); }
    private int turnCount() { return activeDocument() == null ? 0 : activeDocument().history().positions().size(); }
    private GameHistory.Position position() {
        return Objects.requireNonNull(phaseDocument(), "No game selected").history().positions().get(currentIndex());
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
        if (undoShortcuts != null)
            undoShortcuts.close();
        if (theme != null)
            theme.close();
        if (map != null)
            map.showAnnotations(Map.of());
        if (loading != null)
            loading.cancel();
    }

}