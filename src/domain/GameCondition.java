package domain;

@Deprecated(forRemoval = true)  // not used anywhere
public enum GameCondition {

    ACTIVE,
    SOLO,
    DRAW,
    CONCESSION,
    DEADLOCK,
    ABANDONED,
    PAUSED,
    TIMEOUT_HRS,
    TIMEOUT_YRS,
    GM

}
