package analysis;

import adjudication.Judge;
import adjudication.Order;
import adjudication.util.Orders;
import contracts.OrderForms;
import domain.OrderType;
import domain.Province;
import phase.MovementInput;
import phase.UnitId;
import phase.movement.MovementResult;

import java.util.*;

/**
 * Read-only diagnostics for a complete, resolved movement phase.
 *
 * <p>Tags describe the supplied verdicts and observable obstacles. They can
 * overlap and do not establish which single changed order would alter a result.
 * Missing support is contextual information, including for successful moves.
 * BOUNCE means a failed move tied the strongest applicable resistance;
 * INSUFFICIENT_ATTACK_STRENGTH also includes strictly stronger resistance.</p>
 *
 * <p>Use {@code analyze(judge.getOrders())} after adjudication, or
 * {@code analyze(input, result)} with a MovementProcessor input/result pair.
 * All returned maps and sets are immutable. The supplied orders are copied;
 * adjudication is never rerun.</p>
 */
public final class OrderOutcomeTags {

    private OrderOutcomeTags() { }

    public enum Tag {
        SUCCEEDED("succeeded"),
        FAILED("failed"),
        INVALID_ORDER("invalid order"),
        NO_CORRESPONDING_ORDER("no corresponding order"),
        NO_CORRESPONDING_SUPPORT("no corresponding support"),
        NO_SUCCESSFUL_SUPPORT("no successful support"),
        NO_CONVOY_PATH("no convoy path"),
        SUPPORT_CUT("support cut"),
        SELF_DISLODGEMENT_BLOCKED("self-dislodgement blocked"),
        INSUFFICIENT_ATTACK_STRENGTH("insufficient attack strength"),
        BOUNCE("bounce"),
        DISLODGED("dislodged"),
        SZYKMAN_REWRITE("Szykman rewrite"),
        DEFAULT_HOLD("default hold");

        private final String label;

        Tag(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * Tags resolved work orders, keyed by canonical current origin province.
     * Supply every unit, including holds; incomplete boards cannot be detected.
     * Unresolved orders and duplicate territories are rejected.
     *
     * <p>SUCCEEDED/FAILED refers to the submitted instruction. An instruction
     * rewritten under Szykman receives FAILED even if its effective hold succeeds.
     * A snapshot is interpreted using JReferee's Szykman snapshot convention.</p>
     */
    public static Map<Province, Set<Tag>> analyze(Collection<Order> orders) {
        Inspection inspection = new Inspection(orders);
        Map<Province, Set<Tag>> result = new LinkedHashMap<>();
        for (Order order : inspection.getOrders())
            result.put(Province.canonical(order.pos0), inspection.tags(order));
        return Collections.unmodifiableMap(result);
    }

    /**
     * Tags movement outcomes by persistent unit identity, using current board
     * locations from the input. Omitted submissions are included as default holds.
     * The input and result must belong to the same phase.
     */
    public static Map<UnitId, Set<Tag>> analyze(
            MovementInput input, MovementResult result
    ) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(result, "result");
        if (!input.startingLocations().keySet().equals(result.outcomes().keySet()))
            throw new IllegalArgumentException("Input and result unit sets differ");

        Map<UnitId, phase.Order> submitted = new LinkedHashMap<>();
        for (phase.Order order : input.submittedOrders()) {
            if (!input.startingLocations().containsKey(order.unit())
                    || submitted.putIfAbsent(order.unit(), order) != null)
                throw new IllegalArgumentException("Unknown or duplicate unit: " + order.unit());
        }

        List<Order> work = new ArrayList<>();
        for (var entry : input.startingLocations().entrySet()) {
            UnitId unit = entry.getKey();
            MovementResult.Outcome outcome = result.outcomes().get(unit);
            phase.Order expected = submitted.getOrDefault(unit, phase.Order.hold(unit));
            if (!unit.equals(outcome.unit())
                    || !expected.equals(outcome.submittedOrder())
                    || outcome.submitted() != submitted.containsKey(unit))
                throw new IllegalArgumentException("Input and result orders differ for: " + unit);

            Order order = new Order(expected, entry.getValue());
            if (outcome.rewrittenBySzykman()) {
                if (outcome.effectiveType() != OrderType.HOLD)
                    throw new IllegalArgumentException("Szykman rewrite must be a hold: " + unit);
                order.takeSnapshot();
                order.orderType = OrderType.HOLD;
                order.pos1 = null;
                order.pos2 = null;
            } else if (order.orderType != outcome.effectiveType()) {
                throw new IllegalArgumentException("Unexpected effective order type: " + unit);
            }
            order.resolved = true;
            order.verdict = outcome.succeeded();

            MovementResult.Dislodgement dislodgement = result.dislodgementOf(unit);
            Province finalLocation = outcome.successfulMove()
                    ? expected.target() : entry.getValue();
            if (dislodgement == null
                    ? finalLocation != result.finalLocations().get(unit)
                    : entry.getValue() != dislodgement.displacedFrom())
                throw new IllegalArgumentException("Input and result locations differ for: " + unit);
            work.add(order);
        }

        Map<Province, Set<Tag>> byProvince = analyze(work);
        Map<UnitId, Set<Tag>> byUnit = new LinkedHashMap<>();
        for (var entry : input.startingLocations().entrySet()) {
            EnumSet<Tag> tags = EnumSet.copyOf(
                    byProvince.get(Province.canonical(entry.getValue())));
            if (!result.outcomes().get(entry.getKey()).submitted())
                tags.add(Tag.DEFAULT_HOLD);
            byUnit.put(entry.getKey(), Collections.unmodifiableSet(tags));
        }
        return Collections.unmodifiableMap(byUnit);
    }

    /**
     * Reuses Judge's strength/path equations on private, definitive work orders.
     * Its resolver reads the supplied verdicts because every order is resolved.
     */
    private static final class Inspection extends Judge {

        private Inspection(Collection<Order> supplied) {
            super(OrderForms.deepCopy(supplied, Order::new));
            Set<Province> occupied = EnumSet.noneOf(Province.class);
            for (Order order : orders) {
                Objects.requireNonNull(order.owner, "order owner");
                Objects.requireNonNull(order.unitType, "unit type");
                Objects.requireNonNull(order.pos0, "current origin");
                Objects.requireNonNull(order.orderType, "order type");
                if (!Set.of(OrderType.HOLD, OrderType.MOVE,
                        OrderType.SUPPORT, OrderType.CONVOY).contains(order.orderType))
                    throw new IllegalArgumentException("Requires movement orders: " + order);
                if (!order.resolved)
                    throw new IllegalArgumentException("Unresolved order: " + order);
                if (!occupied.add(Province.canonical(order.pos0)))
                    throw new IllegalArgumentException("Duplicate territory: " + order.pos0);
            }
        }

        private Set<Tag> tags(Order order) {
            EnumSet<Tag> tags = EnumSet.of(
                    order.verdict && order.getSnapshot() == null
                            ? Tag.SUCCEEDED : Tag.FAILED);
            if (dislodged(order))
                tags.add(Tag.DISLODGED);
            if (order.getSnapshot() != null) {
                tags.add(Tag.SZYKMAN_REWRITE);
                return Collections.unmodifiableSet(tags);
            }
            if (!OrderForms.isValidMovementOrder(order, order.pos0)) {
                tags.add(Tag.INVALID_ORDER);
                return Collections.unmodifiableSet(tags);
            }

            if (order.orderType == OrderType.MOVE) {
                boolean matchingSupport = orders.stream().anyMatch(support ->
                        support != order
                                && OrderForms.supportMatches(support, order, order.pos0));
                if (!matchingSupport)
                    tags.add(Tag.NO_CORRESPONDING_SUPPORT);
                else if (tallySuccessfulSupports(order, true, orders) == 0)
                    tags.add(Tag.NO_SUCCESSFUL_SUPPORT);
                if (!order.verdict)
                    failedMoveTags(order, tags);
            } else if (!order.verdict
                    && (order.orderType == OrderType.SUPPORT
                    || order.orderType == OrderType.CONVOY)) {
                if (Orders.locateCorresponding(order, orders) == null)
                    tags.add(Tag.NO_CORRESPONDING_ORDER);
                else if (order.orderType == OrderType.SUPPORT && supportCut(order))
                    tags.add(Tag.SUPPORT_CUT);
            }
            return Collections.unmodifiableSet(tags);
        }

        private void failedMoveTags(Order move, EnumSet<Tag> tags) {
            if (!movePathIsOpen(move)) {
                tags.add(Tag.NO_CONVOY_PATH);
                return;
            }
            Order occupant = Orders.locateUnitAtPosition(move.pos1, orders);
            Order opposite = Orders.locateHeadToHead(move, orders);
            boolean headToHead = opposite != null
                    && !hasConvoy(move) && !hasConvoy(opposite);
            int attack = calculateAttackStrength(move, true, headToHead, orders);
            if (attack == 0 && occupant != null && occupant.owner == move.owner) {
                tags.add(Tag.SELF_DISLODGEMENT_BLOCKED);
                return;
            }
            int resistance = headToHead
                    ? calculateDefendStrength(opposite, true, orders)
                    : calculateHoldStrength(move.pos1, true, orders);
            for (Order rival : orders)
                if (rival != move && rival.orderType == OrderType.MOVE
                        && Province.equalsIgnoreCoast(rival.pos1, move.pos1))
                    resistance = Math.max(resistance,
                            calculatePreventStrength(rival, true, orders));

            if (attack <= resistance)
                tags.add(Tag.INSUFFICIENT_ATTACK_STRENGTH);
            if (attack > 0 && attack == resistance)
                tags.add(Tag.BOUNCE);
        }

        private boolean hasConvoy(Order move) {
            return convoyPathSuccessful(move, true,
                    OrderForms.pruneForOrderType(OrderType.CONVOY, orders));
        }

        private boolean dislodged(Order order) {
            if (order.orderType == OrderType.MOVE && order.verdict)
                return false;
            return orders.stream().anyMatch(attack ->
                    attack.orderType == OrderType.MOVE && attack.verdict
                            && attack.owner != order.owner
                            && Province.equalsIgnoreCoast(attack.pos1, order.pos0));
        }

        private boolean supportCut(Order support) {
            for (Order attack : orders)
                if (attack.orderType == OrderType.MOVE
                        && attack.owner != support.owner
                        && Province.equalsIgnoreCoast(attack.pos1, support.pos0)
                        && movePathIsOpen(attack)
                        && (attack.verdict || support.pos2 == null
                        || !Province.equalsIgnoreCoast(attack.pos0, support.pos2)))
                    return true;
            return false;
        }
    }

}