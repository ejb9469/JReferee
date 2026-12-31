package testing.selfcheck;

import domain.Nation;
import domain.Province;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.LinearGradient;
import javafx.scene.text.Text;
import javafx.stage.Stage;
import javafx.stage.Window;
import ui.fx.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Run with JavaFX and a display, or under xvfb-run on Linux. */
public final class ViewerThemeSelfCheck {
    private static Stage stage;
    private static DipToolViewer viewer;
    private static int assertions;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("viewer-theme-");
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
                String clean = snapshot().stateKey();
                setDark(true);
                check(!dirty() && snapshot().stateKey().equals(clean),
                        "Changing the theme dirtied a new project");
                setDark(false);
                check(!dirty() && snapshot().stateKey().equals(clean),
                        "Restoring light mode changed project data");
                return null;
            });
            Sandbox sandbox = Sandbox.createBlank("Theme fixture");
            sandbox.click(Province.Par); sandbox.click(Province.Bur);
            String order = MoveNotes.key(sandbox.orderAt(Province.Par));
            sandbox.annotations().setSymbol(0, List.of(order), MoveNotes.Symbol.BLUNDER);
            sandbox.annotations().put(new MoveNotes.Note(UUID.randomUUID(), 0, List.of(order), "Map note"));
            for (Nation nation : Nation.values())
                sandbox.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 0, nation,
                        Arrays.stream(Nation.values()).filter(other -> other != nation).toList(),
                        "Message from " + DiplomacyText.countryName(nation)));
            for (Nation nation : Nation.values())
                sandbox.annotations().putPress(MoveNotes.Press.broadcast(UUID.randomUUID(), 0, nation,
                        "Broadcast from " + DiplomacyText.countryName(nation)));
            fx(() -> { viewer.addSandbox(sandbox); return null; });
            String content = fx(() -> snapshot().stateKey());
            int[] board = fx(() -> pixels(field("map", DiplomacyMap.class).snapshotBoard()));
            fx(() -> {
                DiplomacyText text = field("orderText", DiplomacyText.class);
                text.selectRange(0, 5);
                String selection = text.getSelectedText();
                String wording = text.getText();
                setDark(true);
                check(text.getSelectedText().equals(selection) && text.getText().equals(wording),
                        "The theme rebuilt text or changed its selection");
                check(snapshot().stateKey().equals(content), "Theme changes altered sandbox data");
                check(Arrays.equals(board, pixels(field("map", DiplomacyMap.class).snapshotBoard())),
                        "The UI theme changed map colors or board exports");
                checkDarkText(text);
                check(luminance(background((Region) text.getParent().getParent())) < 0.15,
                        "Order text retained its white scrolling surface");
                for (Tab tab : field("details", TabPane.class).getTabs()) {
                    field("details", TabPane.class).getSelectionModel().select(tab);
                    layout();
                    check(luminance(background(stage.getScene().getRoot())) < 0.15,
                            "Selecting a detail tab reset the main palette");
                }
                return null;
            });
            verifyPress(true, false);
            verifyPress(true, true);
            fx(() -> {
                stage.getScene().lookup(".chess-annotation").getOnMouseEntered().handle(null);
                return null;
            });
            Tooltip mapNote = await(() -> Window.getWindows().stream().filter(Tooltip.class::isInstance)
                    .map(Tooltip.class::cast).filter(tip -> "Map note".equals(tip.getText()))
                    .findFirst().orElse(null));
            fx(() -> {
                mapNote.getScene().getRoot().applyCss();
                check(luminance(popupBackground(mapNote, ".tooltip")) < 0.15,
                        "Map annotation notes retained the light tooltip palette");
                checkDarkText((DiplomacyText) mapNote.getGraphic());
                mapNote.hide();
                return null;
            });
            verifyOwnedWindows();
            Path project = root.resolve("theme.project.json");
            fx(() -> {
                call("writeProject", new Class<?>[]{Path.class, Runnable.class}, project, (Runnable) () -> {});
                return null;
            });
            await(() -> !field("busy", BooleanProperty.class).get() && project.equals(field("projectFile", Path.class))
                    ? stage : null);
            fx(() -> {
                check(!dirty(), "Saving a dark-mode project left it dirty");
                call("openProject", new Class<?>[]{Path.class, boolean.class}, project, true);
                return null;
            });
            await(() -> !field("busy", BooleanProperty.class).get() ? stage : null);
            fx(() -> {
                layout();
                check(((CheckMenuItem) menu("viewer-dark-mode")).isSelected()
                                && luminance(background(stage.getScene().getRoot())) < 0.15 && !dirty(),
                        "Opening a project replaced the theme or dirtied its data");
                String saved = snapshot().stateKey();
                setDark(false);
                check(!dirty() && snapshot().stateKey().equals(saved)
                                && luminance(background(stage.getScene().getRoot())) > 0.5,
                        "Light mode did not restore the original palette without data edits");
                GameDocument restored = field("session", ViewerSession.class)
                        .find("sandbox:" + sandbox.id()).orElseThrow();
                call("selectDocumentPhase", new Class<?>[]{GameDocument.class, int.class}, restored, 0);
                TabPane tabs = field("details", TabPane.class);
                tabs.getSelectionModel().select(tabs.getTabs().stream()
                        .filter(tab -> "press-tab".equals(tab.getId())).findFirst().orElseThrow());
                layout();
                var ledger = (PressPane) stage.getScene().lookup("#press-ledger");
                check(background(ledger).equals(Color.web("#f5f0d9")), "Light mode lost the off-yellow ledger");
                check(Arrays.equals(board, pixels(field("map", DiplomacyMap.class).snapshotBoard())),
                        "Project restoration or theme toggles changed the standard board");
                for (int index = 0; index < 8; index++)
                    setDark(index % 2 == 0);
                check(stage.getScene().getStylesheets().size() == 1 && !dirty(),
                        "Repeated toggling accumulated stylesheets or dirty state");
                return null;
            });
            verifyPress(false, false);
            verifyPress(false, true);
            check(!Files.readString(project).contains("viewer-dark-mode")
                            && !Files.readString(project).contains("text/css"),
                    "Project persistence included interface theme data");
            System.out.println("ViewerThemeSelfCheck passed: " + assertions + " assertions.");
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

    private static void verifyPress(boolean dark, boolean publicPress) throws Exception {
        String prefix = publicPress ? "public-press-" : "press-";
        fx(() -> {
            TabPane tabs = field("details", TabPane.class);
            tabs.getSelectionModel().select(tabs.getTabs().stream()
                    .filter(tab -> (prefix + "tab").equals(tab.getId())).findFirst().orElseThrow());
            layout();
            var ledger = (PressPane) stage.getScene().lookup("#" + prefix + "ledger");
            check(dark ? luminance(background(ledger)) < 0.15
                            : background(ledger).equals(Color.web("#f5f0d9")),
                    "Press ledger ignored the current theme");
            return null;
        });
        for (int index = 0; index < Nation.values().length; index++) {
            int target = index;
            fx(() -> {
                var messages = (ListView<?>) stage.getScene().lookup("#" + prefix + "messages");
                messages.getSelectionModel().select(target);
                layout();
                messages.scrollTo(target);
                return null;
            });
            ListCell<?> cell = await(() -> {
                layout();
                return stage.getScene().lookup("#" + prefix + "messages").lookupAll(".press-cell").stream()
                        .filter(ListCell.class::isInstance)
                        .map(ListCell.class::cast).filter(item -> !item.isEmpty() && item.getIndex() == target)
                        .findFirst().orElse(null);
            });
            fx(() -> {
                Region bubble = (Region) cell.lookup(".press-bubble");
                Color fill = background(bubble);
                Color nation = DiplomacyMap.color(((MoveNotes.Press) cell.getItem()).sender());
                Color expected = dark ? nation.interpolate(Color.web("#30343b"), 0.78)
                        : nation.interpolate(Color.WHITE, 0.8);
                Label address = (Label) cell.lookup(".press-address");
                check(fill.equals(expected) && contrast((Color) address.getTextFill(), fill) >= 4.5,
                        "Press sender tints or address contrast are incorrect");
                for (Node node : cell.lookupAll(".diplomacy-text > Text"))
                    check(!dark || contrast((Color) ((Text) node).getFill(), fill) >= 4.5,
                            "A press message or nation prefix is unreadable on its bubble");
                check(bubble.getBorder().getStrokes().getFirst().getWidths().getTop() == 2,
                        "Selected press lost its visible outline");
                var tail = (javafx.scene.shape.Polygon) cell.lookup(".press-tail");
                check(tail.getFill().equals(fill), "Speech tail and bubble colors diverged");
                return null;
            });
        }
    }

    private static void verifyOwnedWindows() throws Exception {
        Stage unrelated = fx(() -> {
            Stage window = new Stage();
            window.setScene(new Scene(new VBox(new Label("Independent window")), 220, 80));
            window.show();
            return window;
        });
        TextInputDialog dialog = fx(() -> {
            TextInputDialog input = new TextInputDialog("Edit in dark mode");
            input.initOwner(stage);
            input.setHeaderText("Owned editor");
            input.show();
            input.getDialogPane().applyCss();
            check(luminance(background(input.getDialogPane())) < 0.15
                            && luminance(background(input.getEditor())) < 0.15,
                    "A newly opened dialog retained the light palette");
            return input;
        });
        Tooltip tip = fx(() -> {
            var content = new DiplomacyText.Content().text("Tooltip ");
            for (Nation nation : Nation.values())
                content.country(nation);
            for (MoveNotes.Symbol symbol : MoveNotes.Symbol.values())
                content.symbol(symbol);
            return DiplomacyText.tooltip(content);
        });
        fx(() -> {
            tip.show(dialog.getEditor(), stage.getX() + 30, stage.getY() + 60);
            tip.getScene().getRoot().applyCss();
            check(luminance(popupBackground(tip, ".tooltip")) < 0.15,
                    "Owned tooltip retained its light background");
            checkDarkText((DiplomacyText) tip.getGraphic());
            return null;
        });
        ContextMenu context = fx(() -> new ContextMenu(new MenuItem("Context action")));
        fx(() -> {
            tip.hide();
            context.show(dialog.getEditor(), stage.getX() + 30, stage.getY() + 60);
            context.getScene().getRoot().applyCss();
            check(luminance(popupBackground(context, ".context-menu")) < 0.15,
                    "Owned context menu retained a light background");
            setDark(false);
            dialog.getDialogPane().applyCss();
            context.getScene().getRoot().applyCss();
            check(luminance(background(dialog.getDialogPane())) > 0.5
                            && luminance(popupBackground(context, ".context-menu")) > 0.5,
                    "Existing dialogs and menus did not follow a theme change");
            setDark(true);
            dialog.getDialogPane().applyCss();
            check(luminance(background(dialog.getDialogPane())) < 0.15
                            && unrelated.getScene().getStylesheets().isEmpty(),
                    "The theme leaked into an unrelated window");
            context.hide();
            return null;
        });
        fx(() -> {
            tip.show(dialog.getEditor(), stage.getX() + 30, stage.getY() + 60);
            tip.getScene().getRoot().applyCss();
            checkDarkText((DiplomacyText) tip.getGraphic());
            tip.hide();
            dialog.close();
            unrelated.close();
            return null;
        });
    }

    private static void checkDarkText(DiplomacyText content) {
        for (Node node : content.getChildren())
            if (node instanceof Text text)
                check(contrast((Color) text.getFill(), Color.web("#344960")) >= 4.5,
                        "Dark rich text lost readable contrast: " + text.getText());
    }

    private static void setDark(boolean dark) {
        ((CheckMenuItem) menu("viewer-dark-mode")).setSelected(dark);
        layout();
    }

    private static void layout() {
        stage.getScene().getRoot().applyCss();
        stage.getScene().getRoot().layout();
    }

    private static Color background(Node node) {
        var fills = ((Region) node).getBackground().getFills();
        return switch (fills.getLast().getFill()) {
            case Color color -> color;
            case LinearGradient gradient -> gradient.getStops().getLast().getColor();
            default -> throw new AssertionError("Unexpected background paint");
        };
    }

    private static Color popupBackground(Window window, String selector) {
        return window.getScene().getRoot().lookupAll(selector).stream().filter(Region.class::isInstance)
                .map(Region.class::cast).filter(region -> region.getBackground() != null
                        && !region.getBackground().getFills().isEmpty())
                .map(ViewerThemeSelfCheck::background).findFirst().orElseThrow();
    }

    private static double luminance(Color color) {
        return 0.2126 * linear(color.getRed()) + 0.7152 * linear(color.getGreen())
                + 0.0722 * linear(color.getBlue());
    }

    private static double linear(double channel) {
        return channel <= 0.04045 ? channel / 12.92 : Math.pow((channel + 0.055) / 1.055, 2.4);
    }

    private static double contrast(Color first, Color second) {
        double a = luminance(first), b = luminance(second);
        return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    }

    private static int[] pixels(WritableImage image) {
        int width = (int) image.getWidth(), height = (int) image.getHeight();
        int[] result = new int[width * height];
        image.getPixelReader().getPixels(0, 0, width, height, PixelFormat.getIntArgbInstance(), result, 0, width);
        return result;
    }

    private static MenuItem menu(String id) {
        return ((MenuBar) stage.getScene().lookup(".menu-bar")).getMenus().stream()
                .flatMap(menu -> menu.getItems().stream()).filter(item -> id.equals(item.getId()))
                .findFirst().orElseThrow();
    }

    private static boolean dirty() throws Exception { return (boolean) call("projectDirty", new Class<?>[]{}); }
    private static ViewerProject snapshot() throws Exception {
        return (ViewerProject) call("captureProject", new Class<?>[]{});
    }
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
