package game;

import contracts.Snapshot;
import domain.GamePhase;
import domain.Nation;
import game.press.PressLedger;
import game.press.PressMessage;
import game.press.Pressable;
import phase.Order;
import phase.PhaseInput;
import phase.PhaseResult;
import phase.Processor;
import phase.AdjustmentInput;
import phase.adjustments.AdjustmentOrder;
import phase.adjustments.AdjustmentProcessor;
import phase.adjustments.AdjustmentResult;
import phase.MovementInput;
import phase.movement.MovementProcessor;
import phase.movement.MovementResult;
import phase.RetreatInput;
import phase.retreats.RetreatOrder;
import phase.retreats.RetreatProcessor;
import phase.retreats.RetreatResult;
import static domain.Constants.STARTING_YEAR;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

import org.jetbrains.annotations.Nullable;


/**
 * Stateful Diplomacy game (phase-transition) representation & orchestrator.
 *
 * <p>`Game` owns the current BoardState, year, and phase. The individual phase
 * `Processor`s remain responsible for their own adjudication rules.<br>
 * `Game` builds the correct input, invokes the appropriate processor, applies the result to
 * the persistent board, and advances to the next phase.</p>
 *
 * @author Evan B.
 */
public class Game
        implements Orchestrator, Snapshot<GameState>, Pressable {


    private final Processor<MovementInput, MovementResult>
                        movementProcessor;

    private final Processor<RetreatInput, RetreatResult>
                        retreatProcessor;

    private final Processor<AdjustmentInput, AdjustmentResult>
                        adjustmentProcessor;

    @Deprecated  // Press will (probably) be handled elsewhere, for now --> deprecated [ @ 11-04-26 ]
    private final       PressLedger pressLedger;

    @Deprecated  // this is unnecessary overhead [ @ 11-06-26 ]
    private final List<Processor<? extends PhaseInput, ? extends PhaseResult>>
                        processorHistory = new ArrayList<>();


    private @Nullable   GameState savedState;
    private             int savedProcessorCount;
    private             int savedPressCount;

    private             BoardState board;
    private             int year;
    private             GamePhase phase;

    /*
     * Stored only while a retreat phase is active. Retreat processing needs
     * the complete MovementResult for its dislodgement and standoff facts.
     */
    private MovementResult pendingMovement;

    /*
     * Stored after the Fall turn ends and consumed by Winter adjustments.
     * AdjustmentInput requires a RetreatResult even when no Fall units were
     * dislodged or no retreat orders were submitted.
     */
    private RetreatResult latestFallRetreat;

    /**
     * Creates a game at the start of Spring movement using standard phase
     * processor implementations.
     */
    public Game(int startingYear, BoardState initialBoard) {
        this(
                startingYear,
                initialBoard,
                new MovementProcessor(),
                new RetreatProcessor(),
                new AdjustmentProcessor(),
                new PressLedger());
    }

    /**
     * Creates a game at the start of Spring movement using supplied processors.
     *
     * <p>This overload permits a caller to supply a configured movement policy
     * or test double without making BoardState responsible for processors.</p>
     */
    public Game(
            int startingYear,
            BoardState initialBoard,
            Processor<MovementInput, MovementResult> movementProcessor,
            Processor<RetreatInput, RetreatResult> retreatProcessor,
            Processor<AdjustmentInput, AdjustmentResult> adjustmentProcessor
    ) {
        this(
                startingYear,
                initialBoard,
                movementProcessor,
                retreatProcessor,
                adjustmentProcessor,
                new PressLedger());
    }

    /**
     * Creates a game at the start of Spring movement using supplied processors
     * and press ledger.
     *
     * <p>The supplied ledger permits callers to restore a persisted press
     * timeline before the game begins.</p>
     */
    public Game(
            int startingYear,
            BoardState initialBoard,
            Processor<MovementInput, MovementResult> movementProcessor,
            Processor<RetreatInput, RetreatResult> retreatProcessor,
            Processor<AdjustmentInput, AdjustmentResult> adjustmentProcessor,
            PressLedger pressLedger
    ) {

        if (startingYear < STARTING_YEAR)
            throw new IllegalArgumentException("startingYear must be at least " + STARTING_YEAR);

        this.year = startingYear;
        this.phase = GamePhase.SPRING_MOVEMENT;
        this.board = Objects.requireNonNull(initialBoard, "initialBoard");

        this.movementProcessor = Objects.requireNonNull(movementProcessor, "movementProcessor");
        this.retreatProcessor = Objects.requireNonNull(retreatProcessor, "retreatProcessor");
        this.adjustmentProcessor = Objects.requireNonNull(adjustmentProcessor, "adjustmentProcessor");
        this.pressLedger = Objects.requireNonNull(pressLedger, "pressLedger");

    }

    // Static constructors \\

    /**
     * Creates a new game at the supplied position using standard processors.
     * Press and processor histories start empty.
     */
    public static Game fromState(GameState state) {
        return fromState(
                state,
                new MovementProcessor(),
                new RetreatProcessor(),
                new AdjustmentProcessor());
    }

    /**
     * Creates a new game at the supplied position using the supplied processors.
     *
     * <p>GameState contains the board and pending phase results. Processor
     * configuration and histories are not part of it. The supplied processors
     * are used directly; use fresh instances for stateful implementations.</p>
     *
     * <p>Press and processor histories start empty. Restoring a position does
     * not resolve any orders or advance the phase.</p>
     */
    public static Game fromState(
            GameState state,
            Processor<MovementInput, MovementResult> movementProcessor,
            Processor<RetreatInput, RetreatResult> retreatProcessor,
            Processor<AdjustmentInput, AdjustmentResult> adjustmentProcessor
    ) {

        Objects.requireNonNull(state, "state");

        Game game = new Game(
                state.moment().year(),
                state.board(),
                movementProcessor,
                retreatProcessor,
                adjustmentProcessor);

        game.applyState(state);

        return game;

    }

    public int year() {
        return year;
    }

    public GamePhase phase() {
        return phase;
    }

    public BoardState board() {
        return board;
    }


    /**
     * Returns the current immutable position without changing the saved
     * checkpoint. Processor configuration, press, and history are excluded.
     */
    public GameState snapshot() {

        GameMoment moment = new GameMoment(year, phase);
        BoardState boardSnapshot =
                new BoardState(
                        this.board.locations(),
                        this.board.owners());

        return switch (phase) {
            case SPRING_MOVEMENT, FALL_MOVEMENT ->
                    new GameState_Movement(moment, boardSnapshot);

            case SPRING_RETREAT, FALL_RETREAT -> {
                if (pendingMovement == null)
                    throw new IllegalStateException(
                            "Retreat phase has no pending movement result");

                yield new GameState_Retreats(
                        moment,
                        boardSnapshot,
                        this.pendingMovement);
            }

            case WINTER_ADJUSTMENT -> {
                if (latestFallRetreat == null)
                    throw new IllegalStateException(
                            "Adjustment phase has no Fall retreat result");

                yield new GameState_Adjustments(
                        moment,
                        boardSnapshot,
                        this.latestFallRetreat);
            }

        };

    }

    /**
     * Returns the saved position, or null when no checkpoint is available.
     */
    @Override
    public @Nullable GameState getSnapshot() {
        return this.savedState;
    }

    /**
     * Saves the current position and history lengths, replacing any previous
     * checkpoint. Do not truncate a shared press ledger while it is saved.
     */
    @Override
    public void takeSnapshot() {
        GameState state = snapshot();
        savedProcessorCount = processorHistory.size();
        savedPressCount = pressLedger.size();
        savedState = state;
    }

    /**
     * Restores the saved position and discards later press and processor-history
     * entries. The checkpoint is consumed; restoring without one throws
     * IllegalStateException.
     *
     * <p>Processor configuration is retained. Mutable state inside custom
     * processors and records held by an external GameRecordBuilder are not
     * rewound. Use a separate game for speculative work on a recorded game.</p>
     */
    @Override
    public void restoreFromSnapshot() {
        GameState state = savedState;
        if (state == null)
            throw new IllegalStateException("No game snapshot has been taken");
        if (processorHistory.size() < savedProcessorCount || pressLedger.size() < savedPressCount)
            throw new IllegalStateException("History was shortened after the snapshot was taken");

        pressLedger.truncate(savedPressCount);
        processorHistory.subList(savedProcessorCount, processorHistory.size()).clear();
        applyState(state);
        savedState = null;
        savedProcessorCount = 0;
        savedPressCount = 0;
    }

    private void applyState(GameState state) {
        board = state.board();
        year = state.moment().year();
        phase = state.moment().gamePhase();
        pendingMovement = state instanceof GameState_Retreats retreats
                ? retreats.movementResult() : null;
        latestFallRetreat = state instanceof GameState_Adjustments adjustments
                ? adjustments.fallRetreatResult() : null;
    }
    /**
     * Records caller-created press in the current game year and phase.
     *
     * <p>Press does not modify board state, submitted orders, phase state, or
     * processor history. Delivery, notification, inbox, and network concerns
     * belong outside the core game model.</p>
     */
    @Override
    public PressMessage recordPress(PressMessage message) {

        Objects.requireNonNull(message, "message");

        GameMoment moment = message.moment();

        if (moment.year() != year || moment.gamePhase() != phase)
            throw new IllegalArgumentException("Press moment does not match the current game position");

        return pressLedger.append(message);

    }

    /**
     * Returns all recorded game press in chronological append order.
     * "Pulled through" method from `PressPane`
     */
    @Override
    public List<PressMessage> pressHistory() {
        return pressLedger.messages();
    }

    /**
     * Returns press visible to one nation in chronological append order.
     * "Pulled through" method from `PressPane`
     */
    @Override
    public List<PressMessage> pressVisibleTo(Nation nation) {
        return pressLedger.visibleTo(nation);
    }


    /**
     * Returns processors that have completed, non-errored phases, in chronological order.
     *
     * @deprecated Stores processor references only. Use
     * {@link game.record.GameRecordBuilder} for orders, results, and board history.
     */
    @Deprecated
    public List<Processor<
            ? extends PhaseInput,
            ? extends PhaseResult>> processorHistory()
    {
        return List.copyOf(processorHistory);  // copy of the references list
    }



    /**
     * Resolves the current Spring or Fall movement phase.
     *
     * <p>Units without submitted movement orders receive a HOLD order through
     * MovementProcessor. If no units are dislodged, the corresponding retreat
     * phase is skipped.</p>
     */
    @Override
    public MovementResult resolveMovement(Collection<Order> submittedOrders) {

        requireMovementPhase();

        MovementResult result = movementProcessor
                .process(
                        new MovementInput(
                                board.locations(),
                                immutableList(submittedOrders, "submittedOrders"))
                );

        processorHistory.add(movementProcessor);  // add to history (ps references list)

        if (phase == GamePhase.SPRING_MOVEMENT) {
            resolveSpringMovement(result);
        } else {
            resolveFallMovement(result);
        }

        return result;

    }

    /**
     * Resolves the current Spring or Fall retreat phase.
     *
     * <p>Missing retreat orders are allowed. The RetreatProcessor destroys
     * dislodged units that have no valid retreat order.</p>
     */
    @Override
    public RetreatResult resolveRetreats(Collection<RetreatOrder> submittedOrders) {

        requireRetreatPhase();

        if (pendingMovement == null)
            throw new IllegalStateException(
                    "Retreat phase has no pending movement result");

        RetreatResult result = retreatProcessor
                .process(
                        new RetreatInput(
                                pendingMovement,
                                immutableList(submittedOrders, "submittedOrders"))
                );

        processorHistory.add(retreatProcessor);  // add to history (ps references list)

        if (phase == GamePhase.SPRING_RETREAT) {
            board = board.after(result);
            pendingMovement = null;
            phase = GamePhase.FALL_MOVEMENT;
        } else {
            /*
             * Supply-center control changes only after the entire Fall turn.
             * This includes successful retreats into supply centers.
             */
            board = board.afterFallTurn(result);
            pendingMovement = null;
            latestFallRetreat = result;
            phase = GamePhase.WINTER_ADJUSTMENT;
        }

        return result;

    }

    /**
     * Resolves the current Winter adjustment phase.
     *
     * <p>Supply-center ownership has already been determined from the final
     * Fall board. The completed adjustment result becomes the next Spring
     * movement board.</p>
     */
    @Override
    public AdjustmentResult resolveAdjustments(Collection<AdjustmentOrder> submittedOrders) {

        if (phase != GamePhase.WINTER_ADJUSTMENT)
            throw new IllegalStateException(
                    "Cannot resolve adjustments during " + phase);

        if (latestFallRetreat == null)
            throw new IllegalStateException(
                    "Winter adjustments require a Fall retreat result");

        AdjustmentResult result = adjustmentProcessor
                .process(
                        new AdjustmentInput(
                                year,
                                latestFallRetreat,
                                board.owners(),
                                immutableList(submittedOrders, "submittedOrders"))
                );

        processorHistory.add(adjustmentProcessor);  // add to history (ps references list)

        board = board.after(result);
        latestFallRetreat = null;
        year++;
        phase = GamePhase.SPRING_MOVEMENT;

        return result;

    }

    private void resolveSpringMovement(MovementResult result) {

        /*
         * Spring occupation does not change supply-center control.
         */
        board = board.after(result);

        if (result.dislodgements().isEmpty()) {
            phase = GamePhase.FALL_MOVEMENT;
            return;
        }

        // do not add to history (ps references list) -- already recorded by this stage

        pendingMovement = result;
        phase = GamePhase.SPRING_RETREAT;

    }

    private void resolveFallMovement(MovementResult result) {

        /*
         * Make the post-movement board visible during any Fall retreat phase,
         * but do not update SC ownership yet: a retreat can still occupy and
         * capture a supply center.
         */
        board = board.after(result);

        if (!result.dislodgements().isEmpty()) {
            pendingMovement = result;
            phase = GamePhase.FALL_RETREAT;
            return;
        }

        /*
         * AdjustmentInput requires a RetreatResult. With no dislodgements,
         * processing an empty retreat list produces the equivalent final Fall
         * result without exposing a pointless retreat phase.
         */
        latestFallRetreat = retreatProcessor.process(
                new RetreatInput(result, List.of()));

        processorHistory.add(retreatProcessor);  // add to history (ps references list)

        board = board.afterFallTurn(latestFallRetreat);
        phase = GamePhase.WINTER_ADJUSTMENT;

    }

    private void requireMovementPhase() {
        if (!phase.isMovement()) {
            throw new IllegalStateException(
                    "Cannot resolve movement during " + phase);
        }
    }

    private void requireRetreatPhase() {
        if (!phase.isRetreat()) {
            throw new IllegalStateException(
                    "Cannot resolve retreats during " + phase);
        }
    }

    // small helper
    private static <T> List<T> immutableList(Collection<T> supplied, String argumentName) {
        return List.copyOf(
                Objects.requireNonNull(supplied, argumentName));
    }

}