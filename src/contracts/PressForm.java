package contracts;

import domain.Nation;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;


/** Message properties (read-only) shared by press representations. */
public interface PressForm {

    UUID                id();
    Nation              sender();
    Collection<Nation>  recipients();
    String              body();

    // Recipients are distinct, immutable and nonempty. A broadcast addresses every power.
    // Phase identity belongs to each representation: a GameMoment or a viewer turn index.


    default boolean isVisibleTo(Nation nation) {
        Objects.requireNonNull(nation, "nation");

        // The sender retains their sent messages even when absent from the address list.
        return sender() == nation || recipients().contains(nation);
    }

    /** Returns the conversation's participants in nation order. */
    default Set<Nation> participants() {
        Set<Nation> participants = EnumSet.of(sender());
        participants.addAll(recipients());

        // A stable order groups replies regardless of which participant sent them.
        return Collections.unmodifiableSet(participants);
    }

}