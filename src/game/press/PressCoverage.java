package game.press;


/** Availability of one power's press over a transcript's recording interval. */
public enum PressCoverage {

    COMPLETE,       // Includes an empty transcript when no messages were exchanged.
    PARTIAL,        // Some messages may be absent.
    UNAVAILABLE;    // No transcript is available for this perspective.

}