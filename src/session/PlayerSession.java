package session;

import domain.Nation;
import game.press.PressAudience;
import game.press.PressMessage;

import java.util.UUID;


/** Access bound to one power by the trusted session host. */
public interface PlayerSession {

    Nation power();

    SessionView.Player view();

    long submit(PhaseTicket expectedPhase, long expectedOrdersVersion, PhaseOrders orders);

    long setReady(PhaseTicket expectedPhase, long expectedOrdersVersion, boolean ready);

    PressMessage send(PhaseTicket expectedPhase, UUID messageId, PressAudience audience,
                      String subject, String body);

}
