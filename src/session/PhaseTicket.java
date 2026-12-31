package session;

import game.GameMoment;

import java.util.Objects;
import java.util.UUID;


/** Identifies one session command window. */
public record PhaseTicket(UUID sessionId, UUID windowId, GameMoment moment) {

    public PhaseTicket {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(windowId, "windowId");
        moment = Objects.requireNonNull(moment, "moment").gameMoment();
    }

}
