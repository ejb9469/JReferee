package game.press;

import domain.Nation;
import game.GameMoment;

import java.util.*;


/** Append-only press owned by a session; calls must be serialized by its owner. */
public final class PressLog {

    private final UUID                          gameId;
    private final GameMoment                    recordingStart;
    private final Map<UUID, PressMessage>       messages = new LinkedHashMap<>();
    private final Map<Nation, PressCoverage>    coverage = new EnumMap<>(Nation.class);

    private GameMoment recordedThrough;


    // Construction \\

    public PressLog(PressHistory history) {
        Objects.requireNonNull(history, "history");

        this.gameId = history.gameId();
        this.recordingStart = history.recordingStart();
        this.recordedThrough = history.capturedPhase();
        this.coverage.putAll(history.coverage());

        // History has already checked identity, bounds and coverage.
        for (PressMessage message : history.messages())
            this.messages.put(message.id(), message);
    }

    public static PressLog newGame(UUID gameId, GameMoment start) {
        Map<Nation, PressCoverage> coverage = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            coverage.put(nation, PressCoverage.COMPLETE);

        return new PressLog(new PressHistory(
                gameId, start, start, List.of(), coverage));
    }


    // Recording \\

    /** Appends one accepted message and returns it. */
    public PressMessage append(PressMessage message) {
        Objects.requireNonNull(message, "message");

        if (this.messages.containsKey(message.id()))
            throw new IllegalArgumentException("Duplicate press message ID: " + message.id());
        if (message.phase().compareTo(this.recordedThrough) < 0)
            throw new IllegalArgumentException("Press precedes the recorded phase");

        // The session checks sender authority, current phase and communication windows.
        this.messages.put(message.id(), message);
        this.recordedThrough = message.phase();

        for (Nation nation : Nation.values()) {
            if (message.isVisibleTo(nation) && this.coverage.get(nation) == PressCoverage.UNAVAILABLE)
                this.coverage.put(nation, PressCoverage.PARTIAL);
        }

        // New messages cannot fill gaps in an imported transcript.
        return message;
    }

    /** Captures press through the session's current phase. */
    public PressHistory snapshot(GameMoment currentPhase) {
        currentPhase = Objects.requireNonNull(currentPhase, "currentPhase").gameMoment();
        if (currentPhase.compareTo(this.recordedThrough) < 0)
            throw new IllegalArgumentException("Capture precedes the recorded phase");

        PressHistory history = new PressHistory(
                this.gameId,
                this.recordingStart,
                currentPhase,
                List.copyOf(this.messages.values()),
                this.coverage);

        // Capture also closes earlier phases to subsequent appends.
        // Previously returned histories and views retain their original cutoff.
        this.recordedThrough = currentPhase;
        return history;
    }

}