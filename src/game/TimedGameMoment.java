package game;

import domain.GamePhase;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;


/** A game phase with a recorded event timestamp. */
public final class TimedGameMoment extends GameMoment {

    private final Instant instant;


    public TimedGameMoment(int year, GamePhase gamePhase, Instant instant) {
        super(year, gamePhase);
        this.instant = Objects.requireNonNull(instant, "instant");
    }

    public TimedGameMoment(GameMoment moment, Instant instant) {
        this(Objects.requireNonNull(moment, "moment").year(), moment.gamePhase(), instant);
    }

    public final Instant instant() {
        return this.instant;
    }

    @Override
    public final Optional<Instant> timestamp() {
        return Optional.of(this.instant);
    }

    @Override
    public final GameMoment gameMoment() {
        // Position keys omit the event timestamp.
        return new GameMoment(year(), gamePhase());
    }

    /** Orders timed values within the same phase by timestamp. */
    @Override
    public final int compareTo(GameMoment other) {
        int phaseOrder = super.compareTo(other);
        return phaseOrder == 0 && other instanceof TimedGameMoment timed
                ? this.instant.compareTo(timed.instant) : phaseOrder;
    }

}