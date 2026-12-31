package agents.simulation;

import agents.generation.ActionCandidate;
import agents.generation.ActionValidationError;
import agents.generation.CatalogActionValidator;
import agents.generation.LegalOrderCatalog;
import agents.generation.LegalOrderGenerator;
import contracts.OrderForm;
import domain.Nation;
import game.Game;
import game.GameState;
import game.TimedGameMoment;
import game.record.GameRecordBuilder;
import performance.PerformanceStats;
import phase.Order;
import phase.adjustments.AdjustmentOrder;
import phase.retreats.RetreatOrder;

import java.util.*;

/**
 * Resolves joint actions, with an optional "peek" that restores the game.
 *
 * <p>Each peek temporarily advances a supplied game, captures the resulting
 * position, and restores the game. Every living nation supplies one candidate,
 * including an empty action where appropriate. advance() keeps the resulting
 * position and leaves checkpoint ownership to its caller. Eliminated nations may be
 * omitted or supply empty candidates. Candidate priors and sources do not
 * affect resolution.</p>
 *
 * <p>Processor settings and board iteration order come from the supplied game.
 * Use a separate simulation game; concurrent and nested peeks on the same
 * game are unsupported. Custom processor state and external game records
 * are outside Game's rollback.</p>
 *
 * @author Evan B.
 */
public class Simulator {

    private static final PerformanceStats DISABLED_TIMINGS = new PerformanceStats(false);

    private final PerformanceStats timings;

    public Simulator() {
        this(DISABLED_TIMINGS);
    }

    /** Shares optional validation timings with the caller's simulation scopes. */
    public Simulator(PerformanceStats timings) {
        this.timings = Objects.requireNonNull(timings, "timings");
    }

    /**
     * Takes a "peek" at the next position without keeping the game's advance.
     *
     * <p>All candidates are validated before a checkpoint is taken. The game
     * then resolves the current phase, including any skipped retreats. Its
     * starting position and histories are restored before returning, or before
     * propagating a resolution failure. The returned immutable position remains
     * available after restoration.</p>
     *
     * <p>An existing checkpoint is left untouched and prevents the peek.</p>
     *
     * @param   game simulation game with no saved checkpoint
     * @param   actions one candidate for every nation in {@link GameState#aliveNations()}
     * @return  the resulting immutable position
     * @throws  NullPointerException if an argument, map key, or candidate is null
     * @throws  IllegalArgumentException if a living nation is missing, a candidate's
     *         power differs from its map key, or a candidate is invalid
     * @throws  IllegalStateException if the game already has a saved checkpoint
     *         or its state cannot be resolved or restored
     */
    public GameState peek(Game game, Map<Nation, ActionCandidate> actions) {
        return peekWithCatalogs(game, actions, null);
    }

    /**
     * Reuses catalogs without skipping candidate validation. The non-null map
     * must cover exactly the submitted nations and match the full current state.
     */
    public GameState peek(Game game, Map<Nation, ActionCandidate> actions,
                          Map<Nation, LegalOrderCatalog> catalogs) {
        return peekWithCatalogs(game, actions, Map.copyOf(Objects.requireNonNull(catalogs, "catalogs")));
    }

    private GameState peekWithCatalogs(Game game, Map<Nation, ActionCandidate> actions,
                                       Map<Nation, LegalOrderCatalog> catalogs) {

        Objects.requireNonNull(game, "game");
        Objects.requireNonNull(actions, "actions");

        Map<Nation, ActionCandidate> submitted = Map.copyOf(actions);

        if (game.getSnapshot() != null)
            throw new IllegalStateException("Simulation requires a game without a saved checkpoint");
        validate(game.snapshot(), submitted, catalogs);

        game.takeSnapshot();
        try {
            return resolveValidated(game, submitted);
        } finally {
            game.restoreFromSnapshot();
        }

    }

    /**
     * Advances one adjudication phase and keeps the resulting position.
     *
     * <p>Validation finishes before any orders are applied. No checkpoint is
     * taken or restored; an existing checkpoint remains available to the caller.
     * A rollout can resolve several phases under one checkpoint and restore
     * the whole trajectory in finally.</p>
     *
     * <p>A processor failure may leave a partially advanced game. The caller
     * owns recovery. Use peek() for a single self-restoring trial.</p>
     *
     * @param   game isolated simulation game
     * @param   actions one candidate for every living nation
     * @return  the resulting immutable position
     * @throws  NullPointerException if an argument, map key, or candidate is null
     * @throws  IllegalArgumentException if a joint action is incomplete or invalid
     */
    public GameState advance(Game game, Map<Nation, ActionCandidate> actions) {
        return advanceWithCatalogs(game, actions, null);
    }

    /** Same catalog contract as peek; checkpoint ownership remains with the caller. */
    public GameState advance(Game game, Map<Nation, ActionCandidate> actions,
                             Map<Nation, LegalOrderCatalog> catalogs) {
        return advanceWithCatalogs(game, actions, Map.copyOf(Objects.requireNonNull(catalogs, "catalogs")));
    }

    private GameState advanceWithCatalogs(Game game, Map<Nation, ActionCandidate> actions,
                                          Map<Nation, LegalOrderCatalog> catalogs) {
        Objects.requireNonNull(game, "game");
        Map<Nation, ActionCandidate> submitted = Map.copyOf(Objects.requireNonNull(actions, "actions"));
        validate(game.snapshot(), submitted, catalogs);
        return resolveValidated(game, submitted);
    }

    /**
     * Validates a joint submission, advances the recorded game once, and
     * archives its typed phase result. Speculative trials use the Game overload.
     * The supplied resolution moment must describe the current phase.
     */
    public GameState advance(GameRecordBuilder archive, Map<Nation, ActionCandidate> actions,
                             TimedGameMoment resolvedAt) {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(resolvedAt, "resolvedAt");
        Map<Nation, ActionCandidate> submitted = Map.copyOf(Objects.requireNonNull(actions, "actions"));
        GameState root = archive.snapshot();
        validate(root, submitted, null);
        Orders orders = orders(submitted);
        switch (root.moment().gamePhase()) {
            case SPRING_MOVEMENT, FALL_MOVEMENT -> archive.resolveMovement(orders.movement(), resolvedAt);
            case SPRING_RETREAT, FALL_RETREAT -> archive.resolveRetreats(orders.retreats(), resolvedAt);
            case WINTER_ADJUSTMENT -> archive.resolveAdjustments(orders.adjustments(), resolvedAt);
        }
        return archive.snapshot();
    }

    private void validate(GameState state, Map<Nation, ActionCandidate> submitted,
                          Map<Nation, LegalOrderCatalog> catalogs) {
        try (var validation = this.timings.measure("simulation validation")) {
            Set<Nation> missing = EnumSet.noneOf(Nation.class);
            missing.addAll(state.aliveNations());
            missing.removeAll(submitted.keySet());
            if (!missing.isEmpty())
                throw new IllegalArgumentException("Missing candidates for living nations: " + missing);
            if (catalogs != null && !catalogs.keySet().equals(submitted.keySet()))
                throw new IllegalArgumentException("Catalogs must cover exactly the submitted nations");

            CatalogActionValidator validator = new CatalogActionValidator();
            for (Nation nation : Nation.values()) {
                ActionCandidate candidate = submitted.get(nation);
                if (candidate == null)
                    continue;
                if (candidate.power() != nation)
                    throw new IllegalArgumentException("Candidate power does not match map key: " + nation);

                LegalOrderCatalog catalog;
                if (catalogs == null) {
                    try (var generation = this.timings.measure("validation legal catalogs")) {
                        catalog = new LegalOrderGenerator().generate(state, candidate.power());
                    }
                } else {
                    catalog = catalogs.get(nation);
                }
                List<ActionValidationError> errors = validator.validate(state, candidate, catalog);
                if (!errors.isEmpty())
                    throw new IllegalArgumentException("Invalid action for " + nation + ": " + errors);
            }
        }
    }

    private static GameState resolveValidated(Game game, Map<Nation, ActionCandidate> submitted) {
        Orders orders = orders(submitted);
        switch (game.phase()) {
            case SPRING_MOVEMENT, FALL_MOVEMENT -> game.resolveMovement(orders.movement());
            case SPRING_RETREAT, FALL_RETREAT -> game.resolveRetreats(orders.retreats());
            case WINTER_ADJUSTMENT -> game.resolveAdjustments(orders.adjustments());
        }
        return game.snapshot();
    }

    private record Orders(List<Order> movement, List<RetreatOrder> retreats,
                          List<AdjustmentOrder> adjustments) { }

    private static Orders orders(Map<Nation, ActionCandidate> submitted) {
        List<Order>             movementOrders = new ArrayList<>();
        List<RetreatOrder>      retreatOrders = new ArrayList<>();
        List<AdjustmentOrder>   adjustmentOrders = new ArrayList<>();

        for (Nation nation : Nation.values()) {
            ActionCandidate candidate = submitted.get(nation);
            if (candidate == null)
                continue;
            for (OrderForm order : candidate.orders()) {
                switch (order) {
                    case Order              movement    -> movementOrders.add(movement);
                    case RetreatOrder       retreat     -> retreatOrders.add(retreat);
                    case AdjustmentOrder    adjustment  -> adjustmentOrders.add(adjustment);
                    case null, default                  -> throw new IllegalStateException("Unsupported validated order: " + order);
                }
            }
        }

        return new Orders(movementOrders, retreatOrders, adjustmentOrders);

    }

}