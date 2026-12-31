package session;

import contracts.OrderForm;
import domain.Nation;
import game.*;
import phase.AdjustmentInput;
import phase.UnitId;
import phase.adjustments.*;

import java.util.*;


/** Pending submissions; all returned maps are immutable. */
final class OrderBook {

    private OrderBook() { }

    static Map<Nation, SessionCheckpoint.Submission> empty() {
        Map<Nation, SessionCheckpoint.Submission> entries = new EnumMap<>(Nation.class);
        for (Nation power : Nation.values())
            entries.put(power, new SessionCheckpoint.Submission(0, Optional.empty(), false));
        return Collections.unmodifiableMap(entries);
    }

    static Map<Nation, SessionCheckpoint.Submission> put(
            Map<Nation, SessionCheckpoint.Submission> entries, Nation power,
            SessionCheckpoint.Submission submission
    ) {
        Map<Nation, SessionCheckpoint.Submission> copy = new EnumMap<>(entries);
        copy.put(power, submission);
        return Collections.unmodifiableMap(copy);
    }

    static Map<Nation, SessionCheckpoint.Submission> unready(
            Map<Nation, SessionCheckpoint.Submission> entries
    ) {
        Map<Nation, SessionCheckpoint.Submission> copy = new EnumMap<>(Nation.class);
        entries.forEach((power, entry) -> copy.put(power, entry.ready()
                ? new SessionCheckpoint.Submission(Math.incrementExact(entry.version()), entry.orders(), false)
                : entry));
        return Collections.unmodifiableMap(copy);
    }

    static Set<Nation> required(GameState position) {
        Set<Nation> powers = EnumSet.noneOf(Nation.class);
        // A power with no decisions in this phase cannot delay its resolution.
        switch (position) {
            case GameState_Movement movement ->
                    movement.board().locations().keySet().forEach(unit -> powers.add(unit.owner()));
            case GameState_Retreats retreats ->
                    retreats.movementResult().dislodgements().keySet().forEach(unit -> powers.add(unit.owner()));
            case GameState_Adjustments adjustments -> {
                AdjustmentInput input = new AdjustmentInput(adjustments.moment().year(),
                        adjustments.fallRetreatResult(), adjustments.board().owners(), List.of());
                new BalanceCalculator().calculate(input).forEach((power, balance) -> {
                    if (!balance.isBalanced())
                        powers.add(power);
                });
            }
        }
        return Collections.unmodifiableSet(powers);
    }

    static boolean ready(GameState position, Map<Nation, SessionCheckpoint.Submission> entries) {
        return required(position).stream().allMatch(power -> entries.get(power).ready());
    }

    static PhaseOrders joint(GameState position, Map<Nation, SessionCheckpoint.Submission> entries) {
        List<OrderForm> orders = new ArrayList<>();
        // Nation order makes resolution independent of submission arrival order.
        for (Nation power : Nation.values())
            entries.get(power).orders().ifPresent(batch -> orders.addAll(batch.orders()));
        return PhaseOrders.from(position, orders);
    }

    static void validate(GameState position, Nation power, PhaseOrders batch) {
        Objects.requireNonNull(batch, "orders");
        boolean matches = switch (position) {
            case GameState_Movement ignored -> batch instanceof PhaseOrders.Movement;
            case GameState_Retreats ignored -> batch instanceof PhaseOrders.Retreats;
            case GameState_Adjustments ignored -> batch instanceof PhaseOrders.Adjustments;
        };
        if (!matches)
            throw new IllegalArgumentException("Submitted orders belong to another phase");
        if (!position.aliveNations().contains(power))
            throw new IllegalArgumentException("An eliminated power cannot submit orders");
        for (OrderForm order : batch.orders())
            if (order.owner() != power)
                throw new IllegalArgumentException("Submission contains another power's order");

        Set<UnitId> issuers = new HashSet<>();
        switch (batch) {
            case PhaseOrders.Movement movement -> {
                for (phase.Order order : movement.orders()) {
                    requireUnit(order.unit(), position.board().locations().keySet(), issuers);
                    switch (order.orderType()) {
                        case HOLD, MOVE, SUPPORT, CONVOY -> { }
                        default -> throw new IllegalArgumentException("Expected a movement order");
                    }
                }
            }
            case PhaseOrders.Retreats retreats -> {
                GameState_Retreats state = (GameState_Retreats) position;
                for (var order : retreats.orders())
                    requireUnit(order.unit(), state.movementResult().dislodgements().keySet(), issuers);
            }
            case PhaseOrders.Adjustments adjustments -> {
                for (AdjustmentOrder order : adjustments.orders())
                    if (order instanceof DisbandOrder disband)
                        requireUnit(disband.unit(), position.board().locations().keySet(), issuers);
                // Build-site legality, allowances and automatic disbands stay with the processor.
            }
        }
    }

    private static void requireUnit(UnitId unit, Set<UnitId> available, Set<UnitId> issuers) {
        if (!available.contains(unit))
            throw new IllegalArgumentException("Order names an unavailable unit: " + unit);
        if (!issuers.add(unit))
            throw new IllegalArgumentException("Multiple orders for the same unit: " + unit);
    }

}
