package game.press;

import game.GameMoment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;


/** Immutable ledger of recorded broadcast press messages (public press). */
public class PublicPress implements PressTranscript {

    private final UUID gameId;
    private final GameMoment recordingStart;
    private final GameMoment capturedPhase;
    private final List<PressMessage> messages;


    PublicPress(PressHistory history) {
        Objects.requireNonNull(history, "history");
        this.gameId = history.gameId();
        this.recordingStart = history.recordingStart();
        this.capturedPhase = history.capturedPhase();

        List<PressMessage> broadcasts = new ArrayList<>();
        for (PressMessage message : history.messages()) {
            // Private conversations may address every power and still remain private.
            if (message.audience() instanceof PressAudience.Broadcast)
                broadcasts.add(message);
        }

        // Retain the captured append order and no reference to the private history.
        this.messages = List.copyOf(broadcasts);
    }


    @Override
    public UUID gameId() {
        return this.gameId;
    }

    @Override
    public GameMoment recordingStart() {
        return this.recordingStart;
    }

    @Override
    public GameMoment capturedPhase() {
        return this.capturedPhase;
    }

    @Override
    public List<PressMessage> messages() {
        return this.messages;
    }

}