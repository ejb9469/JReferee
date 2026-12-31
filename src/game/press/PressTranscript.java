package game.press;

import game.GameMoment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;


/** Immutable press captured at a particular point in a game. */
public sealed interface PressTranscript
        permits PressHistory, PressView {

    UUID gameId();

    GameMoment recordingStart();

    GameMoment capturedPhase();

    List<PressMessage> messages();


    /** Returns this transcript's messages for one recorded phase. */
    default List<PressMessage> at(GameMoment phase) {
        Objects.requireNonNull(phase, "phase");

        // An out-of-range phase has no coverage in this transcript.
        if (phase.compareTo(recordingStart()) < 0
                || phase.compareTo(capturedPhase()) > 0)
            throw new IllegalArgumentException("Phase is outside the recording interval");

        List<PressMessage> matching = new ArrayList<>();
        for (PressMessage message : messages()) {
            if (message.phase().equals(phase))
                matching.add(message);
        }

        return List.copyOf(matching);
    }

}