package analysis.tactics.detective;

import analysis.tactics.TacticalContext;
import contracts.OrderForms;
import domain.GameMap;
import domain.Geography;
import domain.OrderType;
import domain.Province;
import domain.UnitType;
import phase.Order;
import phase.UnitId;

import java.util.*;


/**
 * Known matching sea-fleet graph. Coast-bearing submissions are preserved;
 * army endpoints are canonical territories. No unknown order is a graph node.
 * Each route calculation uses one immutable topology and only eligible fleets.
 */
final class CandidateConvoyGraph {

    // Construction \\

    private CandidateConvoyGraph() {  }


    // Known matching sea nodes \\

    static Map<Province, UnitId> matchingFleets(
            TacticalContext context,
            Province origin,
            Province destination
    ) {

        Map<Province, UnitId> fleets = new EnumMap<>(Province.class);

        for (Order evidence : context.orders().values()) {

            Order convoy = evidence;

            if (convoy.orderType() != OrderType.CONVOY
                    || convoy.unitType() != UnitType.FLEET)
                continue;

            Province location = context.board().locationOf(convoy.unit());

            if (location.geography != Geography.WATER)
                continue;

            if (Province.canonical(convoy.target()) != origin
                    || Province.canonical(convoy.auxiliaryTarget()) != destination)
                continue;

            fleets.put(location, convoy.unit());

        }

        return fleets;

    }


    // Endpoint geography \\

    static boolean validEndpoints(Province origin, Province destination) {
        return OrderForms.isPotentialConvoyMove(origin, destination);
    }


    // Known-route existence \\

    static boolean hasRoute(
            Province origin,
            Province destination,
            Set<Province> fleetLocations
    ) {
        return hasRoute(origin, destination, fleetLocations, Province.defaultMap());
    }

    static boolean hasRoute(
            Province origin,
            Province destination,
            Set<Province> fleetLocations,
            GameMap map
    ) {

        Map<Province, Set<Province>> graph = connections(fleetLocations, map);
        Set<Province> visited = EnumSet.noneOf(Province.class);
        Deque<Province> frontier = new ArrayDeque<>();

        for (Province sea : graph.keySet()) {

            if (!touchesCoast(sea, origin, map))
                continue;

            visited.add(sea);
            frontier.addLast(sea);

        }

        while (!frontier.isEmpty()) {

            Province current = frontier.removeFirst();

            if (touchesCoast(current, destination, map))
                return true;

            for (Province next : graph.get(current))
                if (visited.add(next))
                    frontier.addLast(next);

        }

        return false;

    }


    // Army endpoint coast contact \\

    static boolean touchesCoast(Province sea, Province endpoint) {
        return touchesCoast(sea, endpoint, Province.defaultMap());
    }

    static boolean touchesCoast(Province sea, Province endpoint, GameMap map) {

        Province territory = Province.canonical(endpoint);

        if (sea.isAdjacentTo(territory, map))
            return true;

        for (Province coast : endpoint.coasts())
            if (sea.isAdjacentTo(coast, map))
                return true;

        return false;

    }


    // Simple candidate path enumeration \\

    /**
     * Enumerates all simple directed sea paths, never repeating a node.
     * The count saturates at two (the only distinction consumers need);
     * the fleet union contains the participants in every candidate path.
     * A fleet touching the destination may end a path or continue to another
     * endpoint-adjacent fleet, yielding a distinct, longer simple path.
     */
    static Routes routes(
            Province origin,
            Province destination,
            Map<Province, UnitId> fleets
    ) {
        return routes(origin, destination, fleets, Province.defaultMap());
    }

    static Routes routes(
            Province origin,
            Province destination,
            Map<Province, UnitId> fleets,
            GameMap map
    ) {

        Map<Province, Set<Province>> graph = connections(fleets.keySet(), map);
        Set<Province> arrivals = EnumSet.noneOf(Province.class);
        for (Province sea : graph.keySet())
            if (touchesCoast(sea, destination, map))
                arrivals.add(sea);
        RouteAccumulator result = new RouteAccumulator();

        for (Province start : graph.keySet())
            if (touchesCoast(start, origin, map))
                enumerate(start, graph, arrivals,
                        EnumSet.noneOf(Province.class), result);

        List<UnitId> participants = new ArrayList<>();

        for (Province sea : result.used)
            participants.add(fleets.get(sea));

        return new Routes(result.count, List.copyOf(participants));

    }

    private static void enumerate(
            Province current,
            Map<Province, Set<Province>> graph,
            Set<Province> arrivals,
            Set<Province> path,
            RouteAccumulator result
    ) {

        path.add(current);

        if (arrivals.contains(current)) {

            result.count = Math.min(2, result.count + 1);
            result.used.addAll(path);

        }

        for (Province next : graph.get(current))
            if (!path.contains(next))
                enumerate(next, graph, arrivals, path, result);

        path.remove(current);

    }

    private static Map<Province, Set<Province>> connections(Set<Province> fleetLocations, GameMap map) {
        Objects.requireNonNull(map, "map");
        Set<Province> nodes = EnumSet.noneOf(Province.class);
        nodes.addAll(Objects.requireNonNull(fleetLocations, "fleetLocations"));
        Map<Province, Set<Province>> graph = new EnumMap<>(Province.class);
        for (Province sea : nodes) {
            Set<Province> neighbors = EnumSet.noneOf(Province.class);
            for (Province next : sea.neighbors(map))
                if (nodes.contains(next))
                    neighbors.add(next);
            graph.put(sea, neighbors);
        }
        return graph;
    }


    // Route summary and traversal state \\

    record Routes(int countBound, List<UnitId> fleets) { }


    private static final class RouteAccumulator {

        private int count;
        private final Set<Province> used = EnumSet.noneOf(Province.class);

        private RouteAccumulator() {  }

    }

}