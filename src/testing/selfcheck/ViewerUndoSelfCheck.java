package testing.selfcheck;

import domain.*;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.*;
import ui.fx.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Run with JavaFX and a display, or under xvfb-run on Linux. */
public final class ViewerUndoSelfCheck {
    private static Stage stage;
    private static DipToolViewer viewer;
    private static int assertions;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("viewer-undo-gui-");
        Thread application = new Thread(() -> Application.launch(DipToolViewer.class));
        application.start();
        try {
            stage = await(() -> Window.getWindows().stream().filter(Stage.class::isInstance)
                    .map(Stage.class::cast).filter(window -> window.getScene() != null
                            && window.getScene().lookup("#games") != null).findFirst().orElse(null));
            fx(() -> {
                Platform.setImplicitExit(false);
                var handler = menu("sandbox-duplicate").getOnAction();
                var owner = Arrays.stream(handler.getClass().getDeclaredFields())
                        .filter(field -> field.getType() == DipToolViewer.class).findFirst().orElseThrow();
                owner.setAccessible(true);
                viewer = (DipToolViewer) owner.get(handler);
                field("map", DiplomacyMap.class).requestFocus();
                check(menu("viewer-undo").isDisable() && menu("viewer-redo").isDisable(),
                        "Startup data became an undoable edit");
                return null;
            });
            EditableGameDocument source = fx(() -> (EditableGameDocument) session().selected().orElseThrow());
            fx(() -> {
                input(Province.Par);
                check(menu("viewer-undo").isDisable(), "Selecting an order origin created undo history");
                input(Province.Bur);
                check(source.position().orders().size() == 1 && !menu("viewer-undo").isDisable(),
                        "An entered order did not become undoable");
                key(KeyCode.Z, false);
                check(source.position().orders().isEmpty() && orders().getItems().isEmpty()
                                && source.origin() == null && !source.dirty(),
                        "Ctrl+Z failed to restore the initial order state");
                ((CheckMenuItem) menu("viewer-dark-mode")).setSelected(true);
                check(!menu("viewer-redo").isDisable(), "A display option cleared redo");
                key(KeyCode.Z, true);
                check(source.position().orders().size() == 1, "Ctrl+Shift+Z failed to redo an order");
                key(KeyCode.Z, false);
                key(KeyCode.Y, false);
                check(source.position().orders().size() == 1, "Ctrl+Y failed to redo an order");
                orders().getSelectionModel().selectFirst();
                ((ToggleButton) stage.getScene().lookup("#move-symbol-good")).fire();
                check(!source.annotations().marks().isEmpty(), "Symbol fixture did not edit the document");
                key(KeyCode.Z, false);
                check(source.annotations().marks().isEmpty() && !source.position().orders().isEmpty(),
                        "Undoing a symbol also undid its order");
                key(KeyCode.Y, false);
                check(!source.annotations().marks().isEmpty(), "Redo lost the chess annotation");
                return null;
            });
            Path file = root.resolve("sandbox.sandbox.json");
            fx(() -> { source.save(file); call("documentChanged", new Class<?>[]{GameDocument.class}, source); return null; });
            String bytes = Files.readString(file);
            fx(() -> {
                key(KeyCode.Z, false);
                check(source.dirty(), "Undo incorrectly restored an obsolete standalone save baseline");
                key(KeyCode.Y, false);
                check(!source.dirty() && source.file().equals(file), "Redo failed to return to the saved baseline");
                return null;
            });
            check(Files.readString(file).equals(bytes), "Undo/redo overwrote the sandbox file");
            verifyTransientText(source);
            verifyNotes(source);
            verifyPress(source);
            verifyPublicPress(source);
            adjudicate();
            fx(() -> {
                check(source.history().positions().size() == 2, "Adjudication fixture did not advance");
                key(KeyCode.Z, false);
                check(source.history().positions().size() == 1 && session().turn(source) == 0
                                && !source.position().orders().isEmpty(),
                        "Undo adjudication lost orders or selected a nonexistent phase");
                key(KeyCode.Y, false);
                check(source.history().positions().size() == 2 && session().turn(source) == 1,
                        "Redo adjudication did not restore the continuing phase");
                TabPane tabs = field("details", TabPane.class);
                tabs.getSelectionModel().select(tabs.getTabs().stream()
                        .filter(tab -> "public-press-tab".equals(tab.getId())).findFirst().orElseThrow());
                stage.getScene().getRoot().applyCss();
                stage.getScene().getRoot().layout();
                check(publicMessages().getItems().isEmpty(), "Advancing retained the previous phase's broadcasts");
                select(source, 0);
                check(publicMessages().getItems().size() == 1, "Returning to a phase lost its broadcasts");
                input(Province.Par); input(Province.Par);
                return null;
            });
            adjudicate();
            EditableGameDocument branch = fx(() -> (EditableGameDocument) session().selected().orElseThrow());
            fx(() -> {
                check(branch != source && session().documents().size() == 2, "Historical adjudication did not branch");
                key(KeyCode.Z, false);
                check(session().documents().equals(List.of(source)) && source.canAdjudicate(0)
                                && source.phaseView(0) != source && session().turn(source) == 0,
                        "Undo branching failed to restore its pending draft and source selection");
                key(KeyCode.Y, false);
                check(session().find(branch.id()).orElseThrow() == branch
                                && session().branchSource(branch).orElseThrow() == source
                                && source.phaseView(0) == source,
                        "Redo recreated a different branch or retained a promoted draft");
                select(source, 0);
                input(Province.Par); input(Province.Par);
                return null;
            });
            Platform.runLater(() -> button("sandbox-discard-draft").fire());
            confirm(ButtonType.OK);
            fx(() -> {
                check(source.phaseView(0) == source, "Discard did not remove the draft");
                key(KeyCode.Z, false);
                check(source.canAdjudicate(0), "Undo discard lost historical orders");
                key(KeyCode.Y, false);
                check(source.phaseView(0) == source, "Redo discard restored a stale phase editor");
                return null;
            });
            verifyPackages(source, branch);
            Path project = root.resolve("undo.project.json");
            fx(() -> {
                call("writeProject", new Class<?>[]{Path.class, Runnable.class}, project, (Runnable) () -> {});
                return null;
            });
            await(() -> !busy() ? stage : null);
            fx(() -> {
                check(!dirty(), "Saved project remained dirty");
                source.rename("Undoable rename");
                call("documentChanged", new Class<?>[]{GameDocument.class}, source);
                key(KeyCode.Z, false);
                check(!dirty() && source.title().equals("Sandbox 1"), "Undo rename did not restore the project baseline");
                key(KeyCode.Y, false);
                check(dirty() && source.title().equals("Undoable rename"), "Redo rename did not dirty project data");
                call("openProject", new Class<?>[]{Path.class, boolean.class}, project, true);
                return null;
            });
            await(() -> !busy() ? stage : null);
            fx(() -> {
                field("map", DiplomacyMap.class).requestFocus();
                check(menu("viewer-undo").isDisable() && menu("viewer-redo").isDisable() && !dirty(),
                        "Opening a project retained history from the previous workspace");
                return null;
            });
            System.out.println("ViewerUndoSelfCheck passed: " + assertions + " assertions.");
        } finally {
            fx(() -> {
                for (Window window : List.copyOf(Window.getWindows()).reversed())
                    window.hide();
                return null;
            });
            Platform.exit();
            application.join(10000);
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(path);
            }
        }
    }

    private static void verifyNotes(EditableGameDocument source) throws Exception {
        fx(() -> {
            field("details", TabPane.class).getSelectionModel().select(2);
            ((TabPane) stage.getScene().lookup("#annotation-sections")).getSelectionModel().selectLast();
            stage.getScene().getRoot().applyCss();
            stage.getScene().getRoot().layout();
            ((TextArea) stage.getScene().lookup("#game-notes")).requestFocus();
            return null;
        });
        fx(() -> {
            TextArea editor = (TextArea) stage.getScene().lookup("#game-notes");
            editor.appendText("First ");
            editor.appendText("note");
            check(source.annotations().gameNote().equals("First note"), "Notes were not recorded");
            key(KeyCode.Z, false);
            check(source.annotations().gameNote().isEmpty() && editor.getText().isEmpty(),
                    "Undo did not group continuous note typing");
            key(KeyCode.Y, false);
            check(source.annotations().gameNote().equals("First note") && editor.getText().equals("First note")
                            && editor.getCaretPosition() == editor.getLength(),
                    "Redo lost the grouped note");
            editor.appendText(" edited");
            key(KeyCode.Z, false);
            check(source.annotations().gameNote().equals("First note"), "Typing after redo merged with an older action");
            editor.appendText(" replacement");
            check(menu("viewer-redo").isDisable(), "New note text left a stale redo chain");
            field("map", DiplomacyMap.class).requestFocus();
            key(KeyCode.Z, false);
            check(source.annotations().gameNote().equals("First note"), "Leaving a text editor lost its undo");
            field("map", DiplomacyMap.class).requestFocus();
            field("busy", BooleanProperty.class).set(true);
            key(KeyCode.Z, false);
            check(source.annotations().gameNote().equals("First note") && menu("viewer-undo").isDisable(),
                    "Undo ran while a background operation was busy");
            field("busy", BooleanProperty.class).set(false);
            return null;
        });
    }

    private static void verifyTransientText(EditableGameDocument source) throws Exception {
        TextField text = fx(() -> {
            TextField field = new TextField();
            field("sandboxBar", javafx.scene.layout.HBox.class).getChildren().add(field);
            field.requestFocus();
            return field;
        });
        fx(() -> {
            var before = source.editState();
            text.appendText("Search");
            key(KeyCode.Z, false);
            check(text.getText().isEmpty() && before.equals(source.editState()),
                    "Local text undo modified game data");
            key(KeyCode.Z, true);
            check(text.getText().equals("Search"), "Transient field Ctrl+Shift+Z failed");
            key(KeyCode.Z, false);
            key(KeyCode.Y, false);
            check(text.getText().equals("Search"), "Transient field Ctrl+Y failed");
            text.clear();
            key(KeyCode.Z, false);
            key(KeyCode.Z, false);
            key(KeyCode.Z, false);
            check(before.equals(source.editState()), "Exhausting local text undo fell through to workspace undo");
            field("sandboxBar", javafx.scene.layout.HBox.class).getChildren().remove(text);
            field("map", DiplomacyMap.class).requestFocus();
            return null;
        });
    }

    private static void verifyPress(EditableGameDocument source) throws Exception {
        fx(() -> {
            TabPane tabs = field("details", TabPane.class);
            tabs.getSelectionModel().select(tabs.getTabs().stream()
                    .filter(tab -> "press-tab".equals(tab.getId())).findFirst().orElseThrow());
            return null;
        });
        Platform.runLater(() -> button("press-new-thread").fire());
        await(() -> dialog() != null ? stage : null);
        fx(() -> {
            @SuppressWarnings("unchecked")
            ComboBox<Nation> sender = (ComboBox<Nation>) dialog().lookup("#press-sender");
            sender.setValue(Nation.FRANCE);
            ((CheckBox) dialog().lookup("#press-to-russia")).setSelected(true);
            TextArea text = (TextArea) dialog().lookup("#press-text");
            text.requestFocus();
            text.appendText("Message");
            send(text, KeyCode.Z, false);
            check(text.getText().isEmpty() && !source.position().orders().isEmpty(),
                    "Dialog-local Ctrl+Z changed underlying workspace data");
            send(text, KeyCode.Z, true);
            check(text.getText().equals("Message"), "Dialog Ctrl+Shift+Z failed");
            send(text, KeyCode.Z, false);
            send(text, KeyCode.Y, false);
            check(text.getText().equals("Message"), "Dialog Ctrl+Y failed");
            ((Button) dialog().lookupButton(ButtonType.OK)).fire();
            return null;
        });
        await(() -> dialog() == null ? stage : null);
        fx(() -> {
            check(source.annotations().press(0).size() == 1, "Press was not added");
            field("map", DiplomacyMap.class).requestFocus();
            key(KeyCode.Z, false);
            check(source.annotations().press(0).isEmpty(), "Undo press failed");
            key(KeyCode.Y, false);
            check(source.annotations().press(0).size() == 1
                            && ((ListView<?>) stage.getScene().lookup("#press-threads")).getItems().size() == 1,
                    "Redo failed to rebuild conversation threads");
            return null;
        });
    }

    private static void verifyPublicPress(EditableGameDocument source) throws Exception {
        fx(() -> {
            TabPane tabs = field("details", TabPane.class);
            int index = tabs.getTabs().indexOf(tabs.getTabs().stream()
                    .filter(tab -> "press-tab".equals(tab.getId())).findFirst().orElseThrow());
            check("public-press-tab".equals(tabs.getTabs().get(index + 1).getId()),
                    "Public Press is not next to Press");
            tabs.getSelectionModel().select(index + 1);
            stage.getScene().getRoot().applyCss();
            stage.getScene().getRoot().layout();
            check(publicMessages().getItems().isEmpty()
                            && stage.getScene().lookup("#public-press-threads") == null
                            && stage.getScene().lookup("#public-press-protagonist") == null
                            && stage.getScene().lookup("#public-press-summary") == null,
                    "Public Press leaked private messages or displayed unnecessary controls");
            return null;
        });
        Platform.runLater(() -> button("public-press-add").fire());
        await(() -> dialog() != null ? stage : null);
        fx(() -> {
            check(dialog().lookup("#public-press-to-russia") == null
                            && dialog().lookup("#public-press-addressing") == null,
                    "Broadcast editor requires private recipients");
            ((Button) dialog().lookupButton(ButtonType.OK)).fire();
            check(!((Label) dialog().lookup("#public-press-error")).getText().isBlank(),
                    "Invalid broadcast closed without an error");
            @SuppressWarnings("unchecked")
            ComboBox<Nation> sender = (ComboBox<Nation>) dialog().lookup("#public-press-sender");
            sender.setValue(Nation.FRANCE);
            ((TextArea) dialog().lookup("#public-press-text")).setText("Public message.");
            ((Button) dialog().lookupButton(ButtonType.OK)).fire();
            return null;
        });
        await(() -> dialog() == null ? stage : null);
        fx(() -> {
            check(publicMessages().getItems().size() == 1 && publicMessages().getItems().getFirst().broadcast()
                            && source.annotations().publicPress().messages().size() == 1,
                    "Adding public press failed to record a broadcast");
            field("map", DiplomacyMap.class).requestFocus();
            key(KeyCode.Z, false);
            check(publicMessages().getItems().isEmpty() && source.annotations().press(0).size() == 1,
                    "Undo public press removed the private exchange");
            key(KeyCode.Y, false);
            check(publicMessages().getItems().size() == 1, "Redo did not refresh public press");
            publicMessages().getSelectionModel().selectFirst();
            return null;
        });
        Platform.runLater(() -> button("public-press-edit").fire());
        await(() -> dialog() != null ? stage : null);
        fx(() -> {
            ((TextArea) dialog().lookup("#public-press-text")).setText("Revised public message.");
            ((Button) dialog().lookupButton(ButtonType.OK)).fire();
            return null;
        });
        await(() -> dialog() == null ? stage : null);
        Platform.runLater(() -> {
            try {
                PressPane pane = field("publicPress", PressPane.class);
                var edit = PressPane.class.getDeclaredMethod("editAnnotation",
                        MoveNotes.Press.class, int.class, int.class, MoveNotes.PressAnnotation.class);
                edit.setAccessible(true);
                edit.invoke(pane, publicMessages().getItems().getFirst(), 0, 7, null);
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });
        await(() -> dialog() != null ? stage : null);
        fx(() -> {
            ((TextArea) dialog().lookup("#public-press-annotation-text")).setText("Public annotation");
            @SuppressWarnings("unchecked")
            ComboBox<MoveNotes.PressColor> color =
                    (ComboBox<MoveNotes.PressColor>) dialog().lookup("#public-press-annotation-color");
            color.setValue(MoveNotes.PressColor.VIOLET);
            ((Button) dialog().lookupButton(ButtonType.OK)).fire();
            return null;
        });
        await(() -> dialog() == null ? stage : null);
        fx(() -> {
            var message = publicMessages().getItems().getFirst();
            check(message.text().equals("Revised public message.") && message.broadcast()
                            && message.annotations().getFirst().color() == MoveNotes.PressColor.VIOLET,
                    "Public press edit or annotation lost the broadcast audience or color");
            field("map", DiplomacyMap.class).requestFocus();
            key(KeyCode.Z, false);
            check(publicMessages().getItems().getFirst().annotations().isEmpty(),
                    "Undo public annotation failed");
            key(KeyCode.Y, false);
            check(publicMessages().getItems().getFirst().annotations().size() == 1,
                    "Redo public annotation failed");
            publicMessages().getSelectionModel().selectFirst();
            return null;
        });
        Platform.runLater(() -> button("public-press-delete").fire());
        confirm(ButtonType.YES);
        fx(() -> {
            check(publicMessages().getItems().isEmpty() && source.annotations().press(0).size() == 1,
                    "Deleting a broadcast affected private press");
            field("map", DiplomacyMap.class).requestFocus();
            key(KeyCode.Z, false);
            check(publicMessages().getItems().getFirst().annotations().size() == 1,
                    "Undo delete did not restore the annotated broadcast");
            TabPane tabs = field("details", TabPane.class);
            tabs.getSelectionModel().select(tabs.getTabs().stream()
                    .filter(tab -> "press-tab".equals(tab.getId())).findFirst().orElseThrow());
            stage.getScene().getRoot().applyCss();
            stage.getScene().getRoot().layout();
            check(((ListView<?>) stage.getScene().lookup("#press-messages")).getItems().size() == 1,
                    "A broadcast appeared in private Press");
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private static ListView<MoveNotes.Press> publicMessages() {
        return (ListView<MoveNotes.Press>) stage.getScene().lookup("#public-press-messages");
    }

    private static void verifyPackages(EditableGameDocument source, EditableGameDocument branch) throws Exception {
        fx(() -> {
            call("createPackage", new Class<?>[]{String.class}, "Analysis");
            call("recordEdit", new Class<?>[]{String.class}, "Create package");
            key(KeyCode.Z, false);
            check(tree().getRoot().getChildren().size() == 1, "Undo package creation failed");
            key(KeyCode.Y, false);
            var folder = tree().getRoot().getChildren().getLast();
            select(source, 0);
            var game = tree().getSelectionModel().getSelectedItem().getParent();
            call("moveToPackage", new Class<?>[]{TreeItem.class, TreeItem.class}, game, folder);
            check(game.getParent() == folder, "Move fixture failed");
            key(KeyCode.Z, false);
            check(tree().getSelectionModel().getSelectedItem().getParent().getParent()
                            == tree().getRoot().getChildren().getFirst()
                            && session().branchSource(branch).orElseThrow() == source,
                    "Undo package movement broke source/branch placement");
            key(KeyCode.Y, false);
            check(session().documents().equals(List.of(source, branch)), "Restoration reordered open documents");
            call("renamePackage", new Class<?>[]{TreeItem.class, String.class},
                    tree().getRoot().getChildren().getLast(), "Renamed");
            key(KeyCode.Z, false);
            check(tree().getRoot().getChildren().getLast().getValue().toString().equals("Analysis"),
                    "Undo package rename failed");
            select(branch, 1);
            return null;
        });
        Platform.runLater(() -> {
            try { call("closeGame", new Class<?>[]{TreeItem.class}, tree().getSelectionModel().getSelectedItem().getParent()); }
            catch (Exception exception) { throw new RuntimeException(exception); }
        });
        await(() -> dialog() != null ? stage : null);
        fx(() -> {
            ButtonType discard = dialog().getButtonTypes().stream()
                    .filter(button -> button.getText().equals("Discard")).findFirst().orElseThrow();
            ((Button) dialog().lookupButton(discard)).fire();
            return null;
        });
        await(() -> dialog() == null ? stage : null);
        fx(() -> {
            check(session().find(branch.id()).isEmpty(), "Closing branch did not remove it");
            key(KeyCode.Z, false);
            check(session().find(branch.id()).orElseThrow() == branch
                            && session().branchSource(branch).orElseThrow() == source,
                    "Undo close lost branch identity or source links");
            key(KeyCode.Y, false);
            check(session().find(branch.id()).isEmpty(), "Redo close failed");
            key(KeyCode.Z, false);
            return null;
        });
    }

    private static void adjudicate() throws Exception {
        Platform.runLater(() -> button("sandbox-adjudicate").fire());
        confirm(ButtonType.OK);
        await(() -> !busy() ? stage : null);
    }

    private static void confirm(ButtonType choice) throws Exception {
        await(() -> dialog() != null ? stage : null);
        fx(() -> { ((Button) dialog().lookupButton(choice)).fire(); return null; });
        await(() -> dialog() == null ? stage : null);
    }
    private static void key(KeyCode code, boolean shift) {
        Node target = stage.getScene().getFocusOwner();
        send(target == null ? stage.getScene().getRoot() : target, code, shift);
    }
    private static void send(Node target, KeyCode code, boolean shift) {
        Event.fireEvent(target, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, true, false, false));
    }
    private static void input(Province province) throws Exception {
        call("inputSandboxOrder", new Class<?>[]{DiplomacyMap.OrderInput.class},
                new DiplomacyMap.OrderInput(province, true, false));
    }
    private static void select(GameDocument document, int turn) throws Exception {
        call("selectDocumentPhase", new Class<?>[]{GameDocument.class, int.class}, document, turn);
    }
    private static Button button(String id) { return (Button) stage.getScene().lookup("#" + id); }
    private static MenuItem menu(String id) {
        return ((MenuBar) stage.getScene().lookup(".menu-bar")).getMenus().stream()
                .flatMap(menu -> menu.getItems().stream()).filter(item -> id.equals(item.getId()))
                .findFirst().orElseThrow();
    }
    private static DialogPane dialog() {
        return Window.getWindows().stream().filter(Window::isShowing).map(Window::getScene)
                .filter(Objects::nonNull).map(scene -> scene.getRoot()).filter(DialogPane.class::isInstance)
                .map(DialogPane.class::cast).findFirst().orElse(null);
    }
    @SuppressWarnings("unchecked")
    private static TreeView<Object> tree() throws Exception { return field("tree", TreeView.class); }
    @SuppressWarnings("unchecked")
    private static TableView<game.record.GameHistory.Submission> orders() throws Exception {
        return field("orders", TableView.class);
    }
    private static ViewerSession session() throws Exception { return field("session", ViewerSession.class); }
    private static boolean busy() throws Exception { return field("busy", BooleanProperty.class).get(); }
    private static boolean dirty() throws Exception { return (boolean) call("projectDirty", new Class<?>[]{}); }
    private static <T> T field(String name, Class<T> type) throws Exception {
        var field = DipToolViewer.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(viewer));
    }
    private static Object call(String name, Class<?>[] types, Object... args) throws Exception {
        var method = DipToolViewer.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(viewer, args);
    }
    private static <T> T fx(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(25, TimeUnit.SECONDS);
    }
    private static <T> T await(Callable<T> action) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < until) {
            try {
                T result = fx(action);
                if (result != null)
                    return result;
            } catch (IllegalStateException exception) {
                if (!exception.getMessage().contains("Toolkit not initialized"))
                    throw exception;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("UI did not become ready");
    }
    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition)
            throw new AssertionError(message);
    }
}
