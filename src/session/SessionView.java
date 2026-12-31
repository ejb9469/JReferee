package session;

import domain.Nation;
import game.GameState;
import game.press.*;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;


/** Immutable perspective on a session. */
public sealed interface SessionView permits SessionView.Public, SessionView.Player {

    PhaseTicket phase();
    SessionStatus status();
    GameState position();
    Optional<Instant> deadline();
    Optional<SessionOutcome> outcome();
    PressTranscript press();

    record Public(
            PhaseTicket phase, SessionStatus status, GameState position,
            Optional<Instant> deadline, Optional<SessionOutcome> outcome, PublicPress press
    ) implements SessionView {
        public Public {
            check(phase, status, position, deadline, outcome, press);
        }
    }

    record Player(
            PhaseTicket phase, SessionStatus status, GameState position,
            Optional<Instant> deadline, Optional<SessionOutcome> outcome,
            Nation power, long ordersVersion, Optional<PhaseOrders> orders,
            boolean ready, PressView press
    ) implements SessionView {
        public Player {
            check(phase, status, position, deadline, outcome, press);
            Objects.requireNonNull(power, "power");
            Objects.requireNonNull(orders, "orders");
            if (ordersVersion < 0 || ready && orders.isEmpty() || press.viewer() != power)
                throw new IllegalArgumentException("Invalid player perspective");
            orders.ifPresent(value -> OrderBook.validate(position, power, value));
        }
    }

    private static void check(
            PhaseTicket phase, SessionStatus status, GameState position,
            Optional<Instant> deadline, Optional<SessionOutcome> outcome, PressTranscript press
    ) {
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(press, "press");
        if (!phase.moment().samePhaseAs(position.moment())
                || !phase.sessionId().equals(press.gameId())
                || !phase.moment().equals(press.capturedPhase())
                || (status == SessionStatus.FINISHED) != outcome.isPresent()
                || status != SessionStatus.ACTIVE && deadline.isPresent())
            throw new IllegalArgumentException("View fields describe different session states");
    }

}
