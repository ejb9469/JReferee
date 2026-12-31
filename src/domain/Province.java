package domain;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public enum Province {

    Boh("Bohemia", false, false),
    Bud("Budapest", Geography.INLAND, true, Nation.AUSTRIA),
    Gal("Galicia", false, false),
    Tri("Trieste", Geography.COASTAL, true, Nation.AUSTRIA, 7, false, false),
    Tyr("Tyrolia", false, false),
    Vie("Vienna", Geography.INLAND, true, Nation.AUSTRIA),

    Cly("Clyde", Geography.COASTAL, false, null, 3, false, false),
    Edi("Edinburgh", Geography.COASTAL, true, Nation.ENGLAND, 2, false, false),
    Lvp("Liverpool", Geography.COASTAL, true, Nation.ENGLAND, 4, false, false),
    Lon("London", Geography.COASTAL, true, Nation.ENGLAND, 2, false, false),
    Wal("Wales", Geography.COASTAL, false, null, 3, false, false),
    Yor("Yorkshire", Geography.COASTAL, false, null, 1, false, false),

    Bre("Brest", Geography.COASTAL, true, Nation.FRANCE, 17, false, false),
    Bur("Burgundy", false, false),
    Gas("Gascony", Geography.COASTAL, false, null, 16, false, false),
    Mar("Marseilles", Geography.COASTAL, true, Nation.FRANCE, 14, false, false),
    Par("Paris", Geography.INLAND, true, Nation.FRANCE),
    Pic("Picardy", Geography.COASTAL, false, null, 18, false, false),

    Ber("Berlin", Geography.COASTAL, true, Nation.GERMANY, 22, false, false),
    Kie("Kiel", Geography.COASTAL, true, Nation.GERMANY, 21, false, false),
    Mun("Munich", Geography.INLAND, true, Nation.GERMANY),
    Pru("Prussia", Geography.COASTAL, false, null, 23, false, false),
    Ruh("Ruhr", false, false),
    Sil("Silesia", false, false),

    Apu("Apulia", Geography.COASTAL, false, null, 9, false, false),
    Nap("Naples", Geography.COASTAL, true, Nation.ITALY, 10, false, false),
    Pie("Piedmont", Geography.COASTAL, false, null, 13, false, false),
    Rom("Rome", Geography.COASTAL, true, Nation.ITALY, 11, false, false),
    Tus("Tuscany", Geography.COASTAL, false, null, 12, false, false),
    Ven("Venice", Geography.COASTAL, true, Nation.ITALY, 8, false, false),

    Lvn("Livonia", Geography.COASTAL, false, null, 24, false, false),
    Mos("Moscow", Geography.INLAND, true, Nation.RUSSIA),
    Sev("Sevastopol", Geography.COASTAL, true, Nation.RUSSIA, 6, false, false),
    Stp("St Petersburg", Geography.INLAND, true, Nation.RUSSIA, 25, false, false),
    Ukr("Ukraine", false, false),
    War("Warsaw", Geography.INLAND, true, Nation.RUSSIA),

    Ank("Ankara", Geography.COASTAL, true, Nation.TURKEY, 4, false, false),
    Arm("Armenia", Geography.COASTAL, false, null, 5, false, false),
    Con("Constantinople", Geography.COASTAL, true, Nation.TURKEY, 3, true, false),
    Smy("Smyrna", Geography.COASTAL, true, Nation.TURKEY, 2, false, false),
    Syr("Syria", Geography.COASTAL, false, null, 1, false, false),

    Alb("Albania", Geography.COASTAL, false, null, 6, false, false),
    Bel("Belgium", Geography.COASTAL, true, null, 19, false, false),
    Bul("Bulgaria", Geography.INLAND, true, null, 4, false, false),
    Den("Denmark", Geography.COASTAL, true, null, 22, true, false),
    Fin("Finland", Geography.COASTAL, false, null, 24, false, false),
    Gre("Greece", Geography.COASTAL, true, null, 5, false, false),
    Hol("Holland", Geography.COASTAL, true, null, 20, false, false),
    Nwy("Norway", Geography.COASTAL, true, null, 24, false, false),
    Naf("North Africa", Geography.COASTAL, false, null, 2, false, false),
    Por("Portugal", Geography.COASTAL, true, null, 16, false, false),
    Rum("Rumania", Geography.COASTAL, true, null, 5, false, false),
    Ser("Serbia", false, true),
    Spa("Spain", Geography.INLAND, true, null, 15, false, false),
    Swe("Sweden", Geography.COASTAL, true, null, 23, false, false),
    Tun("Tunis", Geography.COASTAL, true, null, 1, false, false),

    ADR("Adriatic Sea", true),
    AEG("Aegean Sea", true),
    BAL("Baltic Sea", true),
    BAR("Barents Sea", true),
    BLA("Black Sea", true),
    EAS("Eastern Mediterranean", true),
    ENG("English Channel", true),
    BOT("Gulf of Bothnia", true),
    LYO("Gulf of Lyon", true),
    HEL("Helgoland Bight", true),
    ION("Ionian Sea", true),
    IRI("Irish Sea", true),
    MAO("Mid-Atlantic Ocean", true),
    NAO("North Atlantic Ocean", true),
    NTH("North Sea", true),
    NWG("Norwegian Sea", true),
    SKA("Skagerrak", true),
    TYS("Tyrrhenian Sea", true),
    WES("Western Mediterranean", true),

    StpNC("St Petersburg(nc)", Geography.COASTAL, true, Nation.RUSSIA, 25, false, true, Stp, "nc"),
    StpSC("St Petersburg(sc)", Geography.COASTAL, true, Nation.RUSSIA, 25, false, true, Stp, "sc"),
    SpaNC("Spain(nc)", Geography.COASTAL, true, null, 15, false, true, Spa, "nc"),
    SpaSC("Spain(sc)", Geography.COASTAL, true, null, 15, false, true, Spa, "sc"),
    BulEC("Bulgaria(ec)", Geography.COASTAL, true, null, 4, false, true, Bul, "ec"),
    BulSC("Bulgaria(sc)", Geography.COASTAL, true, null, 4, false, true, Bul, "sc"),

    Swi("Switzerland", false, false);

    public static final char SUFFIX_DELIM = '/';

    public final String fullName;
    public boolean supplyCenter;
    public Nation homeowner;
    public Geography geography;
    public int coastId;
    public CoastType coastType;
    public Province parent;
    public String suffix = "";

    // Graph construction starts after all enum constants exist.
    private static final Province[] ENUM_VALUES = values();
    private static final GameMap STANDARD_MAP = standardAdjacency();
    private static volatile GameMap defaultMap = STANDARD_MAP;
    private static volatile Map<String, Province> aliasesMap = defaultAliases();

    Province(String name, Geography terrain, boolean center, Nation home,
             int coast, boolean canal, boolean split, Province parent, String suffix) {
        this.fullName = name;
        this.geography = terrain;
        this.supplyCenter = terrain != Geography.WATER && (center || home != null);
        this.homeowner = terrain == Geography.WATER ? null : home;
        this.coastId = terrain == Geography.COASTAL ? coast : -1;
        this.parent = terrain == Geography.COASTAL ? parent : null;
        this.coastType = terrain != Geography.COASTAL ? CoastType.NONE
                : parent != null ? CoastType.SPLIT
                : canal ? CoastType.CANAL : split ? CoastType.SPLIT : CoastType.NORMAL;
        this.suffix = suffix;
        if (coastId == -1 && coastType == CoastType.NORMAL)
            throw new IllegalArgumentException("Missing coast ID for " + name);
    }

    Province(String name, Geography terrain, boolean center, Nation home,
             int coast, boolean canal, boolean split) {
        this(name, terrain, center, home, coast, canal, split, null, "");
    }

    Province(String name, Geography terrain, boolean center, Nation home) {
        this(name, terrain, center, home, -1, false, false);
    }

    Province(String name, boolean coastal, boolean center) {
        this(name, coastal ? Geography.COASTAL : Geography.INLAND, center, null);
    }

    Province(String name, boolean water) {
        this(name, Geography.WATER, false, null);
        if (!water)
            throw new IllegalArgumentException("Water constructor requires true");
    }

    static GameMap standardMap() {
        return STANDARD_MAP;
    }

    /** Captures the current process-wide topology, initially the standard map. */
    public static GameMap defaultMap() {
        return defaultMap;
    }

    /** Returns a mutable, deep copy of the current adjacency map. */
    public static Map<Province, Province[]> getAdjacencyMap() {
        return defaultMap.toAdjacencyMap();
    }

    /**
     * Replaces the process-wide graph with a defensive snapshot.
     * Row order and directed edges are preserved. Missing rows remain absent;
     * querying a missing row fails explicitly.
     */
    public static void setAdjacencyMap(Map<Province, Province[]> newAdjMap) {
        defaultMap = GameMap.copyOf(newAdjMap);
    }

    /** Immutable neighbors in adjacency-row order, including exact coast values. */
    public List<Province> neighbors() {
        return neighbors(defaultMap);
    }

    public List<Province> neighbors(GameMap map) {
        return Objects.requireNonNull(map, "map").neighbors(this);
    }

    /**
     * Explicit coast children of this territory in enum order.
     * Ordinary coastal provinces have no explicit coast children.
     * The result reflects current legacy metadata and is immutable.
     */
    public List<Province> coasts() {
        Province territory = canonical(this);
        List<Province> result = new ArrayList<>();
        for (Province province : ENUM_VALUES)
            if (province.parent == territory)
                result.add(province);
        return List.copyOf(result);
    }

    /** Every location with the same canonical territory, in enum order. */
    public List<Province> representations() {
        Province territory = canonical(this);
        List<Province> result = new ArrayList<>();
        for (Province province : ENUM_VALUES)
            if (canonical(province) == territory)
                result.add(province);
        return List.copyOf(result);
    }

    private static Map<String, Province> defaultAliases() {
        Map<String, Province> result = new HashMap<>();
        for (Province province : ENUM_VALUES)
            result.put(province.fullName, province);
        return result;
    }

    /** Resets full-name aliases and retains the legacy live-map return value. */
    public static Map<String, Province> populateAliasesMap() {
        Map<String, Province> result = defaultAliases();
        aliasesMap = result;
        return result;
    }

    public static Map<String, Province> getAliasesMap() {
        return new HashMap<>(aliasesMap);
    }

    public static void setAliasesMap(Map<String, Province> newAliasMap) {
        aliasesMap = new HashMap<>(newAliasMap);
    }

    public boolean isAdjacentTo(Province other) {
        return isAdjacentTo(other, defaultMap);
    }

    public boolean isAdjacentTo(Province other, GameMap map) {
        return Objects.requireNonNull(map, "map").isAdjacent(this, other);
    }

    /** Retains the existing asymmetric split-coast support semantics. */
    public boolean isAdjacentToIgnoreSplitCoast(Province other) {
        return isAdjacentToIgnoreSplitCoast(other, defaultMap);
    }

    public boolean isAdjacentToIgnoreSplitCoast(Province other, GameMap map) {
        if (isAdjacentTo(other, map))
            return true;

        if (coastType == CoastType.SPLIT && other.coastType == CoastType.SPLIT) {
            if (parent != null && other.parent != null)
                return parent.isAdjacentTo(other.parent, map);
            if (parent != null || other.parent != null)
                return parent.isAdjacentTo(other, map) || isAdjacentTo(other.parent, map);
        } else if (other.coastType == CoastType.SPLIT && other.parent != null) {
            return isAdjacentTo(other.parent, map);
        }
        return false;
    }

    /** Retains coast-ID filtering used by existing movement and support code. */
    public static boolean adjacentBySea(Province from, Province to) {
        return adjacentBySea(from, to, defaultMap);
    }

    public static boolean adjacentBySea(Province from, Province to, GameMap map) {
        if (!from.isAdjacentToIgnoreSplitCoast(to, map))
            return false;
        return from.geography != Geography.COASTAL || to.geography != Geography.COASTAL
                || Math.abs(from.coastId - to.coastId) == 1;
    }

    public boolean hasCoast() {
        Province base = canonical(this);
        if (base.geography == Geography.COASTAL || base.geography == Geography.STRAIT)
            return true;
        for (Province coast : ENUM_VALUES)
            if (coast.parent == base && coast.geography == Geography.COASTAL)
                return true;
        return false;
    }

    public static boolean equalsIgnoreCoast(Province first, Province second) {
        return canonical(first) == canonical(second);
    }

    public static Province canonical(Province province) {
        return province == null || province.parent == null ? province : province.parent;
    }

    @Override
    public String toString() {
        String base = parent == null ? name() : parent.name();
        return suffix.isEmpty() ? base : base + SUFFIX_DELIM + suffix;
    }

    private static void row(Map<Province, Province[]> graph, Province from, Province... neighbors) {
        if (graph.putIfAbsent(from, neighbors) != null)
            throw new IllegalStateException("Duplicate adjacency row: " + from);
    }

    private static GameMap standardAdjacency() {
        Map<Province, Province[]> graph = new EnumMap<>(Province.class);
        row(graph, Boh, Mun, Sil, Gal, Tyr, Vie);
        row(graph, Bud, Vie, Gal, Tri, Ser, Rum);
        row(graph, Gal, Sil, Boh, Vie, Bud, Rum, Ukr, War);
        row(graph, Tri, Tyr, Ven, ADR, Alb, Ser, Bud, Vie);
        row(graph, Tyr, Mun, Boh, Vie, Tri, Ven, Pie);
        row(graph, Vie, Tyr, Boh, Gal, Bud, Tri);
        row(graph, Cly, NAO, NWG, Edi, Lvp);
        row(graph, Edi, Cly, NWG, NTH, Yor, Lvp);
        row(graph, Lvp, NAO, Cly, Edi, Yor, Wal, IRI);
        row(graph, Lon, Wal, Yor, NTH, ENG);
        row(graph, Wal, Lvp, Yor, Lon, ENG, IRI);
        row(graph, Yor, Edi, NTH, Lon, Wal, Lvp);
        row(graph, Bre, ENG, Pic, Par, Gas, MAO);
        row(graph, Bur, Bel, Ruh, Mun, Mar, Gas, Par, Pic);
        row(graph, Gas, Bre, Par, Bur, Mar, Spa, SpaNC, MAO);
        row(graph, Mar, Bur, Pie, LYO, Spa, SpaSC, Gas);
        row(graph, Par, Bre, Pic, Bur, Gas);
        row(graph, Pic, ENG, Bel, Bur, Par, Bre);
        row(graph, Ber, BAL, Pru, Sil, Mun, Kie);
        row(graph, Kie, Den, BAL, Ber, Mun, Ruh, Hol, HEL);
        row(graph, Mun, Kie, Ber, Sil, Boh, Tyr, Bur, Ruh);
        row(graph, Pru, BAL, Lvn, War, Sil, Ber);
        row(graph, Ruh, Hol, Kie, Mun, Bur, Bel);
        row(graph, Sil, Ber, Pru, War, Gal, Boh, Mun);
        row(graph, Apu, ADR, ION, Nap, Rom, Ven);
        row(graph, Nap, Apu, ION, TYS, Rom);
        row(graph, Pie, Tyr, Ven, Tus, LYO, Mar);
        row(graph, Rom, Ven, Apu, Nap, TYS, Tus);
        row(graph, Tus, Ven, Rom, TYS, LYO, Pie);
        row(graph, Ven, Tyr, Tri, ADR, Apu, Rom, Tus, Pie);
        row(graph, Lvn, BOT, Stp, StpSC, Mos, War, Pru, BAL);
        row(graph, Mos, Stp, Sev, Ukr, War, Lvn);
        row(graph, Sev, Mos, Arm, BLA, Rum, Ukr);
        row(graph, Stp, BAR, Mos, Lvn, BOT, Fin, Nwy);
        row(graph, Ukr, Mos, Sev, Rum, Gal, War);
        row(graph, War, Lvn, Mos, Ukr, Gal, Sil, Pru);
        row(graph, Ank, BLA, Arm, Smy, Con);
        row(graph, Arm, Sev, Syr, Smy, Ank, BLA);
        row(graph, Con, BLA, Ank, Smy, AEG, Bul, BulEC, BulSC);
        row(graph, Smy, Ank, Arm, Syr, EAS, AEG, Con);
        row(graph, Syr, Arm, EAS, Smy);
        row(graph, Alb, Tri, Ser, Gre, ION, ADR);
        row(graph, Bel, NTH, Hol, Ruh, Bur, Pic, ENG);
        row(graph, Bul, Rum, BLA, Con, AEG, Gre, Ser);
        row(graph, Fin, Nwy, Stp, StpSC, BOT, Swe);
        row(graph, Gre, Ser, Bul, BulSC, AEG, ION, Alb);
        row(graph, Hol, NTH, HEL, Kie, Ruh, Bel);
        row(graph, Nwy, NWG, BAR, Stp, StpNC, Fin, Swe, SKA, NTH);
        row(graph, Naf, WES, Tun, MAO);
        row(graph, Por, Spa, SpaNC, SpaSC, MAO);
        row(graph, Rum, Ukr, Sev, BLA, Bul, BulEC, Ser, Bud, Gal);
        row(graph, Ser, Bud, Rum, Bul, Gre, Alb, Tri);
        row(graph, Spa, Gas, Mar, LYO, WES, MAO, Por);
        row(graph, Swe, Nwy, Fin, BOT, BAL, Den, SKA);
        row(graph, Tun, TYS, ION, Naf, WES);
        row(graph, Den, SKA, Swe, BAL, Kie, HEL, NTH);
        row(graph, ADR, Tri, Alb, ION, Apu, Ven);
        row(graph, AEG, Bul, BulSC, Con, Smy, EAS, ION, Gre);
        row(graph, BAL, Swe, BOT, Lvn, Pru, Ber, Kie, Den);
        row(graph, BAR, NWG, Nwy, Stp, StpNC);
        row(graph, BLA, Sev, Arm, Ank, Con, Bul, BulEC, Rum);
        row(graph, EAS, Smy, Syr, ION, AEG);
        row(graph, ENG, Lon, NTH, Bel, Pic, Bre, MAO, IRI, Wal);
        row(graph, BOT, Fin, Stp, StpSC, Lvn, BAL, Swe);
        row(graph, LYO, Mar, Pie, Tus, TYS, WES, Spa, SpaSC);
        row(graph, HEL, NTH, Den, Kie, Hol);
        row(graph, ION, ADR, Alb, Gre, AEG, EAS, Tun, TYS, Nap, Apu);
        row(graph, IRI, NAO, Lvp, Wal, ENG, MAO);
        row(graph, MAO, NAO, IRI, ENG, Bre, Gas, Spa, SpaNC, SpaSC, Por, WES, Naf);
        row(graph, NAO, NWG, Cly, Lvp, IRI, MAO);
        row(graph, NTH, NWG, Nwy, SKA, Den, HEL, Hol, Bel, ENG, Lon, Yor, Edi);
        row(graph, NWG, BAR, Nwy, NTH, Edi, Cly, NAO);
        row(graph, SKA, Nwy, Swe, Den, NTH);
        row(graph, TYS, Tus, Rom, Nap, ION, Tun, WES, LYO);
        row(graph, WES, LYO, TYS, Tun, Naf, Spa, SpaSC, MAO);
        row(graph, StpNC, BAR, Nwy);
        row(graph, StpSC, Fin, Lvn, BOT);
        row(graph, SpaNC, MAO, Gas, Por);
        row(graph, SpaSC, MAO, Mar, LYO, WES, Por);
        row(graph, BulEC, Rum, BLA, Con);
        row(graph, BulSC, Con, AEG, Gre);
        row(graph, Swi);
        if (graph.size() != ENUM_VALUES.length)
            throw new IllegalStateException("Incomplete standard adjacency");
        return GameMap.copyOf(graph);
    }

}