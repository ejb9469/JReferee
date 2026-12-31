package game.press;

import contracts.PressForm;
import domain.Nation;
import game.GameMoment;
import game.TimedGameMoment;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;


/** Immutable, attributed press for one game phase. */
public record PressMessage(
        UUID id,
        GameMoment moment,
        Nation sender,
        PressAudience audience,
        String subject,
        String body,
        Optional<PressSource> source
) implements PressForm, Comparable<PressMessage> {

    public PressMessage {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(moment, "moment");
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(audience, "audience");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(source, "source");

        if (body.isBlank())
            throw new IllegalArgumentException("Press body must not be blank");

        // Chat messages may have no subject. Keep source text and whitespace intact.
        // An untimed moment preserves an unavailable source timestamp.
    }


    /** Constructor retained for existing Game and GameRecord callers. */
    public PressMessage(
            UUID id,
            GameMoment moment,
            Nation sender,
            Set<Nation> recipients,
            String subject,
            String body
    ) {
        this(id, moment, sender, new PressAudience.Private(recipients),
                subject, body, Optional.empty());

        // Preserve the subject requirement of the original constructor.
        if (subject.isBlank())
            throw new IllegalArgumentException("Press subject must not be blank");
    }

    /** Accepts the earlier split phase/timestamp representation. */
    public PressMessage(
            UUID id,
            GameMoment phase,
            Optional<Instant> sentAt,
            Nation sender,
            PressAudience audience,
            String subject,
            String body,
            Optional<PressSource> source
    ) {
        this(id, timedMoment(phase, sentAt), sender, audience, subject, body, source);
    }

    public GameMoment phase() {
        return this.moment.gameMoment();
    }

    public Optional<Instant> sentAt() {
        return this.moment.timestamp();
    }

    @Override
    public Set<Nation> recipients() {
        return this.audience.recipients();
    }

    /**
     * Orders by game moment, then ID.
     * Ordering is inconsistent with equals for differing versions of the same ID and moment.
     */
    @Override
    public int compareTo(PressMessage other) {
        Objects.requireNonNull(other, "other");

        int momentOrder = this.moment.compareTo(other.moment);
        if (momentOrder != 0)
            return momentOrder;

        // Keep distinct messages with equal or unavailable timestamps in sorted collections.
        return this.id.compareTo(other.id);
    }

    private static GameMoment timedMoment(GameMoment phase, Optional<Instant> sentAt) {
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(sentAt, "sentAt");

        // Do not discard a timestamp already carried by the supplied phase.
        if (sentAt.isEmpty())
            return phase;
        if (phase.timestamp().isPresent() && !phase.timestamp().equals(sentAt))
            throw new IllegalArgumentException("Press timestamps disagree");

        return ( new TimedGameMoment(phase, sentAt.orElseThrow()) );
    }

}