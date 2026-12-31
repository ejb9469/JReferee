package game.press;

import domain.Nation;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;


/** Powers addressed by a message. */
public sealed interface PressAudience
        permits PressAudience.Private, PressAudience.Broadcast {

    Set<Nation> recipients();

    default boolean includes(Nation nation) {
        return recipients().contains(Objects.requireNonNull(nation, "nation"));
    }


    record Private(Set<Nation> recipients) implements PressAudience {

        public Private {
            Objects.requireNonNull(recipients, "recipients");
            if (recipients.isEmpty())
                throw new IllegalArgumentException("Private press needs recipients");

            // Nation order gives group conversations a stable participant order.
            recipients = Collections.unmodifiableSet(EnumSet.copyOf(recipients));
        }

    }

    record Broadcast() implements PressAudience {

        private static final Set<Nation> RECIPIENTS =
                Collections.unmodifiableSet(EnumSet.allOf(Nation.class));

        @Override
        public Set<Nation> recipients() {
            // Eliminated powers remain part of the game's press history.
            return RECIPIENTS;
        }

    }

}