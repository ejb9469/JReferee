package domain;

public enum Geography {

    WATER,
    COASTAL,
    INLAND,

    /**
     * Coastal province where fleets may convoy armies. Armies may also enter
     * and leave directly along adjacent land connections.
     * (e.g. Gibralar, Baleares)
     */
    STRAIT;

    /** Whether a fleet occupying this terrain may convoy an army. */
    public boolean canConvoy() {
        return this == WATER || this == STRAIT;
    }

}