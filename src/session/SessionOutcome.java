package session;

import domain.Nation;
import game.GameEnder;
import game.GameState;

import java.util.*;


/** Completed-game result; scores use the configured reward scale. */
public record SessionOutcome(Reason reason, Optional<Nation> winner, Map<Nation, Double> scores) {

    public enum Reason { SOLO, YEAR_LIMIT, STOCHASTIC_END }

    public SessionOutcome {
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(winner, "winner");
        scores = Map.copyOf(scores);
        if ((reason == Reason.SOLO) != winner.isPresent())
            throw new IllegalArgumentException("Only a solo has a winner");
        if (!scores.keySet().equals(EnumSet.allOf(Nation.class))
                || scores.values().stream().anyMatch(score -> !Double.isFinite(score)))
            throw new IllegalArgumentException("Finite scores are required for all nations");
    }

    static Optional<SessionOutcome> at(GameState position, SessionRules rules) {
        rules.ending().checkYear(position.moment().year());
        Nation winner = GameEnder.winner(position);
        Reason reason;
        if (winner != null)
            reason = Reason.SOLO;
        else if (!rules.ending().ended(position, rules.seed()))
            return Optional.empty();
        else
            reason = rules.ending().stochastic() ? Reason.STOCHASTIC_END : Reason.YEAR_LIMIT;

        return Optional.of(new SessionOutcome(reason, Optional.ofNullable(winner),
                rules.scoring().rewards(GameEnder.centers(position))));
    }

}
