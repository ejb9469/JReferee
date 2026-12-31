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
        GameMoment phase,
        Optional<Instant> sentAt,
        Nation sender,
        PressAudience audience,
        String subject,
        String body,
        Optional<PressSource> source
) implements PressForm {

    public PressMessage {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(sentAt, "sentAt");
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(audience, "audience");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(source, "source");

        if (body.isBlank())
            throw new IllegalArgumentException("Press body must not be blank");

        // Chat messages may have no subject. Keep source text and whitespace intact.
        // Empty sentAt/source values preserve genuinely unavailable source metadata.
    }


    /** Constructor retained for existing Game and GameRecord callers. */
    public PressMessage(
            UUID id,
            TimedGameMoment moment,
            Nation sender,
            Set<Nation> recipients,
            String subject,
            String body
    ) {
        this(id,
                Objects.requireNonNull(moment, "moment").gameMoment(),
                Optional.of(moment.instant()),
                sender,
                new PressAudience.Private(recipients),
                subject,
                body,
                Optional.empty());

        // Preserve the subject requirement of the original constructor.
        if (subject.isBlank())
            throw new IllegalArgumentException("Press subject must not be blank");
    }


    @Override
    public Set<Nation> recipients() {
        return this.audience.recipients();
    }

    /** @deprecated Use phase() and sentAt() when reading imported press. */
    @Deprecated
    public TimedGameMoment moment() {
        // Legacy callers require a timestamp; missing timestamps must stay explicit.
        Instant instant = this.sentAt.orElseThrow(
                () -> new IllegalStateException("Press message has no recorded timestamp"));

        return new TimedGameMoment(this.phase.year(), this.phase.gamePhase(), instant);
    }

}