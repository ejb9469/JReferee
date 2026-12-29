package ui.fx;

import contracts.OrderForm;
import domain.Nation;
import domain.Province;
import game.record.GameHistory;
import javafx.animation.PauseTransition;
import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.geometry.Point2D;
import javafx.scene.Group;
import javafx.scene.AccessibleRole;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.paint.Color;
import javafx.scene.shape.Path;
import javafx.scene.shape.StrokeType;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.util.Duration;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Shared, selectable display text for country prefixes and explicit move annotations. */
public final class DiplomacyText extends TextFlow {

    private static final Pattern PREFIX = Pattern.compile(Arrays.stream(Nation.values())
            .map(nation -> Pattern.quote(prefix(nation))).collect(Collectors.joining("|")));
    private record Run(String text, Nation nation, MoveNotes.Symbol symbol) {}

    public static final class Content {
        private final List<Run> runs = new ArrayList<>();

        public Content text(String value) {
            var matcher = PREFIX.matcher(Objects.requireNonNull(value));
            int start = 0;
            while (matcher.find()) {
                plain(value.substring(start, matcher.start()));
                Nation nation = Arrays.stream(Nation.values())
                        .filter(candidate -> prefix(candidate).equals(matcher.group())).findFirst().orElseThrow();
                country(nation);
                start = matcher.end();
            }
            plain(value.substring(start));
            return this;
        }

        private void plain(String value) {
            if (!value.isEmpty())
                runs.add(new Run(value, null, null));
        }

        public Content country(Nation nation) {
            runs.add(new Run(prefix(nation), nation, null));
            return this;
        }

        public Content symbol(MoveNotes.Symbol symbol) {
            runs.add(new Run(Objects.requireNonNull(symbol).text(), null, symbol));
            return this;
        }

        public Content symbolSuffix(MoveNotes.Symbol symbol) {
            if (symbol != null)
                text(" ").symbol(symbol);
            return this;
        }

        public String text() {
            return runs.stream().map(Run::text).collect(Collectors.joining());
        }
    }

    private final Path selection = new Path();
    public record TextAnnotation(int start, int end, String text, MoveNotes.PressColor color) {
        public TextAnnotation(int start, int end, String text) {
            this(start, end, text, MoveNotes.PressColor.GREY);
        }

        public TextAnnotation {
            Objects.requireNonNull(color);
        }
    }
    private record AnnotatedRange(TextAnnotation note, Path underline, Path hit) {}
    private final Group underlines = new Group();
    private final List<AnnotatedRange> annotatedRanges = new ArrayList<>();
    private final PauseTransition hoverDelay = new PauseTransition(Duration.millis(450));
    private final PauseTransition hideDelay = new PauseTransition(Duration.millis(180));
    private Tooltip annotationTooltip;
    private List<TextAnnotation> hovered = List.of();
    private double hoverX, hoverY;
    private Function<Integer, List<MenuItem>> contextActions = index -> List.of();
    private ContextMenu contextMenu;
    private List<Run> displayed = List.of();
    private String text = "";
    private int anchor;
    private int caret;
    private ScrollPane scroller;

    public DiplomacyText() {
        this(true);
    }

    private DiplomacyText(boolean selectable) {
        getStyleClass().add("diplomacy-text");
        setMinWidth(0);
        setLineSpacing(2);
        setAccessibleRole(AccessibleRole.TEXT);
        selection.setManaged(false);
        selection.setMouseTransparent(true);
        selection.setFill(Color.web("#8ab4ed", 0.45));
        selection.setStroke(null);
        underlines.setManaged(false);
        underlines.setMouseTransparent(true);
        getChildren().addAll(selection, underlines);
        hideDelay.setOnFinished(event -> hideAnnotation());
        hoverDelay.setOnFinished(event -> {
            if (!hovered.isEmpty() && getScene() != null && getScene().getWindow() != null
                    && getScene().getWindow().isShowing()) {
                String notes = hovered.stream().map(TextAnnotation::text).collect(Collectors.joining("\n\n"));
                annotationTooltip = tooltip(new Content().text(notes));
                annotationTooltip.setId("press-annotation-tooltip");
                if (annotationTooltip.getGraphic() instanceof DiplomacyText content && content.prefHeight(-1) > 300) {
                    ScrollPane scroll = new ScrollPane(content);
                    scroll.setFitToWidth(true);
                    scroll.setPrefViewportWidth(480);
                    scroll.setPrefViewportHeight(300);
                    scroll.getStyleClass().add("annotation-scroll");
                    annotationTooltip.setGraphic(scroll);
                }
                annotationTooltip.show(this, hoverX + 12, hoverY + 16);
                annotationTooltip.getScene().getRoot().setOnMouseEntered(entered -> hideDelay.stop());
                annotationTooltip.getScene().getRoot().setOnMouseExited(exited -> hideDelay.playFromStart());
            }
        });
        setOnMouseMoved(event -> {
            hideDelay.stop();
            List<TextAnnotation> notes = annotationsAt(sceneToLocal(event.getSceneX(), event.getSceneY()));
            if (!notes.equals(hovered)) {
                hideAnnotation();
                hovered = notes;
                hoverX = event.getScreenX();
                hoverY = event.getScreenY();
                if (!notes.isEmpty())
                    hoverDelay.playFromStart();
            }
        });
        setOnMouseExited(event -> {
            if (annotationTooltip == null)
                hideAnnotation();
            else
                hideDelay.playFromStart();
        });
        sceneProperty().addListener((observable, old, scene) -> hideAnnotation());
        parentProperty().addListener((observable, old, parent) -> hideAnnotation());
        visibleProperty().addListener((observable, old, visible) -> {
            if (!visible) hideAnnotation();
        });
        setFocusTraversable(selectable);
        if (!selectable) {
            setMouseTransparent(true);
            return;
        }
        setOnMousePressed(event -> {
            if (event.getButton() != MouseButton.PRIMARY)
                return;
            hideAnnotation();
            requestFocus();
            int index = getHitInfo(sceneToLocal(event.getSceneX(), event.getSceneY())).getInsertionIndex();
            if (event.getClickCount() >= 3) {
                int start = text.lastIndexOf('\n', Math.max(-1, index - 1)) + 1;
                int end = text.indexOf('\n', index);
                selectRange(start, end < 0 ? text.length() : end);
            } else if (event.getClickCount() == 2) {
                int start = index, end = index;
                while (start > 0 && !Character.isWhitespace(text.charAt(start - 1))) start--;
                while (end < text.length() && !Character.isWhitespace(text.charAt(end))) end++;
                selectRange(start, end);
            } else {
                selectRange(event.isShiftDown() ? anchor : index, index);
            }
            event.consume();
        });
        setOnMouseDragged(event -> {
            if (event.isPrimaryButtonDown()) {
                hideAnnotation();
                selectRange(anchor, getHitInfo(sceneToLocal(event.getSceneX(), event.getSceneY())).getInsertionIndex());
                event.consume();
            }
        });
        setOnKeyPressed(event -> {
            if (event.isShortcutDown() && event.getCode() == KeyCode.A) {
                selectRange(0, text.length());
            } else if (event.isShortcutDown() && event.getCode() == KeyCode.C) {
                copySelection();
            } else {
                int next = switch (event.getCode()) {
                    case LEFT -> caret == 0 ? 0 : text.offsetByCodePoints(caret, -1);
                    case RIGHT -> caret == text.length() ? caret : text.offsetByCodePoints(caret, 1);
                    case HOME -> event.isShortcutDown() ? 0 : text.lastIndexOf('\n', caret - 1) + 1;
                    case END -> {
                        int end = event.isShortcutDown() ? -1 : text.indexOf('\n', caret);
                        yield end < 0 ? text.length() : end;
                    }
                    default -> -1;
                };
                if (next < 0) return;
                selectRange(event.isShiftDown() ? anchor : next, next);
            }
            event.consume();
        });
        setOnContextMenuRequested(event -> {
            hideAnnotation();
            if (contextMenu != null)
                contextMenu.hide();
            int index = event.isKeyboardTrigger() ? selectionStart()
                    : getHitInfo(sceneToLocal(event.getSceneX(), event.getSceneY())).getCharIndex();
            List<MenuItem> items = new ArrayList<>(contextActions.apply(index));
            if (!items.isEmpty())
                items.add(new SeparatorMenuItem());
            MenuItem copy = new MenuItem("Copy");
            copy.setDisable(anchor == caret);
            copy.setOnAction(action -> copySelection());
            MenuItem all = new MenuItem("Select all");
            all.setOnAction(action -> selectRange(0, text.length()));
            MenuItem copyAll = new MenuItem("Copy all");
            copyAll.setOnAction(action -> copy(text));
            items.addAll(List.of(copy, all, copyAll));
            contextMenu = new ContextMenu();
            contextMenu.getItems().setAll(items);
            contextMenu.show(this, event.getScreenX(), event.getScreenY());
            event.consume();
        });
    }

    public void setText(String text) {
        setContent(new Content().text(text));
    }

    public String getText() { return text; }

    public void setContent(Content content) {
        List<Run> runs = List.copyOf(content.runs);
        if (displayed.equals(runs))
            return;
        displayed = runs;
        text = content.text();
        anchor = caret = 0;
        setTextAnnotations(List.of());
        getChildren().setAll(selection, underlines);
        for (Run run : runs) {
            Text node = new Text(run.text());
            boolean bold = run.nation() != null || run.symbol() != null;
            node.setFont(Font.font("Monospaced", bold ? FontWeight.BOLD : FontWeight.NORMAL, 13));
            node.setFill(run.nation() != null ? DiplomacyMap.color(run.nation())
                    : run.symbol() != null ? Color.web(run.symbol().color()) : Color.web("#202020"));
            node.setUserData(run.nation() != null ? run.nation() : run.symbol());
            if (run.nation() != null)
                node.getStyleClass().add("nation-" + run.nation().name().toLowerCase(Locale.ROOT));
            if (run.symbol() != null)
                node.getStyleClass().add("symbol-" + run.symbol().name().toLowerCase(Locale.ROOT));
            if (run.symbol() != null) {
                node.setStroke(Color.web("#202020"));
                node.setStrokeWidth(0.25);
                node.setStrokeType(StrokeType.OUTSIDE);
            }
            getChildren().add(node);
        }
        setAccessibleText(text);
        if (scroller != null)
            scroller.setVvalue(0);
        requestLayout();
    }

    public void selectRange(int anchor, int caret) {
        if (anchor < 0 || caret < 0 || anchor > text.length() || caret > text.length())
            throw new IllegalArgumentException("Selection is outside the displayed text.");
        this.anchor = anchor;
        this.caret = caret;
        updateSelection();
    }

    public String getSelectedText() {
        return text.substring(Math.min(anchor, caret), Math.max(anchor, caret));
    }

    public int selectionStart() { return Math.min(anchor, caret); }
    public int selectionEnd() { return Math.max(anchor, caret); }

    public void setContextActions(Function<Integer, List<MenuItem>> actions) {
        contextActions = Objects.requireNonNull(actions);
    }

    public void setTextAnnotations(List<TextAnnotation> notes) {
        for (TextAnnotation note : notes)
            if (note.start() < 0 || note.end() <= note.start() || note.end() > text.length()
                    || note.text() == null || note.text().isBlank())
                throw new IllegalArgumentException("Invalid displayed text annotation.");
        hideAnnotation();
        if (contextMenu != null)
            contextMenu.hide();
        annotatedRanges.clear();
        underlines.getChildren().clear();
        for (TextAnnotation note : notes) {
            Path underline = new Path();
            underline.getStyleClass().add("press-text-underline");
            underline.setUserData(note);
            Color ink = underlineColor(note.color());
            underline.setFill(ink);
            underline.setStroke(ink);
            underline.setStrokeWidth(0.8);
            Path hit = new Path();
            hit.setFill(Color.BLACK);
            hit.setStroke(null);
            annotatedRanges.add(new AnnotatedRange(note, underline, hit));
            underlines.getChildren().add(underline);
        }
        setAccessibleHelp(notes.isEmpty() ? null : notes.stream()
                .map(note -> text.substring(note.start(), note.end()) + ": " + note.text())
                .collect(Collectors.joining("\n")));
        requestLayout();
    }

    static Color underlineColor(MoveNotes.PressColor color) {
        return Color.web(color.hex(), 0.5);
    }

    private List<TextAnnotation> annotationsAt(Point2D point) {
        return annotatedRanges.stream().filter(range -> range.hit().contains(point))
                .map(AnnotatedRange::note).toList();
    }

    private void hideAnnotation() {
        hoverDelay.stop();
        hideDelay.stop();
        hovered = List.of();
        if (annotationTooltip != null) {
            annotationTooltip.hide();
            annotationTooltip = null;
        }
    }

    public void copySelection() {
        if (anchor != caret)
            copy(getSelectedText());
    }

    private static void copy(String value) {
        ClipboardContent content = new ClipboardContent();
        content.putString(value);
        Clipboard.getSystemClipboard().setContent(content);
    }

    private void updateSelection() {
        selection.getElements().setAll(getRangeShape(Math.min(anchor, caret), Math.max(anchor, caret), true));
    }

    @Override protected void layoutChildren() {
        super.layoutChildren();
        updateSelection();
        for (AnnotatedRange range : annotatedRanges) {
            range.underline().getElements().setAll(getUnderlineShape(range.note().start(), range.note().end()));
            range.hit().getElements().setAll(getRangeShape(range.note().start(), range.note().end(), true));
        }
    }

    public ScrollPane scrollPane() {
        if (scroller != null)
            return scroller;
        setPadding(new Insets(8));
        scroller = new ScrollPane(this);
        scroller.setFitToWidth(true);
        scroller.getStyleClass().add("diplomacy-scroll");
        return scroller;
    }

    public static DiplomacyText inline(Content content) {
        DiplomacyText text = new DiplomacyText(false);
        text.setContent(content);
        return text;
    }

    /** Sizes a static graphic before a button or tooltip measures its layout bounds. */
    public static DiplomacyText compact(Content content, double maxWidth) {
        DiplomacyText text = inline(content);
        double width = Math.ceil(Math.min(maxWidth, text.prefWidth(-1)));
        double height = Math.ceil(text.prefHeight(width));
        text.setPrefSize(width, height);
        text.setMinSize(USE_PREF_SIZE, USE_PREF_SIZE);
        text.setMaxSize(USE_PREF_SIZE, USE_PREF_SIZE);
        text.resize(width, height);
        return text;
    }

    public static Tooltip tooltip(Content content) {
        Tooltip tooltip = new Tooltip(content.text());
        tooltip.setGraphic(compact(content, 480));
        tooltip.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        tooltip.getStyleClass().add("diplomacy-tooltip");
        return tooltip;
    }

    public static <T> TableCell<T, String> cell(Function<String, Content> format) {
        return new TableCell<>() {
            private final DiplomacyText text = inline(new Content());
            {
                text.prefWidthProperty().bind(Bindings.max(0, widthProperty().subtract(16)));
                setStyle("-fx-alignment: center-left;");
            }
            @Override protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(null);
                setGraphic(empty || item == null ? null : text);
                setAccessibleText(empty || item == null ? null : item);
                if (!empty && item != null)
                    text.setContent(format.apply(item));
            }
        };
    }

    public static String prefix(Nation nation) {
        return "[" + Objects.requireNonNull(nation).getPrefix() + "]";
    }

    public static String countryName(Nation nation) {
        String name = nation.name().toLowerCase(Locale.ROOT);
        return prefix(nation) + " " + Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    public static String orderText(GameHistory.Submission order) {
        return prefix(order.owner()) + OrderForm.format(order, order.origin())
                .substring(order.owner().getPrefix().length())
                + (Boolean.TRUE.equals(order.viaConvoy()) ? " VIA CONVOY" : "");
    }

    public static String unitText(OrderForm unit, Province location) {
        return prefix(unit.owner()) + OrderForm.unitText(unit, location)
                .substring(unit.owner().getPrefix().length());
    }

}
