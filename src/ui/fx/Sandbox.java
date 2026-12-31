package ui.fx;

import contracts.OrderForms;
import domain.*;
import game.*;
import game.record.GameHistory;
import game.record.GameRecordBuilder;
import io.GameHistoryJson;
import io.catalog.*;
import io.json.JsonAccess;
import io.json.JsonReader;
import io.persistence.SQLiteCatalogStore;
import phase.UnitId;
import phase.Order;
import phase.AdjustmentInput;
import phase.adjustments.*;
import phase.retreats.RetreatOrder;
import phase.retreats.RetreatProcessor;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static io.training.SelfPlayFiles.json;
import static io.training.SelfPlayFiles.object;

/** A replayable sandbox with independent drafts for historical order changes. */
public final class Sandbox {
    private static final String SCHEMA = "jreferee-sandbox-v6";
    private static final String BRANCH_SCHEMA = "jreferee-sandbox-v5";
    private static final String SOURCE_SCHEMA = "jreferee-sandbox-v4";
    private static final String ANNOTATION_SCHEMA = "jreferee-sandbox-v3";
    private static final String HISTORY_SCHEMA = "jreferee-sandbox-v2";
    private static final String LEGACY_SCHEMA = "jreferee-sandbox-v1";
    private static final String RULESET = "jreferee-sandbox:SZYKMAN_JUSTICE:"
            + adjudication.Justice.NUM_TRIALS_DEFAULT + ":" + adjudication.Justice.SHUFFLE_SEED_DEFAULT;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));

    private final UUID id;
    private String title;
    private String savedTitle;
    private GameHistory history;
    private GameHistory sourceHistory;
    private int branchTurn = -1;
    private BranchOrigin branchOrigin;
    private final Map<Integer, Sandbox> drafts = new TreeMap<>();
    private String savedDrafts = "[]";
    private MoveNotes annotations;
    private String savedAnnotations;
    private GameHistory savedHistory;
    private GameHistory savedSourceHistory;
    private int savedBranchTurn;
    private GameState state;
    private Path file;
    private Province origin;
    private Province supported;
    private OrderType mode = OrderType.MOVE;

    private Sandbox(UUID id, String title, GameHistory.Position initial) {
        this(id, title);
        if (initial.board() == null || !initial.moment().gamePhase().isMovement()
                || !initial.dislodged().isEmpty())
            throw new IllegalArgumentException("Choose a movement position with an available board.");
        state = new GameState_Movement(initial.moment(), initial.board());
        history = new GameHistory(RULESET, List.of(new GameHistory.Position(null, "SANDBOX",
                initial.moment(), initial.board(), List.of(), List.of(), Map.of(),
                true, true, false, initial.reportedCenters(), null)));
        annotations = new MoveNotes(history, "sandbox:" + id);
        savedAnnotations = annotations.contentKey();
    }

    private Sandbox(UUID id, String title) {
        this.id = Objects.requireNonNull(id);
        this.title = checkedTitle(title);
        savedTitle = this.title;
    }

    private static String checkedTitle(String title) {
        String name = Objects.requireNonNull(title).strip();
        if (name.isEmpty() || name.length() > 200)
            throw new IllegalArgumentException("Sandbox titles must contain 1-200 characters.");
        return name;
    }

    private Sandbox(UUID id, String title, GameHistory source) {
        this(id, title);
        sourceHistory = Objects.requireNonNull(source);
        history = source;
        annotations = new MoveNotes(history, "sandbox:" + id);
        savedAnnotations = annotations.contentKey();
    }

    public static Sandbox duplicate(String title, GameHistory source, MoveNotes.Content notes) {
        Sandbox sandbox = new Sandbox(UUID.randomUUID(), title, source);
        sandbox.annotations.replace(notes);
        return sandbox;
    }

    public static Sandbox branch(String title, GameHistory source, MoveNotes.Content notes, BranchOrigin origin) {
        Objects.requireNonNull(origin);
        if (!origin.matches(source))
            throw new IllegalArgumentException("The branch source phase has changed.");
        Sandbox sandbox = duplicate(title, source, notes);
        sandbox.editFrom(origin.turn());
        sandbox.branchOrigin = origin;
        return sandbox;
    }

    public static Sandbox create(String title, GameHistory.Position position) {
        return new Sandbox(UUID.randomUUID(), title, position);
    }

    public static Sandbox createBlank(String title) {
        Sandbox sandbox = create(title, GameHistory.from(StandardGameFactory.create1901()).positions().getFirst());
        sandbox.rememberSavedContent();
        return sandbox;
    }

    private void rememberSavedContent() {
        savedTitle = title;
        savedHistory = history;
        savedSourceHistory = sourceHistory;
        savedBranchTurn = branchTurn;
        savedAnnotations = annotations.contentKey();
        savedDrafts = json(draftStates());
    }

    public UUID id() { return id; }
    public String title() { return title; }
    public void rename(String title) { this.title = checkedTitle(title); }
    public GameHistory history() { return history; }
    public Path file() { return file; }
    public Optional<BranchOrigin> branchOrigin() { return Optional.ofNullable(branchOrigin); }
    public MoveNotes annotations() { return annotations; }
    public boolean annotationsDirty() { return !annotations.contentKey().equals(savedAnnotations); }
    public boolean dirty() {
        return !title.equals(savedTitle) || !history.equals(savedHistory) || !Objects.equals(sourceHistory, savedSourceHistory)
                || branchTurn != savedBranchTurn || annotationsDirty() || !json(draftStates()).equals(savedDrafts);
    }
    public Province origin() { return origin; }
    public GameHistory.Position position() { return history.positions().getLast(); }
    public boolean editable() { return state != null; }
    public boolean isRetreat() { return state instanceof GameState_Retreats; }
    public boolean isAdjustment() { return state instanceof GameState_Adjustments; }

    record EditState(String title, GameHistory history, GameHistory source, int branchTurn,
                     BranchOrigin origin, GameState state, MoveNotes.Content notes, Map<Integer, DraftState> drafts) {}
    private record DraftState(UUID id, EditState content, Path file, String savedTitle,
                              GameHistory savedHistory, GameHistory savedSource, int savedTurn,
                              String savedNotes, String savedDrafts) {
        Sandbox restore() {
            Sandbox draft = new Sandbox(id, content.title());
            draft.restoreEditState(content);
            draft.file = file;
            draft.savedTitle = savedTitle;
            draft.savedHistory = savedHistory;
            draft.savedSourceHistory = savedSource;
            draft.savedBranchTurn = savedTurn;
            draft.savedAnnotations = savedNotes;
            draft.savedDrafts = savedDrafts;
            return draft;
        }
    }

    EditState editState() {
        Map<Integer, DraftState> pending = new TreeMap<>();
        drafts.forEach((turn, draft) -> {
            if (draft.dirty())
                pending.put(turn, new DraftState(draft.id, draft.editState(), draft.file, draft.savedTitle,
                        draft.savedHistory, draft.savedSourceHistory, draft.savedBranchTurn,
                        draft.savedAnnotations, draft.savedDrafts));
        });
        return new EditState(title, history, sourceHistory, branchTurn, branchOrigin, state,
                annotations.content(), Collections.unmodifiableMap(pending));
    }

    void restoreEditState(EditState saved) {
        title = saved.title();
        history = saved.history();
        sourceHistory = saved.source();
        branchTurn = saved.branchTurn();
        branchOrigin = saved.origin();
        state = saved.state();
        annotations = new MoveNotes(history, "sandbox:" + id);
        annotations.replace(saved.notes());
        drafts.clear();
        saved.drafts().forEach((turn, draft) -> drafts.put(turn, draft.restore()));
        cancel();
    }

    Sandbox phaseView(int turn) { return drafts.getOrDefault(turn, this); }

    void discardPhaseEdits(int turn) {
        if (drafts.remove(turn) == null)
            throw new IllegalArgumentException("This phase has no order draft.");
    }

    Sandbox branchFrom(String title, int turn, BranchOrigin origin) {
        Sandbox result = branch(title, history, annotations.content(), origin);
        Sandbox draft = drafts.get(turn);
        if (draft != null) {
            result.replaceOrders(draft.position().orders());
            result.annotations.replace(draft.annotations.content());
        }
        return result;
    }

    Sandbox editPhase(int turn, BranchOrigin origin) {
        Objects.checkIndex(turn, history.positions().size());
        if (turn == history.positions().size() - 1 && editable())
            return this;
        return drafts.computeIfAbsent(turn, index -> {
            String name = title.substring(0, Math.min(title.length(), 160)) + " - alternative";
            Sandbox draft = branch(name, history, annotations.content(), origin);
            draft.rememberSavedContent();
            return draft;
        });
    }

    boolean ordersChanged(int turn) {
        Sandbox draft = drafts.get(turn);
        if (draft == null)
            return false;
        var before = history.positions().get(turn).orders();
        var after = draft.position().orders();
        return before.size() != after.size()
                || before.stream().anyMatch(order -> Collections.frequency(before, order) != Collections.frequency(after, order));
    }

    Sandbox adjudicatePhase(int turn) {
        Objects.checkIndex(turn, history.positions().size());
        if (turn == history.positions().size() - 1 && editable()) {
            adjudicate();
            return this;
        }
        Sandbox draft = drafts.get(turn);
        if (draft == null || turn < history.positions().size() - 1 && !ordersChanged(turn))
            throw new IllegalArgumentException("Change orders in this historical phase before adjudicating a new branch.");
        draft.adjudicate();
        drafts.remove(turn);
        if (turn < history.positions().size() - 1)
            return draft;
        state = draft.state;
        sourceHistory = draft.sourceHistory;
        branchTurn = draft.branchTurn;
        history = draft.history;
        annotations = new MoveNotes(history, "sandbox:" + id);
        annotations.replace(draft.annotations.content());
        cancel();
        return this;
    }

    private List<Map<String, Object>> draftStates() {
        return drafts.entrySet().stream().filter(entry -> entry.getValue().dirty())
                .map(entry -> object("turn", entry.getKey(), "sandbox", entry.getValue().projectState())).toList();
    }

    /** Starts a new continuation, retaining the prefix and its annotations. */
    public void editFrom(int turn) {
        if (branchOrigin != null)
            throw new IllegalArgumentException("Create a new branch to continue from another phase.");
        if (turn < 0 || turn >= history.positions().size())
            throw new IllegalArgumentException("Choose a recorded phase.");
        GameHistory.Position selected = history.positions().get(turn);
        GameState restored = restoreState(history, turn);
        var prefix = new ArrayList<>(history.positions().subList(0, turn + 1));
        GameHistory source = new GameHistory(history.rulesetId(), prefix);
        prefix.set(turn, new GameHistory.Position(null, "SANDBOX", selected.moment(), restored.board(),
                selected.orders(), List.of(), dislodged(restored),
                true, true, false, selected.reportedCenters(), null));
        MoveNotes rebased = annotations.rebase(history, new GameHistory(RULESET, prefix));
        sourceHistory = source;
        branchTurn = turn;
        state = restored;
        history = new GameHistory(RULESET, prefix);
        annotations = rebased;
        cancel();
    }

    private static GameState restoreState(GameHistory history, int turn) {
        var selected = history.positions().get(turn);
        requireBoard(selected);
        if (selected.moment().gamePhase().isMovement())
            return new GameState_Movement(selected.moment(), selected.board());
        int start = turn - 1;
        while (start >= 0 && !history.positions().get(start).moment().gamePhase().isMovement())
            start--;
        if (start < 0)
            throw new IllegalArgumentException("This phase needs its preceding movement phase to restore "
                    + "retreat or winter rules. Choose a movement phase.");
        var first = history.positions().get(start);
        requireBoard(first);
        Game game = Game.fromState(new GameState_Movement(first.moment(), first.board()));
        for (int index = start; index < turn; index++) {
            var frame = history.positions().get(index);
            requireBoard(frame);
            if (!frame.ordersKnown())
                throw new IllegalArgumentException("Orders are unavailable for a preceding phase. "
                        + "Choose a movement phase to start editing.");
            verifyPosition(game.snapshot(), frame);
            if (game.phase().isMovement())
                game.resolveMovement(movementOrders(game.snapshot(), frame.orders()));
            else if (game.phase().isRetreat())
                game.resolveRetreats(retreatOrders(game.snapshot(), frame.orders()));
            else
                throw new IllegalArgumentException("Cannot restore this phase from the recorded timeline.");
        }
        verifyPosition(game.snapshot(), selected);
        return game.snapshot();
    }

    private static void requireBoard(GameHistory.Position position) {
        if (position.board() == null
                || position.moment().gamePhase().isRetreat() && !position.dislodgementsKnown())
            throw new IllegalArgumentException("Editing requires an available board and known dislodgements.");
        if (position.moment().gamePhase().isMovement() && !position.dislodged().isEmpty())
            throw new IllegalArgumentException("A movement phase cannot contain dislodged units.");
    }

    private static Map<Province, String> unitPositions(Map<UnitId, Province> units) {
        Map<Province, String> result = new EnumMap<>(Province.class);
        units.forEach((unit, province) -> result.put(province, unit.owner() + "/" + unit.unitType()));
        return result;
    }

    private static Map<UnitId, Province> dislodged(GameState state) {
        Map<UnitId, Province> result = new LinkedHashMap<>();
        if (state instanceof GameState_Retreats retreats)
            retreats.movementResult().dislodgements().forEach(
                    (unit, detail) -> result.put(unit, detail.displacedFrom()));
        return result;
    }

    private static void verifyPosition(GameState state, GameHistory.Position frame) {
        if (!state.moment().equals(frame.moment())
                || !unitPositions(state.board().locations()).equals(unitPositions(frame.board().locations()))
                || !state.board().owners().equals(frame.board().owners())
                || !unitPositions(dislodged(state)).equals(unitPositions(frame.dislodged())))
            throw new IllegalArgumentException("The recorded phase cannot be reproduced by the sandbox engine. "
                    + "Choose its preceding movement phase to start a new continuation.");
    }

    private static UnitId issuingUnit(Map<UnitId, Province> units, GameHistory.Submission order) {
        return units.entrySet().stream().filter(entry -> entry.getKey().owner() == order.owner()
                        && entry.getKey().unitType() == order.unitType()
                        && Province.equalsIgnoreCoast(entry.getValue(), order.origin()))
                .map(Map.Entry::getKey).findFirst().orElseThrow(() ->
                        new IllegalArgumentException("No issuing unit for " + DiplomacyText.orderText(order)
                                + ". Clear or replace this order before adjudicating."));
    }

    private static List<Order> movementOrders(GameState state, List<GameHistory.Submission> submitted) {
        List<Order> result = new ArrayList<>();
        for (var order : submitted) {
            if (!Set.of(OrderType.HOLD, OrderType.MOVE, OrderType.SUPPORT, OrderType.CONVOY)
                    .contains(order.orderType()))
                throw new IllegalArgumentException("Unexpected movement order: " + DiplomacyText.orderText(order));
            result.add(new Order(issuingUnit(state.board().locations(), order), order.orderType(),
                    order.target(), order.auxiliaryTarget()));
        }
        return result;
    }

    private static List<RetreatOrder> retreatOrders(GameState state, List<GameHistory.Submission> submitted) {
        List<RetreatOrder> result = new ArrayList<>();
        for (var order : submitted) {
            if (order.orderType() != OrderType.RETREAT && order.orderType() != OrderType.DESTROY)
                throw new IllegalArgumentException("Unexpected retreat order: " + DiplomacyText.orderText(order));
            UnitId unit = issuingUnit(dislodged(state), order);
            if (order.orderType() == OrderType.RETREAT && order.target() != null)
                result.add(new RetreatOrder(unit, order.target()));
        }
        return result;
    }

    public String prompt() {
        if (!editable())
            return "Select a phase to edit its orders and adjudicate a continuation.";
        if (isRetreat())
            return origin == null ? "Click a dislodged unit, then its destination; click it again to disband."
                    : DiplomacyText.unitText(unitAt(origin), origin)
                    + ": click a legal retreat destination or here to disband. Esc cancels.";
        if (isAdjustment())
            return origin == null ? "Click an empty home center to build, or a unit twice to disband. "
                    + adjustmentSummary()
                    : DiplomacyText.unitText(unitAt(origin), origin)
                    + ": click here again to disband. Esc cancels.";
        if (origin == null)
            return "Click a unit to enter its order.";
        String unit = DiplomacyText.unitText(unitAt(origin), origin);
        if (mode == OrderType.MOVE)
            return unit + ": click a destination, click here to hold, or press S / C. Esc cancels.";
        if (supported == null)
            return unit + ": " + mode + " - click the unit/province to "
                    + (mode == OrderType.SUPPORT ? "support." : "convoy.");
        return unit + ": " + mode + " " + supported + " - click "
                + (mode == OrderType.SUPPORT ? supported + " again to support-hold, or " : "")
                + "its destination. Esc cancels.";
    }

    public void cancel() {
        origin = null;
        supported = null;
        mode = OrderType.MOVE;
    }

    public void mode(OrderType type) {
        requireEditable();
        if (!state.moment().gamePhase().isMovement())
            throw new IllegalArgumentException("Support and convoy orders are only available during movement.");
        if (origin == null)
            throw new IllegalArgumentException("Click the issuing unit first.");
        if (type != OrderType.SUPPORT && type != OrderType.CONVOY)
            throw new IllegalArgumentException("Choose support or convoy.");
        if (type == OrderType.CONVOY && (unitAt(origin).unitType() != UnitType.FLEET
                || !origin.geography.canConvoy()))
            throw new IllegalArgumentException("Only a fleet in water or a strait can convoy.");
        mode = type;
        supported = null;
    }

    /** Multiple choices require the user to choose the fleet's destination coast. */
    public List<Province> destinations(Province clicked) {
        if (isAdjustment() || origin == null || mode != OrderType.MOVE || unitAt(origin).unitType() != UnitType.FLEET
                || Province.equalsIgnoreCoast(origin, clicked) || clicked.parent != null || clicked.coasts().isEmpty())
            return List.of(clicked);
        var choices = clicked.coasts().stream()
                .filter(coast -> isRetreat() ? legalRetreat(unitAt(origin), coast)
                        : OrderForms.isPotentialMove(UnitType.FLEET, origin, coast)).toList();
        if (choices.isEmpty())
            throw new IllegalArgumentException("This fleet cannot move to " + clicked.fullName + ".");
        return choices;
    }

    public boolean click(Province clicked) {
        requireEditable();
        Objects.requireNonNull(clicked);
        if (origin == null) {
            UnitId unit = unitAt(clicked);
            if (unit == null)
                throw new IllegalArgumentException("Click a unit to start an order.");
            origin = locations().get(unit);
            return false;
        }
        UnitId unit = unitAt(origin);
        if (isRetreat()) {
            Province destination = unit.unitType() == UnitType.ARMY ? Province.canonical(clicked) : clicked;
            return submit(new GameHistory.Submission(unit.owner(), unit.unitType(), origin,
                    Province.equalsIgnoreCoast(origin, destination) ? OrderType.DESTROY : OrderType.RETREAT,
                    Province.equalsIgnoreCoast(origin, destination) ? null : destination, null, null));
        }
        if (isAdjustment()) {
            if (!Province.equalsIgnoreCoast(origin, clicked))
                throw new IllegalArgumentException("Click the selected unit again to disband, or Esc to cancel.");
            return submit(new GameHistory.Submission(unit.owner(), unit.unitType(), origin,
                    OrderType.DESTROY, null, null, null));
        }
        if (mode != OrderType.MOVE && supported == null) {
            UnitId target = unitAt(clicked);
            if (target == null || Province.equalsIgnoreCoast(origin, clicked))
                throw new IllegalArgumentException("Choose another unit's province.");
            if (mode == OrderType.CONVOY && (target.unitType() != UnitType.ARMY || !clicked.hasCoast()))
                throw new IllegalArgumentException("Choose an army in a coastal province or strait.");
            supported = position().board().locationOf(target);
            return false;
        }
        GameHistory.Submission order;
        if (mode == OrderType.MOVE) {
            Province destination = unit.unitType() == UnitType.ARMY ? Province.canonical(clicked) : clicked;
            boolean hold = Province.equalsIgnoreCoast(origin, destination);
            order = new GameHistory.Submission(unit.owner(), unit.unitType(), origin,
                    hold ? OrderType.HOLD : OrderType.MOVE, hold ? null : destination, null,
                    !hold && unit.unitType() == UnitType.ARMY
                            && !OrderForms.isDirectMove(unit.unitType(), origin, destination) ? true : null);
        } else {
            Province destination = Province.canonical(clicked);
            boolean hold = mode == OrderType.SUPPORT && Province.equalsIgnoreCoast(supported, destination);
            order = new GameHistory.Submission(unit.owner(), unit.unitType(), origin, mode,
                    supported, hold ? null : destination, null);
        }
        return submit(order);
    }

    public boolean submit(GameHistory.Submission order) {
        requireEditable();
        validate(order);
        var orders = new ArrayList<>(position().orders());
        orders.removeIf(existing -> Province.equalsIgnoreCoast(existing.origin(), order.origin()));
        orders.add(order);
        orders.sort(Comparator.comparing(GameHistory.Submission::owner)
                .thenComparing(GameHistory.Submission::origin, Comparator.nullsLast(Comparator.naturalOrder())));
        boolean changed = !orders.equals(position().orders());
        if (changed)
            replaceOrders(orders);
        cancel();
        return changed;
    }

    public GameHistory.Submission selectedOrder() {
        return orderAt(origin);
    }

    public GameHistory.Submission orderAt(Province province) {
        if (province == null)
            return null;
        return position().orders().stream()
                .filter(order -> Province.equalsIgnoreCoast(order.origin(), province)).findFirst().orElse(null);
    }

    public boolean clearOrder() {
        return clearOrder(origin);
    }

    public boolean clearOrder(Province province) {
        return removeOrder(orderAt(province));
    }

    public boolean removeOrder(GameHistory.Submission order) {
        requireEditable();
        if (order == null || !position().orders().contains(order))
            throw new IllegalArgumentException("Select a unit that has an order to clear, or select its Order list row.");
        var orders = new ArrayList<>(position().orders());
        orders.remove(order);
        replaceOrders(orders);
        cancel();
        return true;
    }

    private Map<UnitId, Province> locations() {
        return isRetreat() ? position().dislodged() : position().board().locations();
    }

    public UnitId unitAt(Province province) {
        return locations().entrySet().stream()
                .filter(entry -> Province.equalsIgnoreCoast(entry.getValue(), province))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private void validate(GameHistory.Submission order) {
        if (isAdjustment() && order.orderType() == OrderType.BUILD) {
            var input = adjustmentInput();
            var build = new BuildOrder(order.owner(), order.unitType(), order.origin());
            if (order.target() != null || order.auxiliaryTarget() != null || order.viaConvoy() != null
                    || AdjustmentProcessor.validateBuildSite(input, build, state.board().locations()) != null)
                throw new IllegalArgumentException("Build at an empty, owned home center; fleets need a coast.");
            requireCapacity(order, new BalanceCalculator().calculate(input).get(order.owner()).availableBuilds());
            return;
        }
        UnitId unit = unitAt(order.origin());
        if (unit == null || unit.owner() != order.owner() || unit.unitType() != order.unitType()
                || locations().get(unit) != order.origin())
            throw new IllegalArgumentException("Invalid order for this unit or destination.");
        if (isRetreat() || isAdjustment()) {
            if (order.auxiliaryTarget() != null || order.viaConvoy() != null)
                throw new IllegalArgumentException("Retreat and winter orders cannot support or convoy.");
            if (isRetreat() && order.orderType() == OrderType.RETREAT && order.target() != null) {
                if (!legalRetreat(unit, order.target()))
                    throw new IllegalArgumentException("Illegal retreat: avoid occupied provinces, standoffs, "
                            + "the attacker's origin and destinations this unit cannot reach.");
                return;
            }
            if (order.orderType() != OrderType.DESTROY || order.target() != null)
                throw new IllegalArgumentException("Choose a legal retreat, disband or winter build.");
            if (isAdjustment())
                requireCapacity(order, new BalanceCalculator().calculate(adjustmentInput())
                        .get(order.owner()).requiredDisbands());
            return;
        }
        if (!OrderForms.isValidMovementOrder(order, order.origin()))
            throw new IllegalArgumentException("Invalid order for this unit or destination.");
        if (order.orderType() == OrderType.SUPPORT || order.orderType() == OrderType.CONVOY) {
            UnitId target = unitAt(order.target());
            if (target == null || target.equals(unit))
                throw new IllegalArgumentException("Choose another unit to support or convoy.");
            if (order.orderType() == OrderType.CONVOY && target.unitType() != UnitType.ARMY)
                throw new IllegalArgumentException("Only armies can be convoyed.");
            if (order.orderType() == OrderType.SUPPORT && order.auxiliaryTarget() != null) {
                Province from = position().board().locationOf(target);
                boolean reachable = order.auxiliaryTarget().representations().stream()
                        .anyMatch(to -> OrderForms.isPotentialMove(target.unitType(), from, to));
                if (!reachable)
                    throw new IllegalArgumentException("The supported unit cannot move to that destination.");
            }
        }
    }

    private void replaceOrders(List<GameHistory.Submission> orders) {
        var before = position();
        var positions = new ArrayList<>(history.positions());
        positions.set(positions.size() - 1, new GameHistory.Position(null, "SANDBOX",
                before.moment(), before.board(), orders, List.of(), before.dislodged(), true, true, false,
                before.reportedCenters(), null));
        updateHistory(new GameHistory(history.rulesetId(), positions));
    }

    private void updateHistory(GameHistory next) {
        annotations = annotations.rebase(history, next);
        history = next;
    }

    private boolean legalRetreat(UnitId unit, Province destination) {
        return RetreatProcessor.isLegalRetreat(new RetreatOrder(unit, destination),
                ((GameState_Retreats) state).movementResult());
    }

    private AdjustmentInput adjustmentInput() {
        if (!(state instanceof GameState_Adjustments adjustments))
            throw new IllegalArgumentException("Builds and winter disbands require a winter phase.");
        return new AdjustmentInput(state.moment().year(), adjustments.fallRetreatResult(),
                state.board().owners(), List.of());
    }

    private void requireCapacity(GameHistory.Submission order, int allowance) {
        long others = position().orders().stream().filter(existing -> existing.owner() == order.owner()
                && existing.orderType() == order.orderType()
                && !Province.equalsIgnoreCoast(existing.origin(), order.origin())).count();
        if (others >= allowance)
            throw new IllegalArgumentException(order.owner() + " has no remaining "
                    + (order.orderType() == OrderType.BUILD ? "builds." : "required disbands."));
    }

    public List<GameHistory.Submission> buildOptions(Province province) {
        var input = adjustmentInput();
        Province site = Province.canonical(province);
        Nation owner = state.board().ownerOf(site);
        if (owner == null)
            throw new IllegalArgumentException("Choose an empty, owned home center.");
        var choices = new ArrayList<GameHistory.Submission>();
        for (UnitType type : UnitType.values())
            for (Province location : site.representations())
                if (AdjustmentProcessor.validateBuildSite(input, new BuildOrder(owner, type, location),
                        state.board().locations()) == null)
                    choices.add(new GameHistory.Submission(owner, type, location, OrderType.BUILD,
                            null, null, null));
        if (choices.isEmpty())
            throw new IllegalArgumentException("Choose an empty, owned home center.");
        requireCapacity(choices.getFirst(),
                new BalanceCalculator().calculate(input).get(owner).availableBuilds());
        return List.copyOf(choices);
    }

    private String adjustmentSummary() {
        var parts = new ArrayList<String>();
        new BalanceCalculator().calculate(adjustmentInput()).forEach((nation, balance) -> {
            if (!balance.isBalanced())
                parts.add(DiplomacyText.countryName(nation) + ": "
                        + (balance.availableBuilds() > 0 ? balance.availableBuilds() + " build(s)"
                        : balance.requiredDisbands() + " disband(s)"));
        });
        return parts.isEmpty() ? "No adjustments required." : String.join("; ", parts) + ".";
    }

    public String adjudicationSummary() {
        requireEditable();
        if (origin != null)
            throw new IllegalArgumentException("Finish the pending order or press Esc before adjudicating.");
        if (isRetreat())
            return "Unordered dislodged units are disbanded. Colliding retreats disband all involved units.";
        if (isAdjustment())
            return adjustmentSummary() + "\nUnused builds are waived; missing required disbands are automatic.";
        return "Units without orders hold. Retreat phases without dislodgements are skipped.";
    }

    private void requireEditable() {
        if (!editable())
            throw new IllegalArgumentException("Create a new branch before entering or adjudicating orders.");
    }

    public void adjudicate() {
        adjudicationSummary();
        if (position().reportedCenters() != null && Arrays.stream(Province.values())
                .anyMatch(p -> p.parent == null && p.supplyCenter && !position().reportedCenters().contains(p)))
            throw new IllegalArgumentException("Adjudication requires complete supply-center ownership data.");
        var game = Game.fromState(state);
        var record = new GameRecordBuilder(id, RULESET, game);
        var moment = new TimedGameMoment(state.moment().year(), state.moment().gamePhase(), Instant.EPOCH);
        if (isRetreat()) {
            record.resolveRetreats(retreatOrders(state, position().orders()), moment);
        } else if (isAdjustment()) {
            List<AdjustmentOrder> orders = new ArrayList<>();
            for (var order : position().orders())
                orders.add(switch (order.orderType()) {
                    case BUILD -> new BuildOrder(order.owner(), order.unitType(), order.origin());
                    case DESTROY -> new DisbandOrder(order.owner(), issuingUnit(state.board().locations(), order));
                    case WAIVE -> new WaiveOrder(order.owner());
                    default -> throw new IllegalArgumentException("Unexpected winter order: "
                            + DiplomacyText.orderText(order));
                });
            record.resolveAdjustments(orders, moment);
        } else {
            record.resolveMovement(movementOrders(state, position().orders()), moment);
        }
        GameState next = game.snapshot();
        var resolved = GameHistory.from(record.build(), next, "SANDBOX").positions();
        var before = resolved.getFirst();
        var after = resolved.getLast();
        var positions = new ArrayList<>(history.positions());
        positions.set(positions.size() - 1, new GameHistory.Position(null, "RESOLVED",
                before.moment(), before.board(), position().orders(), before.annotations(), before.dislodged(),
                true, true, false));
        positions.add(new GameHistory.Position(null, "SANDBOX", after.moment(), after.board(),
                List.of(), List.of(), after.dislodged(), true, true, false));
        updateHistory(new GameHistory(history.rulesetId(), positions));
        state = next;
    }

    public static Sandbox read(Path path) throws IOException {
        Sandbox sandbox = decode(readDocument(path));
        sandbox.file = path.toAbsolutePath().normalize();
        return sandbox;
    }

    private static Sandbox decode(Map<String, Object> root) {
        return decode(root, true);
    }

    private static Sandbox decode(Map<String, Object> root, boolean allowDrafts) {
        checkSchema(root);
        var saved = GameHistoryJson.read(json(JSON.object(root.get("history"), "$.history")));
        boolean legacy = LEGACY_SCHEMA.equals(root.get("schema"));
        if (saved.positions().isEmpty() || legacy && saved.positions().size() != 1)
            throw new IllegalArgumentException("Expected a sandbox with an editable current phase.");
        if (!legacy && !RULESET.equals(root.get("engineRuleset")))
            throw new IllegalArgumentException("This sandbox uses a different adjudication configuration.");
        UUID id = UUID.fromString(JSON.string(root.get("id"), "$.id"));
        String title = JSON.string(root.get("title"), "$.title");
        Sandbox sandbox;
        int firstReplay = 0;
        boolean hasSource = SCHEMA.equals(root.get("schema")) || BRANCH_SCHEMA.equals(root.get("schema"))
                || SOURCE_SCHEMA.equals(root.get("schema"));
        if (hasSource && root.get("sourceHistory") != null) {
            GameHistory source = GameHistoryJson.read(json(JSON.object(root.get("sourceHistory"), "$.sourceHistory")));
            sandbox = new Sandbox(id, title, source);
            firstReplay = JSON.integer(root.get("branchTurn"), "$.branchTurn");
            if (firstReplay < -1 || firstReplay >= source.positions().size()
                    || firstReplay >= saved.positions().size())
                throw new IllegalArgumentException("Invalid sandbox branch phase.");
            if (firstReplay == -1) {
                if (!saved.equals(source))
                    throw new IllegalArgumentException("The copied game differs from its saved source history.");
            } else {
                sandbox.editFrom(firstReplay);
                if (!sandbox.history.positions().subList(0, firstReplay)
                        .equals(saved.positions().subList(0, firstReplay)))
                    throw new IllegalArgumentException("The sandbox's recorded prefix has changed.");
            }
        } else {
            sandbox = new Sandbox(id, title, saved.positions().getFirst());
            sandbox.history = new GameHistory(saved.rulesetId(), sandbox.history.positions());
            sandbox.annotations = new MoveNotes(sandbox.history, "sandbox:" + sandbox.id);
        }
        // Replay restores retreat restrictions and winter state that board snapshots cannot supply.
        for (int index = firstReplay; index >= 0 && index < saved.positions().size(); index++) {
            var frame = saved.positions().get(index);
            if (sandbox.sourceHistory != null) {
                sandbox.replaceOrders(frame.orders());
            } else {
                Set<Province> issued = EnumSet.noneOf(Province.class);
                for (var order : frame.orders()) {
                    if (order.origin() == null || !issued.add(Province.canonical(order.origin())))
                        throw new IllegalArgumentException("Duplicate or missing order origin in sandbox.");
                    sandbox.submit(order);
                }
            }
            if (index < saved.positions().size() - 1)
                sandbox.adjudicate();
            if (!sandbox.history.positions().get(index).equals(frame))
                throw new IllegalArgumentException("Sandbox replay differs at phase " + (index + 1)
                        + "; its saved position or results cannot be reproduced.");
        }
        if (hasSource || ANNOTATION_SCHEMA.equals(root.get("schema")))
            sandbox.annotations.replace(sandbox.annotations.decode(root.get("annotations")));
        if ((SCHEMA.equals(root.get("schema")) || BRANCH_SCHEMA.equals(root.get("schema")))
                && JSON.required(root, "branchOrigin", "$") != null) {
            var link = JSON.object(root.get("branchOrigin"), "$.branchOrigin");
            BranchOrigin origin = new BranchOrigin(
                    JSON.string(link.get("documentId"), "$.branchOrigin.documentId"),
                    JSON.string(link.get("title"), "$.branchOrigin.title"),
                    JSON.integer(link.get("turn"), "$.branchOrigin.turn"),
                    new GameMoment(JSON.integer(link.get("year"), "$.branchOrigin.year"),
                            GamePhase.valueOf(JSON.string(link.get("phase"), "$.branchOrigin.phase"))),
                    JSON.string(link.get("fingerprint"), "$.branchOrigin.fingerprint"));
            if (origin.documentId().equals("sandbox:" + id) || origin.turn() != sandbox.branchTurn
                    || sandbox.sourceHistory == null || !origin.matches(sandbox.sourceHistory))
                throw new IllegalArgumentException("The branch link does not match its saved source phase.");
            sandbox.branchOrigin = origin;
        }
        if (SCHEMA.equals(root.get("schema"))) {
            var drafts = JSON.array(JSON.required(root, "drafts", "$"), "$.drafts");
            if (!allowDrafts && !drafts.isEmpty())
                throw new IllegalArgumentException("A phase draft cannot contain other drafts.");
            for (Object value : drafts) {
                var row = JSON.object(value, "draft");
                int turn = JSON.integer(row.get("turn"), "draft.turn");
                Sandbox draft = restoreProject(row.get("sandbox"), false);
                if (turn < (sandbox.branchOrigin == null ? 0 : sandbox.branchOrigin.turn())
                        || turn >= sandbox.history.positions().size() || draft.history.positions().size() != turn + 1
                        || draft.branchOrigin == null || draft.branchOrigin.turn() != turn
                        || !draft.branchOrigin.documentId().equals("sandbox:" + sandbox.id)
                        || !draft.branchOrigin.matches(sandbox.history)
                        || turn == sandbox.history.positions().size() - 1 && sandbox.editable()
                        || sandbox.drafts.putIfAbsent(turn, draft) != null)
                    throw new IllegalArgumentException("Invalid sandbox phase draft.");
            }
        }
        sandbox.rememberSavedContent();
        return sandbox;
    }

    private static Map<String, Object> readDocument(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES)
            throw new IOException("Sandbox files must be at most 4 MiB.");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        var root = JSON.object(JsonReader.read(text), "$");
        checkSchema(root);
        return root;
    }

    private static void checkSchema(Map<String, Object> root) {
        if (!SCHEMA.equals(root.get("schema")) && !BRANCH_SCHEMA.equals(root.get("schema"))
                && !SOURCE_SCHEMA.equals(root.get("schema"))
                && !ANNOTATION_SCHEMA.equals(root.get("schema"))
                && !HISTORY_SCHEMA.equals(root.get("schema"))
                && !LEGACY_SCHEMA.equals(root.get("schema")))
            throw new IllegalArgumentException("Expected an editable .sandbox.json file.");
    }

    private Map<String, Object> encode() {
        return object("schema", SCHEMA, "engineRuleset", RULESET, "id", id.toString(), "title", title,
                "history", JsonReader.read(GameHistoryJson.write(history)),
                "sourceHistory", sourceHistory == null ? null : JsonReader.read(GameHistoryJson.write(sourceHistory)),
                "branchTurn", branchTurn,
                "branchOrigin", branchOrigin == null ? null : object(
                        "documentId", branchOrigin.documentId(), "title", branchOrigin.title(),
                        "turn", branchOrigin.turn(), "year", branchOrigin.moment().year(),
                        "phase", branchOrigin.moment().gamePhase().name(), "fingerprint", branchOrigin.fingerprint()),
                "annotations", annotations.encode(), "drafts", draftStates());
    }

    Map<String, Object> projectState() {
        return object("content", encode(), "file", file == null ? null : file.toString(),
                "savedHistory", savedHistory == null ? null : JsonReader.read(GameHistoryJson.write(savedHistory)),
                "savedSourceHistory", savedSourceHistory == null ? null
                        : JsonReader.read(GameHistoryJson.write(savedSourceHistory)),
                "savedBranchTurn", savedBranchTurn, "savedAnnotations", savedAnnotations, "savedTitle", savedTitle,
                "savedDrafts", savedDrafts);
    }

    static Sandbox restoreProject(Object value) {
        return restoreProject(value, true);
    }

    private static Sandbox restoreProject(Object value, boolean allowDrafts) {
        var state = JSON.object(value, "sandbox");
        Sandbox sandbox = decode(JSON.object(state.get("content"), "sandbox.content"), allowDrafts);
        sandbox.savedTitle = state.containsKey("savedTitle")
                ? checkedTitle(JSON.string(state.get("savedTitle"), "sandbox.savedTitle")) : sandbox.title;
        sandbox.file = ViewerProject.path(state.get("file"));
        sandbox.savedHistory = state.get("savedHistory") == null ? null
                : GameHistoryJson.read(json(state.get("savedHistory")));
        sandbox.savedSourceHistory = state.get("savedSourceHistory") == null ? null
                : GameHistoryJson.read(json(state.get("savedSourceHistory")));
        sandbox.savedBranchTurn = JSON.integer(state.get("savedBranchTurn"), "sandbox.savedBranchTurn");
        sandbox.savedAnnotations = JSON.string(state.get("savedAnnotations"), "sandbox.savedAnnotations");
        JSON.object(JsonReader.read(sandbox.savedAnnotations), "sandbox.savedAnnotations");
        sandbox.savedDrafts = state.containsKey("savedDrafts")
                ? JSON.string(state.get("savedDrafts"), "sandbox.savedDrafts") : "[]";
        JSON.array(JsonReader.read(sandbox.savedDrafts), "sandbox.savedDrafts");
        return sandbox;
    }

    public void write(Path path) throws IOException {
        Path target = path.toAbsolutePath().normalize();
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sandbox.json"))
            throw new IOException("Choose a separate .sandbox.json file.");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !id.toString().equals(readDocument(target).get("id")))
            throw new IOException("That file belongs to another sandbox. Choose a different filename.");
        byte[] bytes = json(encode()).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES)
            throw new IOException("Sandbox files must be at most 4 MiB.");
        Path temporary = Files.createTempFile(target.getParent(), ".jreferee-sandbox-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        file = target;
        rememberSavedContent();
    }

    /** Each export receives its own identity, preserving earlier exported snapshots. */
    public String export(Path database) throws IOException, SQLException {
        if (Files.exists(database))
            new GameLibrary(database);
        String key = UUID.randomUUID().toString();
        URI uri = URI.create("urn:uuid:" + key);
        var positions = new ArrayList<>(history.positions());
        var current = position();
        if (editable())
            positions.set(positions.size() - 1, new GameHistory.Position(null, "SANDBOX_EXPORT",
                    current.moment(), current.board(), current.orders(), current.annotations(), current.dislodged(),
                    true, true, false, current.reportedCenters(), null));
        GameHistory snapshot = new GameHistory(history.rulesetId(), positions);
        String payload = GameHistoryJson.write(snapshot);
        try (GameCatalog catalog = new GameCatalog(new SQLiteCatalogStore(database))) {
            return catalog.catalog(new GameSourceReference(GameSource.JREFEREE_RECORD, key, uri, uri),
                    title, null, payload, SourceFingerprints.sha256Hex(payload),
                    positions.size()).id().value().toString();
        }
    }
}
