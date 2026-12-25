package testing.selfcheck;

import adjudication.Judge;
import adjudication.Order;
import analysis.OrderOutcomeTags;
import analysis.OrderOutcomeTags.Tag;
import domain.Nation;
import domain.OrderType;
import domain.Province;
import domain.UnitType;
import phase.MovementInput;
import phase.UnitId;
import phase.movement.MovementProcessor;

import java.util.*;

import static analysis.OrderOutcomeTags.Tag.*;
import static domain.Nation.*;
import static domain.Province.*;

/**
 * Standalone regression checks; run testing.selfcheck.OrderOutcomeTagsSelfCheck.
 */
public final class OrderOutcomeTagsSelfCheck {

    private static int checks;

    private OrderOutcomeTagsSelfCheck() { }

    public static void main(String[] args) {
        movement();
        supports();
        convoys();
        phaseAdapter();
        contracts();
        System.out.println("OrderOutcomeTagsSelfCheck passed: " + checks + " checks");
    }

    private static void movement() {
        tags(resolve(move(FRANCE, Par, Bur)), Par, SUCCEEDED, NO_CORRESPONDING_SUPPORT);

        var bounce = resolve(move(FRANCE, Par, Bur), move(GERMANY, Mun, Bur));
        tags(bounce, Par, FAILED, NO_CORRESPONDING_SUPPORT,
                INSUFFICIENT_ATTACK_STRENGTH, BOUNCE);
        tags(bounce, Mun, FAILED, NO_CORRESPONDING_SUPPORT,
                INSUFFICIENT_ATTACK_STRENGTH, BOUNCE);

        var defended = resolve(move(FRANCE, Par, Bur), hold(GERMANY, Bur),
                support(GERMANY, Mun, Bur, null));
        tags(defended, Par, FAILED, NO_CORRESPONDING_SUPPORT, INSUFFICIENT_ATTACK_STRENGTH);
        tags(defended, Bur, SUCCEEDED);

        var dislodged = resolve(move(FRANCE, Par, Bur), support(FRANCE, Mar, Par, Bur),
                hold(GERMANY, Bur));
        tags(dislodged, Par, SUCCEEDED);
        tags(dislodged, Bur, FAILED, DISLODGED);

        var blocked = resolve(move(FRANCE, Par, Bur), hold(FRANCE, Bur));
        tags(blocked, Par, FAILED, NO_CORRESPONDING_SUPPORT, SELF_DISLODGEMENT_BLOCKED);

        var headToHead = resolve(move(FRANCE, Par, Bur), move(GERMANY, Bur, Par),
                support(FRANCE, Pic, Par, Bur));
        tags(headToHead, Bur, FAILED, NO_CORRESPONDING_SUPPORT,
                INSUFFICIENT_ATTACK_STRENGTH, DISLODGED);

        var thirdParty = resolve(move(FRANCE, Par, Bur), move(GERMANY, Mun, Bur),
                move(ITALY, Mar, Bur), support(ITALY, Gas, Mar, Bur));
        tags(thirdParty, Par, FAILED, NO_CORRESPONDING_SUPPORT, INSUFFICIENT_ATTACK_STRENGTH);

        var foreignSupport = resolve(move(FRANCE, Par, Bur), hold(GERMANY, Bur),
                support(GERMANY, Mun, Par, Bur));
        tags(foreignSupport, Par, FAILED, INSUFFICIENT_ATTACK_STRENGTH, BOUNCE);

        var cycle = resolve(move(FRANCE, Par, Bur), move(GERMANY, Bur, Gas),
                move(ITALY, Gas, Par));
        tags(cycle, Par, SUCCEEDED, NO_CORRESPONDING_SUPPORT);

        tags(resolve(move(FRANCE, Par, Mos)), Par, FAILED, INVALID_ORDER);
    }

    private static void supports() {
        tags(resolve(support(FRANCE, Bur, Par, Pic), hold(FRANCE, Par)),
                Bur, FAILED, NO_CORRESPONDING_ORDER);

        var cut = resolve(move(FRANCE, Par, Pic), support(FRANCE, Bur, Par, Pic),
                move(GERMANY, Mun, Bur));
        tags(cut, Bur, FAILED, SUPPORT_CUT);
        tags(cut, Par, SUCCEEDED, NO_SUCCESSFUL_SUPPORT);

        var fromDestination = resolve(move(FRANCE, Par, Pic),
                support(FRANCE, Bur, Par, Pic), move(GERMANY, Pic, Bur));
        tags(fromDestination, Bur, SUCCEEDED);

        var dislodgedSupport = resolve(move(FRANCE, Par, Pic),
                support(FRANCE, Bur, Par, Pic), move(GERMANY, Pic, Bur),
                support(GERMANY, Bel, Pic, Bur));
        tags(dislodgedSupport, Bur, FAILED, SUPPORT_CUT, DISLODGED);

        var friendlyAttack = resolve(move(FRANCE, Par, Pic),
                support(FRANCE, Bur, Par, Pic), move(FRANCE, Mun, Bur));
        tags(friendlyAttack, Bur, SUCCEEDED);

        Order fleet = new Order(RUSSIA, UnitType.FLEET, StpNC, OrderType.HOLD);
        var coasts = resolve(fleet, support(RUSSIA, Fin, StpSC, null));
        tags(coasts, Fin, SUCCEEDED);
        tags(coasts, Stp, SUCCEEDED);
    }

    private static void convoys() {
        tags(resolve(move(ENGLAND, Lon, Bel)), Lon,
                FAILED, NO_CORRESPONDING_SUPPORT, NO_CONVOY_PATH);

        Order convoy = new Order(ENGLAND, UnitType.FLEET, ENG, OrderType.CONVOY, Lon, Bel);
        var disrupted = resolve(move(ENGLAND, Lon, Bel), convoy,
                new Order(FRANCE, UnitType.FLEET, MAO, OrderType.MOVE, ENG),
                new Order(FRANCE, UnitType.FLEET, Bre, OrderType.SUPPORT, MAO, ENG));
        tags(disrupted, Lon, FAILED, NO_CORRESPONDING_SUPPORT, NO_CONVOY_PATH);
        tags(disrupted, ENG, FAILED, DISLODGED);

        var alternate = resolve(move(ENGLAND, Lon, Bel),
                new Order(ENGLAND, UnitType.FLEET, ENG, OrderType.CONVOY, Lon, Bel),
                new Order(ENGLAND, UnitType.FLEET, NTH, OrderType.CONVOY, Lon, Bel),
                new Order(FRANCE, UnitType.FLEET, MAO, OrderType.MOVE, ENG),
                new Order(FRANCE, UnitType.FLEET, Bre, OrderType.SUPPORT, MAO, ENG));
        tags(alternate, Lon, SUCCEEDED, NO_CORRESPONDING_SUPPORT);
        tags(resolve(new Order(ENGLAND, UnitType.FLEET, ENG, OrderType.CONVOY, Lon, Bel)),
                ENG, FAILED, NO_CORRESPONDING_ORDER);

        var swap = resolve(move(ENGLAND, Lon, Bel), move(FRANCE, Bel, Lon),
                new Order(ENGLAND, UnitType.FLEET, ENG, OrderType.CONVOY, Lon, Bel),
                new Order(FRANCE, UnitType.FLEET, NTH, OrderType.CONVOY, Bel, Lon));
        tags(swap, Lon, SUCCEEDED, NO_CORRESPONDING_SUPPORT);
        tags(swap, Bel, SUCCEEDED, NO_CORRESPONDING_SUPPORT);

        Order rewritten = new Order(ENGLAND, UnitType.FLEET, ENG, OrderType.CONVOY, Lon, Bel);
        rewritten.takeSnapshot();
        rewritten.orderType = OrderType.HOLD;
        rewritten.pos1 = null;
        rewritten.pos2 = null;
        rewritten.resolved = true;
        rewritten.verdict = true;
        tags(OrderOutcomeTags.analyze(List.of(rewritten)), ENG, FAILED, SZYKMAN_REWRITE);
    }

    private static void phaseAdapter() {
        UnitId mover = new UnitId(FRANCE, UnitType.ARMY, Mar);
        UnitId supporter = new UnitId(FRANCE, UnitType.ARMY, Bur);
        UnitId defender = new UnitId(GERMANY, UnitType.ARMY, Mun);
        Map<UnitId, Province> board = Map.of(mover, Par, supporter, Bur, defender, Pic);
        var orders = List.of(phase.Order.move(mover, Pic),
                phase.Order.supportMove(supporter, Par, Pic));
        MovementInput input = new MovementInput(board, orders);
        var result = new MovementProcessor(MovementProcessor.Policy.JUDGE, 1, 0).process(input);
        var tags = OrderOutcomeTags.analyze(input, result);
        require(tags.get(mover).equals(Set.of(SUCCEEDED)), "Current location used");
        require(tags.get(defender).equals(Set.of(FAILED, DISLODGED, DEFAULT_HOLD)),
                "Default hold and dislodgement retained");
        expect(UnsupportedOperationException.class, tags::clear);
        expect(UnsupportedOperationException.class, () -> tags.get(mover).clear());
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(
                new MovementInput(board, List.of(phase.Order.hold(mover))), result));
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(
                new MovementInput(Map.of(mover, Par), List.of()), result));
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(
                new MovementInput(Map.of(mover, Par, supporter, Gas, defender, Pic), orders),
                result));
    }

    private static void contracts() {
        Order move = move(FRANCE, Par, Bur);
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(List.of(move)));
        new Judge(List.of(move)).judge();
        Order before = new Order(move);
        var result = OrderOutcomeTags.analyze(List.of(move));
        require(before.equals(move) && before.resolved == move.resolved
                && before.verdict == move.verdict && before.visited == move.visited
                && move.getSnapshot() == null, "Analysis preserves source orders");
        require(result.equals(OrderOutcomeTags.analyze(List.of(move))), "Stable analysis");
        expect(UnsupportedOperationException.class, result::clear);
        expect(UnsupportedOperationException.class, () -> result.get(Par).clear());
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(List.of(move, move)));
        Order retreat = new Order(FRANCE, UnitType.ARMY, Par, OrderType.RETREAT, Bur);
        retreat.resolved = true;
        expect(IllegalArgumentException.class, () -> OrderOutcomeTags.analyze(List.of(retreat)));
        expect(NullPointerException.class, () -> OrderOutcomeTags.analyze(null));
        require(OrderOutcomeTags.analyze(List.of()).isEmpty(), "Empty phase");
    }

    private static Map<Province, Set<Tag>> resolve(Order... orders) {
        List<Order> work = List.of(orders);
        new Judge(work).judge();
        return OrderOutcomeTags.analyze(work);
    }

    private static Order move(Nation owner, Province from, Province to) {
        return new Order(owner, UnitType.ARMY, from, OrderType.MOVE, to);
    }

    private static Order hold(Nation owner, Province at) {
        return new Order(owner, UnitType.ARMY, at, OrderType.HOLD);
    }

    private static Order support(Nation owner, Province at, Province from, Province to) {
        return new Order(owner, UnitType.ARMY, at, OrderType.SUPPORT, from, to);
    }

    private static void tags(Map<Province, Set<Tag>> actual, Province province, Tag... expected) {
        require(Objects.equals(actual.get(province), Set.of(expected)),
                province + ": expected " + Set.of(expected) + ", got " + actual.get(province));
    }

    private static void expect(Class<? extends Throwable> type, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            if (!type.isInstance(failure))
                throw new AssertionError("Expected " + type.getSimpleName(), failure);
            checks++;
            return;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
        checks++;
    }
}