package ui.fx;

import domain.Nation;
import javafx.collections.ListChangeListener;
import javafx.scene.paint.Color;
import javafx.stage.PopupWindow;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

/** Window-scoped palettes for the viewer and its owned dialogs and popups. */
final class ViewerTheme implements AutoCloseable {
    private static final String LIGHT = stylesheet(false);
    private static final String DARK = stylesheet(true);
    private final Stage owner;
    private boolean dark;
    private final ListChangeListener<Window> windows = change -> {
        while (change.next())
            for (Window window : change.getAddedSubList())
                apply(window);
    };

    ViewerTheme(Stage owner) {
        this.owner = Objects.requireNonNull(owner);
        Window.getWindows().addListener(windows);
        apply(owner);
    }

    void setDark(boolean dark) {
        this.dark = dark;
        apply(owner);
        Window.getWindows().forEach(this::apply);
    }

    private void apply(Window window) {
        Window ancestor = window;
        while (ancestor != null && ancestor != owner)
            ancestor = switch (ancestor) {
                case Stage stage -> stage.getOwner();
                case PopupWindow popup -> popup.getOwnerWindow();
                default -> null;
            };
        if (ancestor == null || window.getScene() == null)
            return;
        var styles = window.getScene().getStylesheets();
        String selected = dark ? DARK : LIGHT;
        int previous = styles.indexOf(dark ? LIGHT : DARK);
        if (previous >= 0)
            styles.set(previous, selected);
        else if (!styles.contains(selected))
            styles.add(selected);
    }

    @Override public void close() {
        Window.getWindows().removeListener(windows);
    }

    private static String stylesheet(boolean dark) {
        String palette = dark ? """
                -fx-base: #30343b;
                -fx-background: #25282e;
                -fx-control-inner-background: #1d2026;
                -fx-control-inner-background-alt: #242830;
                -fx-text-base-color: #e6e8ed;
                -fx-text-background-color: #e6e8ed;
                -fx-light-text-color: #e6e8ed;
                -fx-mid-text-color: #c0c6d0;
                -fx-accent: #344960;
                -fx-focus-color: #8ab4ed;
                -fx-faint-focus-color: #8ab4ed33;
                -fx-selection-bar: #344960;
                -fx-selection-bar-non-focused: #2b3747;
                -fx-selection-bar-text: #f5f6fa;
                -viewer-text: #e6e8ed;
                -viewer-note-description: #e6e8ed;
                -viewer-error: #ff9e9e;
                -viewer-paper: #302e25;
                -viewer-paper-heading: #eee5c7;
                -viewer-paper-muted: #c9c1a7;
                -viewer-tooltip: #383528;
                -viewer-symbol-base: #3a404a;
                -viewer-bubble-text: #f2f3f5;
                -viewer-bubble-selection: #aacfff;
                """ : """
                -fx-base: #d4d0c8;
                -fx-accent: #000080;
                -fx-focus-color: #000080;
                -fx-selection-bar: #dce8f8;
                -fx-selection-bar-non-focused: #edf2f7;
                -fx-selection-bar-text: #202020;
                -viewer-text: #202020;
                -viewer-note-description: #000000;
                -viewer-error: #a00000;
                -viewer-paper: #f5f0d9;
                -viewer-paper-heading: #403d2c;
                -viewer-paper-muted: #595441;
                -viewer-tooltip: #fffde7;
                -viewer-symbol-base: #f8f8f8;
                -viewer-bubble-text: #24313c;
                -viewer-bubble-selection: #486e98;
                """;
        StringBuilder css = new StringBuilder(".root {\n")
                .append("-fx-font-family: 'SansSerif'; -fx-font-size: 12px;\n")
                .append(palette).append("""
                -viewer-bubble: -viewer-paper;
                -viewer-bubble-border: -viewer-paper-muted;
                }
                """).append("""
                .diplomacy-text > Text { -fx-fill: -viewer-text; }
                .diplomacy-scroll {
                    -fx-background: -fx-control-inner-background;
                    -fx-background-color: -fx-control-inner-background;
                }
                .viewer-error { -fx-text-fill: -viewer-error; }
                .symbol-button { -fx-base: -viewer-symbol-base; }
                .diplomacy-tooltip {
                    -fx-background-color: -viewer-tooltip;
                    -fx-text-fill: -viewer-text;
                    -fx-padding: 6;
                }
                .annotation-scroll {
                    -fx-background: -viewer-tooltip;
                    -fx-background-color: -viewer-tooltip;
                }
                #press-ledger, #public-press-ledger { -fx-background-color: -viewer-paper; }
                #press-threads, #press-messages, #public-press-messages {
                    -fx-control-inner-background: -viewer-paper;
                    -fx-control-inner-background-alt: -viewer-paper;
                    -fx-background-color: -viewer-paper;
                }
                #press-heading, #public-press-heading {
                    -fx-font-weight: bold;
                    -fx-text-fill: -viewer-paper-heading;
                }
                #press-summary { -fx-text-fill: -viewer-paper-muted; }
                .press-cell { -fx-background-color: -viewer-paper; -fx-padding: 6 8; }
                .press-address { -fx-font-weight: bold; -fx-text-fill: -viewer-bubble-text; }
                .press-bubble {
                    -fx-background-color: -viewer-bubble;
                    -fx-background-radius: 12;
                    -fx-border-color: -viewer-bubble-border;
                    -fx-border-radius: 12;
                    -fx-border-width: 1;
                }
                .press-cell:selected .press-bubble {
                    -fx-border-color: -viewer-bubble-selection;
                    -fx-border-width: 2;
                }
                .press-tail { -fx-fill: -viewer-bubble; }
                """);
        for (Nation nation : Nation.values()) {
            Color color = DiplomacyMap.color(nation);
            Color ink = dark ? color.interpolate(Color.WHITE, 0.7) : color;
            String name = nation.name().toLowerCase(Locale.ROOT);
            css.append(".diplomacy-text > .nation-").append(name)
                    .append(" { -fx-fill: ").append(cssColor(ink)).append("; }\n");
            Color bubble = dark ? color.interpolate(Color.web("#30343b"), 0.78)
                    : color.interpolate(Color.WHITE, 0.8);
            Color border = color.interpolate(Color.WHITE, dark ? 0.35 : 0.5);
            css.append(".press-nation-").append(name).append(" { -viewer-bubble: ")
                    .append(cssColor(bubble)).append("; -viewer-bubble-border: ").append(cssColor(border)).append("; }\n");
        }
        for (MoveNotes.Symbol symbol : MoveNotes.Symbol.values()) {
            Color color = Color.web(symbol.color());
            Color ink = dark ? color.interpolate(Color.WHITE, 0.7) : color;
            css.append(".diplomacy-text > .symbol-").append(symbol.name().toLowerCase(Locale.ROOT))
                    .append(" { -fx-fill: ").append(cssColor(ink)).append("; }\n");
        }
        css.append(".diplomacy-text > .annotation-note.symbol-description "
                + "{ -fx-fill: -viewer-note-description; }\n");
        // Embed the stylesheet so copy-paste installations need no separate resource setup.
        return "data:text/css;base64," + Base64.getEncoder()
                .encodeToString(css.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String cssColor(Color color) {
        return "rgb(" + color.getRed() * 100 + "%, " + color.getGreen() * 100 + "%, "
                + color.getBlue() * 100 + "%)";
    }
}
