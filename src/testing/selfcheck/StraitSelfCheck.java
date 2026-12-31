package testing.selfcheck;

import contracts.OrderForms;
import domain.Geography;
import domain.Nation;
import domain.OrderType;
import domain.Province;
import domain.UnitType;
import phase.MovementInput;
import phase.Order;
import phase.UnitId;
import phase.movement.MovementProcessor;
import phase.retreats.RetreatOrder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Shared strait movement, support, retreat and convoy rules. */
public final class StraitSelfCheck {

    private record Fixture(Province strait, Province neighbor, Province remote,
                           Province sea, Province across) { }

    private StraitSelfCheck() { }

    public static void main(String[] args) {
        for (Fixture fixture : List.of(
                new Fixture(Province.Con, Province.Bul, Province.Sev, Province.BLA, Province.Ank),
                new Fixture(Province.Den, Province.Kie, Province.Nwy, Province.SKA, Province.Swe)))
            checkStrait(fixture);
        System.out.println("StraitSelfCheck passed");
    }

    private static void checkStrait(Fixture fixture) {
        Province strait = fixture.strait();
        Geography original = strait.geography;
        try {
            strait.geography = Geography.STRAIT;
            for (UnitType type : UnitType.values())
                require(OrderForms.isValidUnitLocation(type, strait),
                        type + " must be able to occupy " + strait);
            require(!OrderForms.isPotentialMove(UnitType.ARMY, strait, fixture.sea()),
                    "An army must not move from a strait into water");
            UnitId army = unit(UnitType.ARMY, strait);
            require(!OrderForms.isValidMovementOrder(new Order(army, OrderType.CONVOY,
                            fixture.neighbor(), fixture.across()), strait),
                    "An army in a strait must not convoy");

            for (MovementProcessor.Policy policy : MovementProcessor.Policy.values()) {
                directMove(policy, UnitType.ARMY, strait, fixture.neighbor());
                directMove(policy, UnitType.ARMY, fixture.neighbor(), strait);
                directMove(policy, UnitType.FLEET, strait, fixture.sea());
                directMove(policy, UnitType.FLEET, fixture.sea(), strait);
                convoyMove(policy, strait, fixture.remote(), fixture.sea());
                convoyMove(policy, fixture.remote(), strait, fixture.sea());
                convoyMove(policy, fixture.neighbor(), fixture.across(), strait);
                convoyMove(policy, fixture.across(), fixture.neighbor(), strait);
            }

            strait.geography = Geography.COASTAL;
            UnitId fleet = unit(UnitType.FLEET, strait);
            require(!OrderForms.isValidMovementOrder(
                            Order.convoy(fleet, fixture.neighbor(), fixture.across()), strait),
                    "An ordinary coastal fleet must not convoy");
        } finally {
            strait.geography = original;
        }
    }

    private static void directMove(MovementProcessor.Policy policy, UnitType type,
                                   Province origin, Province destination) {
        String context = policy + ": " + type + " " + origin + " -> " + destination;
        UnitId mover = unit(type, origin);
        require(OrderForms.isDirectMove(type, origin, destination),
                context + " must be a direct move");
        require(OrderForms.canSupportTo(type, origin, destination),
                context + " must permit support");
        require(OrderForms.isValidRetreatOrder(new RetreatOrder(mover, destination), origin),
                context + " must permit a retreat");
        var result = new MovementProcessor(policy, 3, 0).process(
                new MovementInput(Map.of(mover, origin), List.of(Order.move(mover, destination))));
        require(result.finalLocations().get(mover) == destination,
                context + " must succeed without a convoy");
    }

    private static void convoyMove(MovementProcessor.Policy policy, Province origin,
                                   Province destination, Province fleetLocation) {
        String context = policy + ": A " + origin + " -> " + destination + " via " + fleetLocation;
        UnitId army = unit(UnitType.ARMY, origin);
        UnitId fleet = unit(UnitType.FLEET, fleetLocation);
        Order move = Order.move(army, destination);
        Order convoy = Order.convoy(fleet, origin, destination);
        require(!OrderForms.isDirectMove(UnitType.ARMY, origin, destination)
                        && OrderForms.isValidMovementOrder(move, origin),
                context + " must require a convoy");
        require(!OrderForms.canSupportTo(UnitType.ARMY, origin, destination)
                        && !OrderForms.isValidRetreatOrder(new RetreatOrder(army, destination), origin),
                context + " must not permit support or retreat through a convoy");
        require(OrderForms.isValidMovementOrder(convoy, fleetLocation),
                context + " must accept the convoy order");
        var processor = new MovementProcessor(policy, 3, 0);
        var missing = processor.process(new MovementInput(Map.of(army, origin), List.of(move)));
        require(missing.finalLocations().get(army) == origin,
                context + " must fail without a fleet");
        Map<UnitId, Province> locations = Map.of(army, origin, fleet, fleetLocation);
        var holding = processor.process(new MovementInput(locations, List.of(move, Order.hold(fleet))));
        require(holding.finalLocations().get(army) == origin,
                context + " must fail when the fleet holds");
        var carried = processor.process(new MovementInput(locations, List.of(move, convoy)));
        require(carried.finalLocations().get(army) == destination,
                context + " must succeed with the convoy");
    }

    private static UnitId unit(UnitType type, Province location) {
        return new UnitId(UUID.randomUUID(), Nation.TURKEY, type, location);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}