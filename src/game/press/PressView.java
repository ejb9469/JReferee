package game.press;

import domain.Nation;
import game.GameMoment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;


/** Immutable transcript from one power's perspective. */
public final class PressView implements PressTranscript {

    private final UUID gameId;
    private final Nation viewer;
    private final GameMoment recordingStart;
    private final GameMoment capturedPhase;
    private final List<PressMessage> messages;
    private final PressCoverage coverage;


    PressView(PressHistory history, Nation viewer) {
        Objects.requireNonNull(history, "history");
        this.viewer = Objects.requireNonNull(viewer, "viewer");
        this.gameId = history.gameId();
        this.recordingStart = history.recordingStart();
        this.capturedPhase = history.capturedPhase();
        this.coverage = history.coverage().get(viewer);

        List<PressMessage> visible = new ArrayList<>();
        for (PressMessage message : history.messages()) {
            if (message.isVisibleTo(viewer))
                visible.add(message);
        }

        // Keep only the filtered copy; the complete history is never retained here.
        this.messages = List.copyOf(visible);
    }


    @Override
    public UUID gameId() {
        return this.gameId;
    }

    public Nation viewer() {
        return this.viewer;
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

    public PressCoverage coverage() {
        return this.coverage;
    }

}