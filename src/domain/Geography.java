package domain;

public enum Geography {

    WATER,
    COASTAL,
    INLAND,

    /**
     * Island-and-sea space with Baleares rules: either unit type can occupy it,
     * and armies enter and leave only by convoy. It may be a supply center.
     */
    STRAIT;

    /** Whether a fleet occupying this terrain may convoy an army. */
    public boolean canConvoy() {
        return this == WATER || this == STRAIT;
    }

}