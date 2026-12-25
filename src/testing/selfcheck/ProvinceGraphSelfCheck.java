package testing.selfcheck;

import contracts.OrderForms;
import domain.GameMap;
import domain.Province;
import domain.UnitType;
import parsing.datc.DATCParser;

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