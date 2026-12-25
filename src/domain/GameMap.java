package domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable directed adjacency over the existing Province vocabulary.
 *
 * <p>This initial extraction owns topology. Terrain, coast relationships and
 * center metadata retain their legacy representation on Province. Selecting a
 * map for an entire game requires propagating it through game states and rule
 * evaluation; constructing a GameMap does not change the engine's default.</p>
 */
public class GameMap {

    private final EnumMap<Province, List<Province>>         rows    = new EnumMap<>(Province.class);
    private final EnumMap<Province, EnumSet<Province>>      edges   = new EnumMap<>(Province.class);

    private GameMap(Map<Province, Province[]> source) {
        Objects.requireNonNull(source, "adjacency map");
        source.forEach((province, neighbors) -> {
            Objects.requireNonNull(province, "province");
            List<Province> row = List.of(Objects.requireNonNull(neighbors, "neighbors").clone());
            EnumSet<Province> membership = EnumSet.noneOf(Province.class);
            membership.addAll(row);
            rows.put(province, row);
            edges.put(province, membership);
        });
    }

    /**
     * Snapshots ordered rows, preserving duplicates and directed edges.
     * Missing rows remain absent and fail explicitly when queried.
     */
    public static GameMap copyOf(Map<Province, Province[]> adjacency) {
        return new GameMap(adjacency);
    }

    /** The original standard topology, unaffected by legacy default overrides. */
    public static GameMap standard() {
        return Province.standardMap();
    }

    /** Immutable neighbors in the supplied row order. */
    public List<Province> neighbors(Province province) {
        List<Province> result = rows.get(Objects.requireNonNull(province, "province"));
        if (result == null)
            throw new IllegalStateException("No adjacency entry for " + province);
        return result;
    }

    public boolean isAdjacent(Province from, Province to) {
        EnumSet<Province> neighbors = edges.get(Objects.requireNonNull(from, "from"));
        if (neighbors == null)
            throw new IllegalStateException("No adjacency entry for " + from);
        return neighbors.contains(to);
    }

    /** A mutable map with independently owned neighbor arrays. */
    public Map<Province, Province[]> toAdjacencyMap() {
        Map<Province, Province[]> result = new HashMap<>();
        rows.forEach((province, neighbors) -> result.put(province, neighbors.toArray(Province[]::new)));
        return result;
    }

}