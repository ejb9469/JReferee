package ui.fx;

import contracts.OrderForms;
import domain.Nation;
import domain.OrderType;
import domain.Province;
import domain.UnitType;
import game.record.GameHistory;
import phase.UnitId;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Point2D;
import javafx.geometry.Rectangle2D;
import javafx.geometry.VPos;
import javafx.scene.AccessibleRole;
import javafx.scene.Cursor;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.SnapshotParameters;
import javafx.scene.control.Tooltip;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.WritableImage;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.*;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Scale;
import javafx.scene.transform.Translate;
import javafx.util.Duration;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Native JavaFX rendering of JReferee's existing, GPL-noticed jDip map asset.
 * Winter build orders appear as white-circled unit previews with light-yellow
 * top-left asterisks; previews represent submissions and do not imply successful adjudication.
 */
public final class DiplomacyMap extends Pane {

    private static final double WIDTH = 1835, HEIGHT = 1360;
    private static final double IMPLIED_MOVE_OPACITY = 0.35;
    private static final Color SEA = Color.web("#bad3fa");
    private static final Color LAND = Color.web("#f6f6f4");
    private static final Color RETREAT = Color.PINK;
    private static final String RESOURCE = "ui/maps/standard-jdip.svg";
    private static final Pattern TRANSFORM =
            Pattern.compile("(translate|rotate)\\(([^)]+)\\)");

    private final Group drawing = new Group();
    private final Group viewport = new Group(drawing);
    private final Group labels = new Group();
    private final Group centers = new Group();
    private final Group arrows = new Group();
    private final Group units = new Group();
    private final Group disbands = new Group();
    private final Group builds = new Group();
    private final Group annotations = new Group();
    private final Map<Rectangle, List<GameHistory.Submission>> selectionOutlines = new LinkedHashMap<>();
    private final Map<Province, Rectangle> inputOutlines = new EnumMap<>(Province.class);
    public record OrderInput(Province province, boolean unit, boolean dislodged) {}
    private Consumer<OrderInput> orderInput;
    private BiConsumer<List<GameHistory.Submission>, ContextMenuEvent> orderContextMenu;
    private BiConsumer<String, ContextMenuEvent> annotationContextMenu;
    public record OrderSelection(List<GameHistory.Submission> orders, boolean toggle, boolean range) {
        public OrderSelection {
            orders = List.copyOf(orders);
        }
    }
    private record AnnotationAnchor(Point2D point, double scale, Province province, boolean dislodged) {}
    private final Map<String, AnnotationAnchor> annotationAnchors = new HashMap<>();
    private record AnnotationPopup(Tooltip tooltip, PauseTransition show, PauseTransition hide) {
        void close() {
            show.stop();
            hide.stop();
            tooltip.hide();
        }
    }
    private final List<AnnotationPopup> annotationTooltips = new ArrayList<>();
    private final Map<Province, SVGPath> territories = new EnumMap<>(Province.class);
    private final Map<Province, Point2D> anchors = new EnumMap<>(Province.class);
    private final Map<Province, Point2D> centerPoints = new EnumMap<>(Province.class);
    private final Consumer<Province> selection;
    private final Consumer<OrderSelection> orderSelection;
    private Province selected;
    private GameHistory.Position position;

    public DiplomacyMap(Consumer<Province> selection) throws IOException {
        this(selection, request -> {});
    }

    public DiplomacyMap(Consumer<Province> selection, Consumer<OrderSelection> orderSelection) throws IOException {
        this.selection = Objects.requireNonNull(selection);
        this.orderSelection = Objects.requireNonNull(orderSelection);
        Document document;
        try (InputStream input = openMap()) {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setExpandEntityReferences(false);
            document = factory.newDocumentBuilder().parse(input);
        } catch (ParserConfigurationException | SAXException exception) {
            throw new IOException("Cannot read the bundled jDip map.", exception);
        }

        var data = document.getElementsByTagNameNS("*", "PROVINCE");
        for (int index = 0; index < data.getLength(); index++) {
            Element province = (Element) data.item(index);
            Element unit = (Element) province.getElementsByTagNameNS("*", "UNIT").item(0);
            if (unit == null)
                throw new IOException("Missing unit anchor: " + province.getAttribute("name"));
            anchors.put(province(province.getAttribute("name")), point(unit));
        }

        Group geography = new Group();
        Element mapLayer = layer(document, "MapLayer");
        transform(geography, mapLayer.getAttribute("transform"));
        for (Element element : children(mapLayer)) {
            if (!element.getLocalName().equals("path"))
                continue;
            SVGPath shape = new SVGPath();
            shape.setContent(element.getAttribute("d"));
            shape.setStroke(Color.web("#677177"));
            shape.setStrokeWidth(1.5);
            shape.setFill(switch (element.getAttribute("class")) {
                case "water" -> SEA;
                case "nopower" -> LAND;
                case "impassable" -> color(Nation.GERMANY).darker().darker();
                default -> Color.web("#c1c1bd");
            });
            String id = element.getAttribute("id");
            if (id.startsWith("_")) {
                Province province = province(id.substring(1));
                territories.put(province, shape);
                interactive(shape, province, province.fullName);
            }
            geography.getChildren().add(shape);
        }

        for (Element element : children(layer(document, "SupplyCenterLayer"))) {
            Province province = province(element.getAttribute("id").substring(3));
            centerPoints.put(province, point(element).add(10, 10));
        }

        for (Element element : children(layer(document, "BriefLabelLayer"))) {
            Text text = new Text(number(element, "x"), number(element, "y"),
                    element.getTextContent().strip());
            text.setFont(Font.font("SansSerif", FontWeight.BOLD, 20));
            text.setFill("SWI".equals(text.getText()) ? LAND : Color.web("#384449"));
            transform(text, element.getAttribute("transform"));
            labels.getChildren().add(text);
        }

        for (Province province : Province.values()) {
            if (!anchors.containsKey(province)
                    || !territories.containsKey(Province.canonical(province))
                    || (province.parent == null && province.supplyCenter
                    && !centerPoints.containsKey(province)))
                throw new IOException("Incomplete map geometry for " + province);
        }

        labels.setMouseTransparent(true);
        arrows.setId("map-order-arrows");
        arrows.setMouseTransparent(true);
        disbands.setId("map-disbands");
        disbands.setMouseTransparent(true);
        disbands.visibleProperty().bind(arrows.visibleProperty());
        builds.setId("map-builds");
        builds.setMouseTransparent(true);
        builds.visibleProperty().bind(arrows.visibleProperty());
        annotations.setId("map-move-symbols");
        annotations.setPickOnBounds(false);
        drawing.getChildren().addAll(new Rectangle(WIDTH, HEIGHT, SEA),
                geography, centers, labels, arrows, units, disbands, builds, annotations);
        drawing.setClip(new Rectangle(WIDTH, HEIGHT));
        viewport.setManaged(false);
        getChildren().add(viewport);
        setMinSize(0, 0);
        setFocusTraversable(true);
        setStyle("-fx-background-color: #bad3fa;");
    }

    public void show(GameHistory.Position position) {
        this.position = Objects.requireNonNull(position);
        clearPosition();
        setVisible(position.board() != null);
        if (position.board() == null)
            return;

        territories.forEach((province, shape) -> {
            if (province.supplyCenter) {
                Nation owner = position.board().ownerOf(province);
                shape.setFill(!ownershipKnown(province) ? Color.LIGHTGRAY
                        : owner == null ? LAND : color(owner).interpolate(Color.WHITE, 0.72));
            }
        });
        centerPoints.forEach((province, point) -> {
            boolean known = ownershipKnown(province);
            Nation owner = position.board().ownerOf(province);
            Circle ring = new Circle(point.getX(), point.getY(), 10,
                    known ? color(owner) : Color.LIGHTGRAY);
            ring.setStroke(Color.web("#363d42"));
            ring.setStrokeWidth(2);
            if (!known)
                ring.getStrokeDashArray().setAll(3.0, 3.0);
            Group marker = new Group(ring, new Circle(point.getX(), point.getY(), 3,
                    Color.web("#363d42")));
            interactive(marker, province, province.fullName + ": "
                    + (!known ? "ownership unavailable" : owner == null ? "neutral" : DiplomacyText.countryName(owner)));
            centers.getChildren().add(marker);
        });
        Set<SupportedMove> impliedMoves = new HashSet<>();
        for (var order : position.orders()) {
            if (order.origin() == null)
                continue;
            Point2D from = orderPoint(order);
            if (order.orderType() == OrderType.HOLD) {
                hold(from, color(order.owner()));
                continue;
            }
            boolean supportMove = order.orderType() == OrderType.SUPPORT
                    && order.auxiliaryTarget() != null;
            Province destination = switch (order.orderType()) {
                case MOVE, RETREAT -> order.target();
                case SUPPORT -> order.auxiliaryTarget() == null ? order.target() : order.auxiliaryTarget();
                case CONVOY -> order.auxiliaryTarget();
                default -> null;
            };
            if (destination != null) {
                Point2D to = anchors.get(destination);
                if (supportMove) {
                    SupportedMove move = supportedMove(order);
                    Point2D moveFrom = anchors.get(move.origin());
                    Point2D moveTo = anchors.get(move.destination());
                    to = moveFrom.midpoint(arrowTip(moveFrom, moveTo));
                    if (move.implied() && impliedMoves.add(move)) {
                        Group preview = arrow(moveFrom, moveTo, move.owner(), OrderType.MOVE, false);
                        preview.setOpacity(IMPLIED_MOVE_OPACITY);
                        arrows.getChildren().add(0, preview);
                    }
                }
                arrows.getChildren().add(arrow(from, to, order.owner(), order.orderType(), supportMove));
            }
        }
        position.board().locations().forEach((unit, province) -> token(unit, province, false));
        position.dislodged().forEach((unit, province) -> token(unit, province, true));
        if (position.moment().gamePhase().isAdjustment()) {
            Set<Province> occupied = EnumSet.noneOf(Province.class);
            position.board().locations().values().forEach(province -> occupied.add(Province.canonical(province)));
            position.dislodged().values().forEach(province -> occupied.add(Province.canonical(province)));
            for (var order : position.orders())
                if (order.orderType() == OrderType.BUILD && occupied.add(Province.canonical(order.origin())))
                    token(UnitId.newlyBuilt(position.moment().year(), order.owner(), order.unitType(), order.origin()),
                            order.origin(), false, true);
        }
    }

    public void clear() {
        position = null;
        orderInput = null;
        selected = null;
        clearPosition();
        territories.values().forEach(shape -> {
            shape.setStroke(Color.web("#677177"));
            shape.setStrokeWidth(1.5);
        });
        setVisible(false);
    }

    private void clearPosition() {
        centers.getChildren().clear();
        arrows.getChildren().clear();
        units.getChildren().clear();
        selectionOutlines.clear();
        inputOutlines.clear();
        disbands.getChildren().clear();
        builds.getChildren().clear();
        clearAnnotations();
        annotationAnchors.clear();
    }

    /** Displays chess annotations beside their visible units in the current position. */
    public void showAnnotations(Map<String, MoveNotes.Symbol> symbols) {
        showAnnotations(symbols, Map.of());
    }

    public void showAnnotations(Map<String, MoveNotes.Symbol> symbols, Map<String, String> notes) {
        clearAnnotations();
        symbols.forEach((order, symbol) -> {
            AnnotationAnchor anchor = annotationAnchors.get(order);
            if (anchor == null)
                return;
            Text text = new Text(anchor.point().getX(), anchor.point().getY(), symbol.text());
            text.setUserData(order);
            text.getStyleClass().add("chess-annotation");
            text.setPickOnBounds(true);
            text.setAccessibleText(symbol.text());
            text.setTextOrigin(VPos.BOTTOM);
            text.setFont(Font.font("SansSerif", FontWeight.BOLD, 28 * anchor.scale()));
            //text.setUnderline(true);
            text.setFill(Color.web(symbol.color()));
            text.setStroke(Color.web("#202020"));
            text.setStrokeWidth(0.5);
            text.setStrokeType(StrokeType.OUTSIDE);
            text.setOnContextMenuRequested(event -> {
                if (annotationContextMenu != null) {
                    annotationTooltips.forEach(AnnotationPopup::close);
                    annotationContextMenu.accept(order, event);
                    event.consume();
                }
            });
            text.setOnMouseClicked(event -> {
                if (event.getButton() == MouseButton.PRIMARY && event.isStillSincePress())
                    activate(new OrderInput(anchor.province(), true, anchor.dislodged()));
                event.consume();
            });
            String note = notes.get(order);
            if (note != null && !note.isBlank()) {
                text.setAccessibleText(symbol.text() + "\n" + note);
                Tooltip tooltip = DiplomacyText.tooltip(new DiplomacyText.Content().text(note));
                if (tooltip.getGraphic() instanceof DiplomacyText content) {
                    Color noteColor = symbol == MoveNotes.Symbol.DESCRIPTION ? Color.BLACK : Color.web(symbol.color());
                    for (Node node : content.getChildren())
                        if (node instanceof Text run) {
                            run.setFill(noteColor);
                            run.getStyleClass().setAll("annotation-note",
                                    "symbol-" + symbol.name().toLowerCase(Locale.ROOT));
                        }
                    if (content.prefHeight(-1) > 300) {
                        ScrollPane scroll = new ScrollPane(content);
                        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
                        scroll.setPrefViewportWidth(content.prefWidth(-1));
                        scroll.setPrefViewportHeight(300);
                        scroll.getStyleClass().add("annotation-scroll");
                        tooltip.setGraphic(scroll);
                    }
                }
                installAnnotationTooltip(text, tooltip);
            }
            annotations.getChildren().add(text);
        });
    }

    private void installAnnotationTooltip(Text text, Tooltip tooltip) {
        PauseTransition show = new PauseTransition(Duration.millis(500));
        PauseTransition hide = new PauseTransition(Duration.millis(200));
        tooltip.setAutoHide(true);
        tooltip.setHideOnEscape(true);
        tooltip.setConsumeAutoHidingEvents(false);
        show.setOnFinished(event -> {
            var bounds = text.localToScreen(text.getBoundsInLocal());
            if (bounds != null && text.getScene().getWindow().isShowing())
                tooltip.show(text, bounds.getMaxX() + 8, bounds.getMaxY() + 4);
        });
        hide.setOnFinished(event -> tooltip.hide());
        text.setOnMouseEntered(event -> {
            hide.stop();
            show.playFromStart();
        });
        text.setOnMouseExited(event -> {
            show.stop();
            hide.playFromStart();
        });
        // Keep long notes open while the pointer is over their scrollable popup.
        tooltip.getScene().getRoot().setOnMouseEntered(event -> hide.stop());
        tooltip.getScene().getRoot().setOnMouseExited(event -> hide.playFromStart());
        annotationTooltips.add(new AnnotationPopup(tooltip, show, hide));
    }

    private void clearAnnotations() {
        annotationTooltips.forEach(AnnotationPopup::close);
        annotationTooltips.clear();
        annotations.getChildren().clear();
    }

    public void showLabels(boolean visible) {
        labels.setVisible(visible);
    }

    public void showArrows(boolean visible) {
        arrows.setVisible(visible);
    }

    public void showOrderSelection(Collection<GameHistory.Submission> selectedOrders) {
        selectionOutlines.forEach((outline, orders) ->
                outline.setVisible(orders.stream().anyMatch(selectedOrders::contains)));
    }

    public void setOrderInput(Consumer<OrderInput> input) {
        orderInput = input;
        showInputSelection(null);
    }

    public void setOnOrderContextMenu(BiConsumer<List<GameHistory.Submission>, ContextMenuEvent> handler) {
        orderContextMenu = Objects.requireNonNull(handler);
    }

    public void setOnAnnotationContextMenu(BiConsumer<String, ContextMenuEvent> handler) {
        annotationContextMenu = Objects.requireNonNull(handler);
    }

    public void showInputSelection(Province origin) {
        inputOutlines.forEach((province, outline) ->
                outline.setVisible(origin != null && Province.equalsIgnoreCoast(province, origin)));
    }

    private void activate(Province province) {
        activate(new OrderInput(province, false, false));
    }

    private void activate(OrderInput input) {
        if (orderInput != null) {
            requestFocus();
            orderInput.accept(input);
        }
        select(input.province());
    }

    /** Captures the full board with its display options and annotations, excluding selection highlights. */
    public WritableImage snapshotBoard() {
        if (!Platform.isFxApplicationThread())
            throw new IllegalStateException("snapshotBoard must run on the JavaFX application thread");
        if (position == null || position.board() == null)
            throw new IllegalStateException("No board is available to save");
        SnapshotParameters parameters = new SnapshotParameters();
        parameters.setFill(SEA);
        parameters.setViewport(new Rectangle2D(0, 0, WIDTH, HEIGHT));
        var outlines = new ArrayList<>(selectionOutlines.keySet());
        outlines.addAll(inputOutlines.values());
        outlines.removeIf(outline -> !outline.isVisible());
        SVGPath territory = territories.get(selected);
        var stroke = territory == null ? null : territory.getStroke();
        double strokeWidth = territory == null ? 0 : territory.getStrokeWidth();
        try {
            outlines.forEach(outline -> outline.setVisible(false));
            if (territory != null) {
                territory.setStroke(Color.web("#677177"));
                territory.setStrokeWidth(1.5);
            }
            return drawing.snapshot(parameters, new WritableImage((int) WIDTH, (int) HEIGHT));
        } finally {
            outlines.forEach(outline -> outline.setVisible(true));
            if (territory != null) {
                territory.setStroke(stroke);
                territory.setStrokeWidth(strokeWidth);
            }
        }
    }

    public void select(Province province) {
        selected = Province.canonical(province);
        territories.forEach((location, shape) -> {
            shape.setStroke(location == selected ? Color.DARKORANGE : Color.web("#677177"));
            shape.setStrokeWidth(location == selected ? 6 : 1.5);
        });
        selection.accept(selected);
    }

    private boolean ownershipKnown(Province province) {
        return position.reportedCenters() == null || position.reportedCenters().contains(province);
    }

    private void token(UnitId unit, Province province, boolean dislodged) {
        token(unit, province, dislodged, false);
    }

    private void token(UnitId unit, Province province, boolean dislodged, boolean built) {
        Point2D point = tokenPoint(province, dislodged);
        Shape body = unit.unitType() == UnitType.ARMY
                ? new Rectangle(-20, -15, 40, 30)
                : new Polygon(-23, -14, 23, -14, 14, 16, -14, 16);
        body.setFill(color(unit.owner()));
        body.setStroke(dislodged ? Color.CRIMSON : Color.web("#263238"));
        body.setStrokeWidth(dislodged ? 4 : 2);
        if (dislodged)
            body.getStrokeDashArray().setAll(5.0, 3.0);
        Text label = new Text(-8, 7, unit.unitType() == UnitType.ARMY ? "A" : "F");
        label.setFont(Font.font("SansSerif", FontWeight.BOLD, 23));
        label.setFill(Color.WHITE);
        Group token = new Group(body, label);
        token.setTranslateX(point.getX());
        token.setTranslateY(point.getY());
        if (dislodged)
            token.getTransforms().add(new Scale(0.75, 0.75));
        double scale = dislodged ? 0.75 : 1;
        Point2D annotation = new Point2D(token.getTranslateX() + 27 * scale,
                token.getTranslateY() - 20 * scale);
        List<GameHistory.Submission> unitOrders = new ArrayList<>();
        List<String> orderDescriptions = new ArrayList<>();
        for (var order : position.orders()) {
            if (matches(order, unit, province)) {
                unitOrders.add(order);
                annotationAnchors.put(MoveNotes.key(order),
                        new AnnotationAnchor(annotation, scale, province, dislodged));
                orderDescriptions.add(DiplomacyText.orderText(order));
            }
        }
        String description = orderDescriptions.isEmpty()
                ? DiplomacyText.countryName(unit.owner()) + " " + unit.unitType() + " " + province
                : String.join("\n", orderDescriptions);
        interactive(token, province, (dislodged ? "Dislodged: " : "") + description);
        Rectangle outline = new Rectangle(-28, -22, 56, 44);
        outline.getStyleClass().add("unit-selection");
        outline.setArcWidth(8);
        outline.setArcHeight(8);
        outline.setFill(Color.TRANSPARENT);
        outline.setStroke(Color.DARKORANGE);
        outline.setStrokeWidth(3);
        outline.setMouseTransparent(true);
        outline.setVisible(false);
        token.getChildren().add(0, outline);
        selectionOutlines.put(outline, List.copyOf(unitOrders));
        Rectangle input = new Rectangle(-31, -25, 62, 50);
        input.setArcWidth(8);
        input.setArcHeight(8);
        input.setFill(Color.TRANSPARENT);
        input.setStroke(Color.DEEPSKYBLUE);
        input.setStrokeWidth(4);
        input.setMouseTransparent(true);
        input.setVisible(false);
        input.getStyleClass().add("unit-order-input");
        token.getChildren().add(0, input);
        inputOutlines.put(province, input);
        token.setCursor(Cursor.HAND);
        token.setOnContextMenuRequested(event -> {
            if (orderContextMenu != null) {
                token.requestFocus();
                orderContextMenu.accept(List.copyOf(unitOrders), event);
                event.consume();
            }
        });
        token.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.PRIMARY && event.isStillSincePress()) {
                if (orderInput != null)
                    activate(new OrderInput(province, true, dislodged));
                else
                    selectUnit(token, province, unitOrders, event.isShortcutDown(), event.isShiftDown());
            }
            event.consume();
        });
        token.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.SPACE) {
                if (orderInput != null)
                    activate(new OrderInput(province, true, dislodged));
                else
                    selectUnit(token, province, unitOrders, event.isShortcutDown(), event.isShiftDown());
                event.consume();
            }
        });
        units.getChildren().add(token);
        if (built)
            build(unit, province, point);
        else if (disbanding(unit, province, dislodged))
            disband(unit, province, point, scale);
    }

    private void build(UnitId unit, Province province, Point2D point) {
        Circle ring = new Circle(point.getX(), point.getY(), 30, Color.TRANSPARENT);
        ring.setStroke(Color.WHITE);
        ring.setStrokeWidth(3.5);
        Text asterisk = new Text("*");
        asterisk.setFont(Font.font("SansSerif", FontWeight.BOLD, 36));
        asterisk.setFill(Color.LIGHTYELLOW);
        asterisk.setStroke(Color.web("#514b28"));
        asterisk.setStrokeWidth(0.8);
        asterisk.setStrokeType(StrokeType.OUTSIDE);
        var bounds = asterisk.getLayoutBounds();
        asterisk.setX(point.getX() - 22 - (bounds.getMinX() + bounds.getMaxX()) / 2);
        asterisk.setY(point.getY() - 16 - (bounds.getMinY() + bounds.getMaxY()) / 2);
        Group marker = new Group(ring, asterisk);
        marker.setUserData(unit);
        marker.setAccessibleText("Build order: " + DiplomacyText.unitText(unit, province));
        builds.getChildren().add(marker);
    }

    private void selectUnit(Group token, Province province, List<GameHistory.Submission> orders,
                            boolean toggle, boolean range) {
        token.requestFocus();
        orderSelection.accept(new OrderSelection(orders, toggle, range));
        select(province);
    }

    private Point2D tokenPoint(Province province, boolean dislodged) {
        return anchors.get(province).add(dislodged ? 32 : 0, dislodged ? -30 : 0);
    }

    private Point2D orderPoint(GameHistory.Submission order) {
        if (order.orderType() == OrderType.RETREAT)
            for (var entry : position.dislodged().entrySet())
                if (matches(order, entry.getKey(), entry.getValue()))
                    return tokenPoint(entry.getValue(), true);
        return tokenPoint(order.origin(), false);
    }

    private static boolean matches(GameHistory.Submission order, UnitId unit, Province province) {
        return order.owner() == unit.owner() && order.unitType() == unit.unitType()
                && order.origin() != null && Province.equalsIgnoreCoast(order.origin(), province);
    }

    private boolean disbanding(UnitId unit, Province province, boolean dislodged) {
        boolean retreating = dislodged || !position.dislodgementsKnown()
                && position.moment().gamePhase().isRetreat();
        var submissions = position.orders().stream().filter(order -> matches(order, unit, province)).toList();
        if (submissions.stream().anyMatch(order -> order.orderType() == OrderType.DESTROY && !retreating
                || order.orderType() == OrderType.RETREAT && order.target() == null && retreating))
            return true;
        if (dislodged && position.ordersKnown() && !position.terminal()
                && submissions.stream().noneMatch(order -> order.orderType() == OrderType.RETREAT))
            return true;
        return position.annotations().stream().anyMatch(result ->
                result.nation() == unit.owner() && result.origin() != null
                        && Province.equalsIgnoreCoast(result.origin(), province)
                        && result.retreatOrder() == retreating
                        && (retreating && (position.ordersKnown()
                        && submissions.stream().noneMatch(order -> order.orderType() == OrderType.RETREAT)
                        || Objects.toString(result.reason(), "").startsWith("DESTROYED_")
                        || Objects.toString(result.reason(), "").startsWith("Implicit disband:"))
                        || !retreating && "AUTOMATIC_DISBAND".equals(result.reason())));
    }

    private void disband(UnitId unit, Province province, Point2D point, double scale) {
        Circle ring = new Circle(0, 0, 18, Color.TRANSPARENT);
        Line first = new Line(-10, -10, 10, 10);
        Line second = new Line(-10, 10, 10, -10);
        for (Shape shape : List.of(ring, first, second)) {
            shape.setStroke(Color.RED);
            shape.setStrokeWidth(3.5);
            shape.setStrokeLineCap(StrokeLineCap.ROUND);
        }
        Group marker = new Group(ring, first, second);
        marker.setUserData(unit);
        marker.setAccessibleText("Disband: " + DiplomacyText.unitText(unit, province));
        marker.setTranslateX(point.getX());
        marker.setTranslateY(point.getY());
        marker.getTransforms().add(new Scale(scale, scale));
        disbands.getChildren().add(marker);
    }

    private record SupportedMove(Province origin, Province destination, Nation owner, boolean implied) {}

    private SupportedMove supportedMove(GameHistory.Submission support) {
        for (var candidate : position.orders()) {
            if (OrderForms.supportMatches(support, candidate, candidate.origin()))
                return new SupportedMove(candidate.origin(), candidate.target(), candidate.owner(), false);
        }
        Province origin = Objects.requireNonNull(support.target(), "Support-move origin");
        for (var entry : position.board().locations().entrySet()) {
            if (Province.equalsIgnoreCoast(origin, entry.getValue()))
                return new SupportedMove(entry.getValue(), support.auxiliaryTarget(),
                        entry.getKey().owner(), true);
        }
        return new SupportedMove(origin, support.auxiliaryTarget(), null, true);
    }

    private static Point2D arrowTip(Point2D from, Point2D to) {
        return to.subtract(to.subtract(from).normalize().multiply(24));
    }

    private void hold(Point2D at, Color color) {
        Circle ring = new Circle(at.getX(), at.getY(), 32, Color.TRANSPARENT);
        ring.setStroke(color);
        ring.setStrokeWidth(5);
        arrows.getChildren().add(ring);
    }

    private Group arrow(Point2D from, Point2D to, Nation owner, OrderType type,
                        boolean connectToLine) {
        Group graphic = new Group();
        Point2D delta = to.subtract(from);
        if (delta.magnitude() < 1)
            return graphic;
        Point2D direction = delta.normalize();
        // A support-move touches its junction without the usual province clearance.
        Point2D tip = connectToLine ? to : arrowTip(from, to);
        Color arrowColor = type == OrderType.RETREAT ? RETREAT : owner == null ? Color.GRAY : color(owner);
        Line line = new Line(from.getX(), from.getY(), tip.getX(), tip.getY());
        if (type == OrderType.RETREAT) {
            Line outline = new Line(from.getX(), from.getY(), tip.getX(), tip.getY());
            outline.setStroke(RETREAT.darker().darker());
            outline.setStrokeWidth(8);
            graphic.getChildren().add(outline);
        }
        line.setStroke(arrowColor);
        line.setStrokeWidth(5);
        if (type == OrderType.SUPPORT || type == OrderType.CONVOY)
            line.getStrokeDashArray().setAll(type == OrderType.SUPPORT ? 6.0 : 16.0, 9.0);
        String labelText = switch (type) {
            case SUPPORT -> "S";
            case CONVOY -> "C";
            case RETREAT -> "R";
            default -> null;
        };
        if (labelText != null) {
            Point2D middle = from.midpoint(to);
            Text label = new Text(middle.getX() + 5, middle.getY() - 5, labelText);
            label.setFont(Font.font("SansSerif", FontWeight.BOLD, 22));
            label.setFill(color(owner));
            graphic.getChildren().add(label);
        }
        graphic.getChildren().add(line);
        if (type == OrderType.SUPPORT && !connectToLine)
            return graphic;
        Point2D base = tip.subtract(direction.multiply(20));
        Point2D side = new Point2D(-direction.getY(), direction.getX()).multiply(9);
        Polygon head = new Polygon(tip.getX(), tip.getY(),
                base.getX() + side.getX(), base.getY() + side.getY(),
                base.getX() - side.getX(), base.getY() - side.getY());
        head.setFill(arrowColor);
        if (type == OrderType.RETREAT) {
            head.setStroke(RETREAT.darker().darker());
            head.setStrokeWidth(1.5);
        }
        graphic.getChildren().add(head);
        return graphic;
    }

    private void interactive(Node node, Province province, String description) {
        node.setAccessibleRole(AccessibleRole.BUTTON);
        node.setAccessibleText(description);
        node.setFocusTraversable(true);
        Tooltip.install(node, DiplomacyText.tooltip(new DiplomacyText.Content().text(description)));
        node.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.PRIMARY && event.isStillSincePress())
                activate(province);
            event.consume();
        });
        node.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.SPACE) {
                activate(province);
                event.consume();
            }
        });
    }

    @Override
    protected void layoutChildren() {
        double scale = Math.min(getWidth() / WIDTH, getHeight() / HEIGHT);
        viewport.getTransforms().setAll(new Scale(scale, scale));
        viewport.setLayoutX((getWidth() - WIDTH * scale) / 2);
        viewport.setLayoutY((getHeight() - HEIGHT * scale) / 2);
    }

    public static Color color(Nation nation) {
        if (nation == null)
            return LAND;
        return Color.web(switch (nation) {
            case AUSTRIA -> "#cf2525";
            case ENGLAND -> "#152d93";
            case FRANCE -> "#168fc1";
            case GERMANY -> "#323232";
            case ITALY -> "#27852e";
            case RUSSIA -> "#727980";
            case TURKEY -> "#a58e00";
        });
    }

    private static InputStream openMap() throws IOException {
        for (String resource : List.of("/resources/" + RESOURCE, "/" + RESOURCE)) {
            InputStream input = DiplomacyMap.class.getResourceAsStream(resource);
            if (input != null)
                return input;
        }
        Path path = Path.of("src/resources", RESOURCE);
        if (Files.isRegularFile(path))
            return Files.newInputStream(path);
        throw new IOException("Missing " + path
                + ". Run from the JReferee root or include the map on the classpath.");
    }

    private static Province province(String name) throws IOException {
        String key = name.toLowerCase(Locale.ROOT).replace("-", "");
        key = switch (key) {
            case "nat" -> "nao";
            case "nrg" -> "nwg";
            case "mid" -> "mao";
            case "gol" -> "lyo";
            case "tyn" -> "tys";
            default -> key;
        };
        for (Province province : Province.values())
            if (province.name().equalsIgnoreCase(key))
                return province;
        throw new IOException("Unrecognized jDip province: " + name);
    }

    private static Element layer(Document document, String id) throws IOException {
        var elements = document.getElementsByTagNameNS("*", "g");
        for (int index = 0; index < elements.getLength(); index++) {
            Element element = (Element) elements.item(index);
            if (element.getAttribute("id").equals(id))
                return element;
        }
        throw new IOException("Missing SVG layer: " + id);
    }

    private static List<Element> children(Element parent) {
        List<Element> result = new ArrayList<>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element)
                result.add(element);
        return result;
    }

    private static double number(Element element, String attribute) {
        return Double.parseDouble(element.getAttribute(attribute));
    }

    private static Point2D point(Element element) {
        return new Point2D(number(element, "x"), number(element, "y"));
    }

    // The bundled asset uses only translate and rotate on these layers.
    private static void transform(Node node, String value) throws IOException {
        var matcher = TRANSFORM.matcher(value);
        if (!matcher.replaceAll("").isBlank())
            throw new IOException("Unsupported map transform: " + value);
        matcher.reset();
        while (matcher.find()) {
            double[] values = Arrays.stream(matcher.group(2).strip().split("[,\\s]+"))
                    .mapToDouble(Double::parseDouble).toArray();
            if (matcher.group(1).equals("translate") && values.length == 2)
                node.getTransforms().add(new Translate(values[0], values[1]));
            else if (matcher.group(1).equals("rotate") && values.length == 1)
                node.getTransforms().add(new Rotate(values[0]));
            else
                throw new IOException("Unsupported map transform: " + value);
        }
    }

}