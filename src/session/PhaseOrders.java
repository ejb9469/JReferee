package session;

import contracts.OrderForm;
import game.GameState;
import phase.Order;
import phase.adjustments.AdjustmentOrder;
import phase.retreats.RetreatOrder;

import java.util.Collection;
import java.util.List;
import java.util.Objects;


/** Immutable submissions for one adjudication phase. */
public sealed interface PhaseOrders
        permits PhaseOrders.Movement, PhaseOrders.Retreats, PhaseOrders.Adjustments {

    List<? extends OrderForm> orders();

    record Movement(List<Order> orders) implements PhaseOrders {
        public Movement {
            orders = List.copyOf(orders);
            // Movement-order subclasses may retain mutable adjudication state.
            for (Order order : orders)
                if (order.getClass() != Order.class)
                    throw new IllegalArgumentException("Expected immutable submitted movement orders");
        }
    }

    record Retreats(List<RetreatOrder> orders) implements PhaseOrders {
        public Retreats {
            orders = List.copyOf(orders);
        }
    }

    record Adjustments(List<AdjustmentOrder> orders) implements PhaseOrders {
        public Adjustments {
            orders = List.copyOf(orders);
        }
    }

    /** Converts existing order forms, including an agent's selected action. */
    static PhaseOrders from(GameState position, Collection<? extends OrderForm> orders) {
        Objects.requireNonNull(position, "position");
        List<? extends OrderForm> copied = List.copyOf(orders);
        return switch (position) {
            case game.GameState_Movement ignored ->
                    new Movement(typed(copied, Order.class));
            case game.GameState_Retreats ignored ->
                    new Retreats(typed(copied, RetreatOrder.class));
            case game.GameState_Adjustments ignored ->
                    new Adjustments(typed(copied, AdjustmentOrder.class));
        };
    }

    private static <T extends OrderForm> List<T> typed(List<? extends OrderForm> orders, Class<T> type) {
        for (OrderForm order : orders)
            if (!type.isInstance(order))
                throw new IllegalArgumentException("Order does not belong to this phase: " + order);
        return orders.stream().map(type::cast).toList();
    }

}
