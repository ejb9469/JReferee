package game;

import domain.GamePhase;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;


/** Immutable year and phase, with optional timing supplied by a subclass (`TimedGameMoment`). */
public sealed class GameMoment implements Comparable<GameMoment>
        permits TimedGameMoment {  // may be un-sealed in the future

    private final int year;
    private final GamePhase gamePhase;


    public GameMoment(int year, GamePhase gamePhase) {
        this.year = year;
        this.gamePhase = Objects.requireNonNull(gamePhase, "gamePhase");
    }

    public final int year() {
        return this.year;
    }

    public final GamePhase gamePhase() {
        return this.gamePhase;
    }

    public Optional<Instant> timestamp() {
        return Optional.empty();
    }

    /** Returns the untimed phase identity used by positions and indexes. */
    public GameMoment gameMoment() {
        return this;
    }

    public final boolean samePhaseAs(GameMoment other) {
        return comparePhaseTo(other) == 0;
    }

    /** Compares year and phase, ignoring event timestamps. */
    public final int comparePhaseTo(GameMoment other) {
        Objects.requireNonNull(other, "other");

        int yearOrder = Integer.compare(this.year, other.year);
        return yearOrder != 0 ? yearOrder
                : Integer.compare(this.gamePhase.ordinal(), other.gamePhase.ordinal());
    }

    /** Orders by phase, placing untimed values before timed values. */
    @Override
    public int compareTo(GameMoment other) {
        int phaseOrder = comparePhaseTo(other);
        if (phaseOrder != 0)
            return phaseOrder;

        // Mixed collections need a consistent order between the two representations.
        return Boolean.compare(this instanceof TimedGameMoment, other instanceof TimedGameMoment);
    }

    @Override
    public final boolean equals(Object other) {
        // Both representations use the same phase and timestamp value rule.
        return this == other || other instanceof GameMoment moment && compareTo(moment) == 0;
    }

    @Override
    public final int hashCode() {
        int phaseHash = 31 * Integer.hashCode(this.year) + this.gamePhase.hashCode();
        return timestamp().map(instant -> 31 * phaseHash + instant.hashCode()).orElse(phaseHash);
    }

    @Override
    public final String toString() {
        return getClass().getSimpleName() + "[year=" + this.year + ", gamePhase=" + this.gamePhase
                + timestamp().map(instant -> ", instant=" + instant).orElse("") + "]";
    }

}