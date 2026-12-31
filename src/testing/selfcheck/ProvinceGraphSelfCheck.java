package testing.selfcheck;

import adjudication.Jury;
import adjudication.ResolutionState;
import agents.generation.*;
import analysis.tactics.TacticalContext;
import analysis.tactics.detective.ForeignCooperationDetective;
import analysis.tactics.detective.MultiRouteConvoyDetective;
import contracts.OrderForms;
import domain.CoastType;
import domain.GameMap;
import domain.GamePhase;
import domain.Geography;
import domain.Nation;
import domain.Province;
import domain.UnitType;
import game.BoardState;
import game.GameMoment;
import game.GameState_Movement;
import parsing.datc.DATCParser;
import phase.AdjustmentInput;
import phase.MovementInput;
import phase.Order;
import phase.RetreatInput;
import phase.UnitId;
import phase.adjustments.AdjustmentProcessor;
import phase.adjustments.BuildOrder;
import phase.movement.MovementProcessor;
import phase.retreats.RetreatOrder;
import phase.retreats.RetreatProcessor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class ProvinceGraphSelfCheck {

    private ProvinceGraphSelfCheck() { }

    public static void main(String[] args) {
        if (args.length > 1 || args.length == 1 && !args[0].equals("--province-first"))
            throw new IllegalArgumentException("Usage: ProvinceGraphSelfCheck [--province-first]");
        GameMap first = args.length == 0 ? GameMap.standard() : Province.defaultMap();
        require(first == GameMap.standard() && first == Province.defaultMap(), "Initialization order");
        require(first.toAdjacencyMap().size() == Province.values().length, "Missing province row");
        require(Province.Swi.neighbors().isEmpty(), "Switzerland must be isolated");
        graphSnapshots();
        coasts();
        aliases();
        straits();
        destinations();
        System.out.println("ProvinceGraphSelfCheck passed");
    }

    private static void graphSnapshots() {
        Map<Province, Province[]> original = Province.getAdjacencyMap();
        GameMap standard = GameMap.standard();
        List<Province> neighbors = Province.Bur.neighbors();
        expect(UnsupportedOperationException.class, () -> neighbors.add(Province.Swi));
        Map<Province, Province[]> detached = Province.getAdjacencyMap();
        detached.get(Province.Bur)[0] = Province.Swi;
        detached.clear();
        require(!Province.Bur.isAdjacentTo(Province.Swi), "Getter exposed topology");
        try {
            Map<Province, Province[]> source = new HashMap<>();
            source.put(Province.Bur, new Province[]{Province.Spa, Province.Swi, Province.Spa});
            source.put(Province.Swi, new Province[0]);
            GameMap custom = GameMap.copyOf(source);
            Province.setAdjacencyMap(source);
            source.get(Province.Bur)[0] = Province.Par;
            source.clear();
            require(Province.Bur.neighbors().equals(List.of(Province.Spa, Province.Swi, Province.Spa)),
                    "Setter lost row order, duplicates, or input isolation");
            require(Province.Bur.isAdjacentTo(Province.Swi, custom)
                    && !Province.Swi.isAdjacentTo(Province.Bur, custom), "Directed edges changed");
            require(Province.Bur.isAdjacentToIgnoreSplitCoast(Province.SpaNC, custom),
                    "Coast fallback ignored the supplied map");
            require(Province.adjacentBySea(Province.Bur, Province.SpaNC, custom),
                    "Sea adjacency ignored the supplied map");
            require(Province.Bur.neighbors(standard).equals(neighbors)
                    && !Province.Bur.isAdjacentTo(Province.Swi, standard), "Standard graph changed");
            require(!custom.isAdjacent(Province.Bur, null), "Null destination became an edge");
            expect(IllegalStateException.class, () -> custom.neighbors(Province.Par));
            expect(NullPointerException.class, () ->
                    Province.setAdjacencyMap(Map.of(Province.Bur, new Province[]{null})));
            require(Province.Bur.isAdjacentTo(Province.Swi), "Failed update replaced the graph");
            Map<Province, Province[]> copy = custom.toAdjacencyMap();
            copy.get(Province.Bur)[0] = Province.Par;
            require(custom.neighbors(Province.Bur).equals(List.of(Province.Spa, Province.Swi, Province.Spa)),
                    "Map export exposed storage");
        } finally {
            Province.setAdjacencyMap(original);
        }
        require(Province.Bur.neighbors().equals(neighbors), "Graph restoration failed");
    }

    private static void coasts() {
        require(Province.Spa.coasts().equals(List.of(Province.SpaNC, Province.SpaSC)), "Explicit coasts");
        require(Province.SpaNC.coasts().equals(Province.Spa.coasts()), "Coast lookup needs canonicalization");
        require(Province.Spa.representations().equals(List.of(Province.Spa, Province.SpaNC, Province.SpaSC)),
                "Territory representations");
        require(Province.Bre.coasts().isEmpty()
                && Province.Bre.representations().equals(List.of(Province.Bre)), "Ordinary coast");
        expect(UnsupportedOperationException.class, () -> Province.Spa.coasts().clear());
        expect(UnsupportedOperationException.class, () -> Province.Spa.representations().clear());
        Province parent = Province.SpaNC.parent;
        List<Province> snapshot = Province.Spa.coasts();
        try {
            Province.SpaNC.parent = Province.Bur;
            require(Province.Bur.coasts().equals(List.of(Province.SpaNC)), "Mutable parent was cached");
            require(Province.Spa.coasts().equals(List.of(Province.SpaSC)), "Old coast membership remained");
            require(snapshot.equals(List.of(Province.SpaNC, Province.SpaSC)), "Coast snapshot changed");
        } finally {
            Province.SpaNC.parent = parent;
        }
    }

    private static void aliases() {
        Map<String, Province> original = Province.getAliasesMap();
        require(original.get("Paris") == Province.Par, "Default aliases were not initialized");
        try {
            Map<String, Province> custom = new HashMap<>(original);
            custom.put("French Capital", Province.Par);
            Province.setAliasesMap(custom);
            custom.clear();
            var parsed = new DATCParser().parse("FRANCE:\nA French Capital Holds\nA Brest Holds");
            require(parsed.getOriginalOrders().getFirst().pos0 == Province.Par, "Custom alias not parsed");
            require(Province.getAliasesMap().get("French Capital") == Province.Par,
                    "Parsing reset registered aliases");
        } finally {
            Province.setAliasesMap(original);
        }
    }

    private static void destinations() {
        for (UnitType type : UnitType.values())
            for (Province origin : Province.values()) {
                if (!OrderForms.isValidUnitLocation(type, origin))
                    continue;
                List<Province> expected = new ArrayList<>();
                for (Province destination : Province.values())
                    if (OrderForms.isPotentialMove(type, origin, destination))
                        expected.add(destination);
                require(OrderForms.potentialMoveDestinations(type, origin).equals(expected),
                        "Changed move options or ordering: " + type + " " + origin);
            }
        require(OrderForms.potentialMoveDestinations(UnitType.ARMY, Province.Bre).contains(Province.Nwy),
                "Nonadjacent convoy endpoint omitted");
        require(!OrderForms.potentialMoveDestinations(UnitType.FLEET, Province.Tus).contains(Province.Ven),
                "Land-only fleet edge admitted");
        require(OrderForms.inferDestinationCoast(Province.LYO, Province.Spa) == Province.SpaSC,
                "Unique destination coast lost");
        require(OrderForms.inferDestinationCoast(Province.MAO, Province.Spa) == Province.Spa,
                "Ambiguous destination coast inferred");
    }

    private static void straits() {
        Geography geography = Province.Tun.geography;
        CoastType coastType = Province.Tun.coastType;
        int coastId = Province.Tun.coastId;
        Nation homeowner = Province.Tun.homeowner;
        try {
            Province.Tun.geography = Geography.STRAIT;
            Province.Tun.coastType = CoastType.NONE;
            Province.Tun.coastId = -1;
            straitGeometry();
            straitConvoys();
            straitRetreatsAndBuilds();
            straitOrders();
        } finally {
            Province.Tun.geography = geography;
            Province.Tun.coastType = coastType;
            Province.Tun.coastId = coastId;
            Province.Tun.homeowner = homeowner;
        }
        UnitId fleet = unit(Nation.FRANCE, UnitType.FLEET, Province.Tun);
        require(!OrderForms.isValidMovementOrder(
                        Order.convoy(fleet, Province.Naf, Province.Nap), Province.Tun),
                "Standard coastal fleets must not convoy");
    }

    private static void straitGeometry() {
        for (UnitType type : UnitType.values()) {
            UnitId island = unit(Nation.FRANCE, type, Province.Tun);
            UnitId mainland = unit(Nation.FRANCE, type, Province.Naf);
            require(OrderForms.isValidMovementOrder(Order.hold(island), Province.Tun),
                    type + " must be able to occupy a strait");
            require(OrderForms.isPotentialMove(type, Province.Naf, Province.Tun)
                            && OrderForms.isPotentialMove(type, Province.Tun, Province.Naf),
                    type + " must have potential moves to and from a strait");
            require(OrderForms.isDirectMove(type, Province.Naf, Province.Tun)
                            && OrderForms.isDirectMove(type, Province.Tun, Province.Naf),
                    type + " must be able to move directly across an adjacent strait boundary");
            require(OrderForms.isValidRetreatOrder(new RetreatOrder(island, Province.Naf), Province.Tun)
                            && OrderForms.isValidRetreatOrder(new RetreatOrder(mainland, Province.Tun), Province.Naf),
                    "Strait retreats must use direct movement");
            require(OrderForms.canSupportTo(type, Province.Naf, Province.Tun)
                            && OrderForms.canSupportTo(type, Province.Tun, Province.Naf),
                    "Strait support must use direct movement");
        }
        require(OrderForms.canSupportTo(UnitType.FLEET, Province.WES, Province.Tun),
                "A fleet at sea must be able to support an army on a strait");
        UnitId army = unit(Nation.FRANCE, UnitType.ARMY, Province.Tun);
        UnitId fleet = unit(Nation.FRANCE, UnitType.FLEET, Province.Tun);
        expect(IllegalArgumentException.class, () ->
                new BoardState(Map.of(army, Province.Tun, fleet, Province.Tun), Map.of()));
    }

    private static void straitConvoys() {
        UnitId western = unit(Nation.FRANCE, UnitType.FLEET, Province.WES);
        for (MovementProcessor.Policy policy : MovementProcessor.Policy.values()) {
            MovementProcessor processor = new MovementProcessor(policy, 3, 0);
            for (Province origin : List.of(Province.Naf, Province.Tun)) {
                Province destination = origin == Province.Naf ? Province.Tun : Province.Naf;
                UnitId army = unit(Nation.FRANCE, UnitType.ARMY, origin);
                Order move = Order.move(army, destination);
                var missing = processor.process(new MovementInput(Map.of(army, origin), List.of(move)));
                require(missing.finalLocations().get(army) == destination,
                        policy + ": adjacent strait army move must succeed without a convoy");
                Map<UnitId, Province> locations = Map.of(army, origin, western, Province.WES);
                var result = processor.process(new MovementInput(locations,
                        List.of(move, Order.convoy(western, origin, destination))));
                require(result.finalLocations().get(army) == destination,
                        policy + ": army failed to use a strait convoy endpoint");
                if (destination == Province.Tun)
                    require(new BoardState(locations, Map.of()).afterFallTurn(result).ownerOf(Province.Tun)
                            == Nation.FRANCE, "Convoyed army must capture a strait supply center");

                var inquiry = new adjudication.Order(move, origin);
                require(new Jury(List.of(inquiry)).inquire().stateOf(inquiry) == ResolutionState.SUCCESS,
                        "Jury must accept direct movement across an adjacent strait boundary");
            }

            UnitId army = unit(Nation.FRANCE, UnitType.ARMY, Province.Naf);
            UnitId island = unit(Nation.FRANCE, UnitType.FLEET, Province.Tun);
            UnitId tyrrhenian = unit(Nation.FRANCE, UnitType.FLEET, Province.TYS);
            Order move = Order.move(army, Province.Nap);
            Order firstConvoy = Order.convoy(island, Province.Naf, Province.Nap);
            Order secondConvoy = Order.convoy(tyrrhenian, Province.Naf, Province.Nap);
            var carried = processor.process(new MovementInput(
                    Map.of(army, Province.Naf, island, Province.Tun, tyrrhenian, Province.TYS),
                    List.of(move, firstConvoy, secondConvoy)));
            require(carried.finalLocations().get(army) == Province.Nap,
                    policy + ": strait fleet must participate in a convoy chain");

            UnitId attacker = unit(Nation.ITALY, UnitType.FLEET, Province.ION);
            UnitId supporter = unit(Nation.ITALY, UnitType.FLEET, Province.WES);
            var disrupted = processor.process(new MovementInput(
                    Map.of(army, Province.Naf, island, Province.Tun, tyrrhenian, Province.TYS,
                            attacker, Province.ION, supporter, Province.WES),
                    List.of(move, firstConvoy, secondConvoy, Order.move(attacker, Province.Tun),
                            Order.supportMove(supporter, Province.ION, Province.Tun))));
            require(disrupted.dislodgements().containsKey(island)
                            && disrupted.finalLocations().get(army) == Province.Naf,
                    policy + ": dislodging a strait fleet must disrupt its convoy");

            UnitId atlantic = unit(Nation.ITALY, UnitType.FLEET, Province.MAO);
            UnitId lyon = unit(Nation.ITALY, UnitType.FLEET, Province.LYO);
            UnitId landingArmy = unit(Nation.FRANCE, UnitType.ARMY, Province.Spa);
            var disruptedLanding = processor.process(new MovementInput(
                    Map.of(landingArmy, Province.Spa, western, Province.WES, atlantic, Province.MAO, lyon, Province.LYO),
                    List.of(Order.move(landingArmy, Province.Tun), Order.convoy(western, Province.Spa, Province.Tun),
                            Order.move(atlantic, Province.WES), Order.supportMove(lyon, Province.MAO, Province.WES))));
            require(disruptedLanding.dislodgements().containsKey(western)
                            && disruptedLanding.finalLocations().get(landingArmy) == Province.Spa,
                    policy + ": disrupted nonadjacent strait landing must not fall back to direct movement");
        }
    }

    private static void straitRetreatsAndBuilds() {
        MovementProcessor processor = new MovementProcessor(MovementProcessor.Policy.JUDGE, 1, 0);
        UnitId attacker = unit(Nation.ITALY, UnitType.FLEET, Province.WES);
        UnitId supporter = unit(Nation.ITALY, UnitType.FLEET, Province.ION);
        for (UnitType type : UnitType.values()) {
            UnitId defender = unit(Nation.FRANCE, type, Province.Tun);
            var movement = processor.process(new MovementInput(
                    Map.of(defender, Province.Tun, attacker, Province.WES, supporter, Province.ION),
                    List.of(Order.hold(defender), Order.move(attacker, Province.Tun),
                            Order.supportMove(supporter, Province.WES, Province.Tun))));
            var retreat = new RetreatProcessor().process(new RetreatInput(movement,
                    List.of(new RetreatOrder(defender, Province.Naf))));
            require(retreat.finalLocations().get(defender) == Province.Naf,
                    type + " must be able to retreat from a strait to adjacent land");
        }
        Province.Tun.homeowner = Nation.FRANCE;
        var emptyMovement = processor.process(new MovementInput(Map.of(), List.of()));
        var emptyRetreat = new RetreatProcessor().process(new RetreatInput(emptyMovement, List.of()));
        for (UnitType type : UnitType.values()) {
            var adjustment = new AdjustmentProcessor().process(new AdjustmentInput(1901, emptyRetreat,
                    Map.of(Province.Tun, Nation.FRANCE), List.of(new BuildOrder(Nation.FRANCE, type, Province.Tun))));
            require(adjustment.builtUnits().size() == 1
                            && adjustment.builtUnits().iterator().next().unitType() == type,
                    type + " must be buildable at an eligible strait home center");
        }
    }

    private static void straitOrders() {
        GameMoment moment = new GameMoment(1901, GamePhase.SPRING_MOVEMENT);
        UnitId army = unit(Nation.FRANCE, UnitType.ARMY, Province.Naf);
        var alone = new GameState_Movement(moment, new BoardState(Map.of(army, Province.Naf), Map.of()));
        var aloneCatalog = new LegalOrderGenerator().generate(alone, Nation.FRANCE);
        Order landing = Order.move(army, Province.Tun);
        var candidate = new ActionCandidate(Nation.FRANCE, List.of(landing), 0,
                ActionCandidate.Source.HEURISTIC);
        require(new MovementFeasibility(alone, aloneCatalog).inspect(candidate).stream()
                        .noneMatch(finding -> finding.code() == MovementFeasibility.Code.NO_CONVOY_ROUTE),
                "An adjacent strait landing must not require a convoy");
        var request = new ActionGenerationRequest(alone, Nation.FRANCE, 8, 0);
        for (ActionGenerator generator : List.of(new UniformActionGenerator(),
                new FriendlyConvoyUniformActionGenerator()))
            require(generator.generate(request, aloneCatalog).stream()
                            .anyMatch(action -> action.orders().contains(landing)),
                    "Proposals must include the adjacent strait landing without a convoy route");

        UnitId island = unit(Nation.FRANCE, UnitType.FLEET, Province.Tun);
        UnitId tyrrhenian = unit(Nation.FRANCE, UnitType.FLEET, Province.TYS);
        var board = new BoardState(
                Map.of(army, Province.Naf, island, Province.Tun, tyrrhenian, Province.TYS), Map.of());
        var state = new GameState_Movement(moment, board);
        var catalog = new LegalOrderGenerator().generate(state, Nation.FRANCE);
        Order convoy = Order.convoy(island, Province.Naf, Province.Nap);
        require(catalog.contains(convoy), "Legal orders must include convoying from a strait");
        require(agents.encoding.MovementInput.Option.from(convoy, Province.Tun).origin() == Province.Tun,
                "Movement encoding must accept a strait convoy");
        var carried = new ActionCandidate(Nation.FRANCE,
                List.of(Order.move(army, Province.Nap), convoy, Order.convoy(tyrrhenian, Province.Naf, Province.Nap)),
                0, ActionCandidate.Source.HEURISTIC);
        require(new MovementFeasibility(state, catalog).inspect(carried).stream()
                        .noneMatch(finding -> finding.kind() == MovementFeasibility.Kind.BLOCKER),
                "A strait fleet must count in proposal convoy routes");

        UnitId foreign = unit(Nation.ENGLAND, UnitType.FLEET, Province.Tun);
        UnitId western = unit(Nation.FRANCE, UnitType.FLEET, Province.WES);
        var context = new TacticalContext("strait-self-check", moment,
                new BoardState(Map.of(army, Province.Naf, foreign, Province.Tun,
                        western, Province.WES, tyrrhenian, Province.TYS), Map.of()),
                Map.of(army, Order.move(army, Province.Nap),
                        foreign, Order.convoy(foreign, Province.Naf, Province.Nap),
                        western, Order.convoy(western, Province.Naf, Province.Nap),
                        tyrrhenian, Order.convoy(tyrrhenian, Province.Naf, Province.Nap)));
        require(new MultiRouteConvoyDetective().investigate(context).size() == 1,
                "Tactical routes must include the alternate path through a strait fleet");
        require(new ForeignCooperationDetective().investigate(context).size() == 1,
                "Foreign strait fleets must count as convoy cooperation");
    }

    @SuppressWarnings("deprecation")
    private static UnitId unit(Nation owner, UnitType type, Province location) {
        return new UnitId(owner, type, location);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException exception) {
            if (expected.isInstance(exception))
                return;
            throw exception;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }
}