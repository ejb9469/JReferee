package ui.fx;

import javafx.collections.ListChangeListener;
import javafx.event.EventHandler;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.TextInputControl;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.PopupWindow;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.util.*;
import java.util.function.Consumer;

/** Consistent redo aliases in the viewer and local text editors in owned windows. */
final class UndoShortcuts implements AutoCloseable {
    private final Stage owner;
    private final Consumer<Boolean> workspace;
    private final Map<Scene, EventHandler<KeyEvent>> handlers = new IdentityHashMap<>();
    private final ListChangeListener<Window> windows = change -> {
        while (change.next()) {
            change.getRemoved().forEach(this::detach);
            change.getAddedSubList().forEach(this::attach);
        }
    };

    UndoShortcuts(Stage owner, Consumer<Boolean> workspace) {
        this.owner = Objects.requireNonNull(owner);
        this.workspace = Objects.requireNonNull(workspace);
        Window.getWindows().addListener(windows);
        attach(owner);
    }

    private void attach(Window window) {
        Window ancestor = window;
        while (ancestor != null && ancestor != owner)
            ancestor = switch (ancestor) {
                case Stage stage -> stage.getOwner();
                case PopupWindow popup -> popup.getOwnerWindow();
                default -> null;
            };
        Scene scene = window.getScene();
        if (ancestor == null || scene == null || handlers.containsKey(scene))
            return;
        EventHandler<KeyEvent> handler = event -> {
            if ((!event.isControlDown() && !event.isShortcutDown()) || event.isAltDown()
                    || !(event.getCode() == KeyCode.Z || event.getCode() == KeyCode.Y && !event.isShiftDown()))
                return;
            boolean redo = event.getCode() == KeyCode.Y || event.isShiftDown();
            if (window == owner) {
                workspace.accept(redo);
            } else {
                for (Node node = scene.getFocusOwner(); node != null; node = node.getParent())
                    if (node instanceof TextInputControl editor) {
                        if (editor.isEditable() && !editor.isDisabled()) {
                            if (redo) editor.redo();
                            else editor.undo();
                        }
                        break;
                    }
            }
            event.consume();
        };
        handlers.put(scene, handler);
        scene.addEventFilter(KeyEvent.KEY_PRESSED, handler);
    }

    private void detach(Window window) {
        Scene scene = window.getScene();
        EventHandler<KeyEvent> handler = handlers.remove(scene);
        if (handler != null)
            scene.removeEventFilter(KeyEvent.KEY_PRESSED, handler);
    }

    @Override public void close() {
        Window.getWindows().removeListener(windows);
        handlers.forEach((scene, handler) -> scene.removeEventFilter(KeyEvent.KEY_PRESSED, handler));
        handlers.clear();
    }
}
