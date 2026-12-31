package session;

import adjudication.Justice;
import domain.GamePhase;
import game.Game;
import game.GameEnder;
import game.GameFactory;
import game.GameMoment;
import game.GameState;
import game.press.PressAudience;
import misc.scoring.ScoringSystem;
import phase.movement.MovementProcessor;

import java.time.Duration;
import java.util.*;


/** Execution and communication rules for one session. */
public record SessionRules(
        MovementProcessor.Policy movementPolicy,
        int adjudicationTrials,
        long adjudicationSeed,
        GameEnder ending,
        ScoringSystem scoring,
        long seed,
        PressMode pressMode,
        Set<GamePhase> pressPhases,
        Map<GamePhase, Duration> phaseLengths
) {

    public enum PressMode { GUNBOAT, PUBLIC, FULL }

    public SessionRules {
        Objects.requireNonNull(movementPolicy, "movementPolicy");
        Objects.requireNonNull(ending, "ending");
        Objects.requireNonNull(scoring, "scoring");
        Objects.requireNonNull(pressMode, "pressMode");
        if (adjudicationTrials < 1)
            throw new IllegalArgumentException("Adjudication trials must be positive");
        pressPhases = Set.copyOf(pressPhases);
        phaseLengths = Map.copyOf(phaseLengths);
        if (pressMode == PressMode.GUNBOAT && !pressPhases.isEmpty())
            throw new IllegalArgumentException("Gunboat games cannot have press windows");
        for (Duration length : phaseLengths.values())
            if (length.isNegative() || length.isZero())
                throw new IllegalArgumentException("Phase durations must be positive");
    }

    public SessionRules(GameEnder ending, PressMode pressMode) {
        this(MovementProcessor.Policy.SZYKMAN_JUSTICE, Justice.NUM_TRIALS_DEFAULT,
                Justice.SHUFFLE_SEED_DEFAULT, ending, ScoringSystem.SUM_OF_SQUARES, 0,
                pressMode, pressMode == PressMode.GUNBOAT ? Set.of() : EnumSet.allOf(GamePhase.class),
                Map.of());
    }

    /** Creates a gunboat configuration without deadlines. */
    public static SessionRules gunboat(int lastYear) {
        return new SessionRules(GameEnder.fixed(lastYear), PressMode.GUNBOAT);
    }

    public Game createGame(GameState position) {
        return GameFactory.create(position, this.movementPolicy, this.adjudicationTrials,
                this.adjudicationSeed, null);
    }

    public String rulesetId() {
        // Retain the runner's adjudication identity for compatible phase archives.
        return "jreferee-agent-v1:" + this.movementPolicy + ":"
                + this.adjudicationTrials + ":" + this.adjudicationSeed;
    }

    public Optional<Duration> phaseLength(GameMoment moment) {
        return Optional.ofNullable(this.phaseLengths.get(moment.gamePhase()));
    }

    public boolean allowsPress(GameMoment moment, PressAudience audience) {
        Objects.requireNonNull(audience, "audience");
        return this.pressPhases.contains(moment.gamePhase()) && switch (this.pressMode) {
            case GUNBOAT -> false;
            case PUBLIC -> audience instanceof PressAudience.Broadcast;
            case FULL -> true;
        };
    }

}
