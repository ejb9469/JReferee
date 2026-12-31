package game.press;

import domain.Nation;
import game.GameMoment;

import java.util.*;


/** Recorded messages and per-power coverage for one game. */
public record PressHistory(
        UUID gameId,
        GameMoment recordingStart,
        GameMoment capturedPhase,
        List<PressMessage> messages,
        Map<Nation, PressCoverage> coverage
) implements PressTranscript {

    public PressHistory {
        Objects.requireNonNull(gameId, "gameId");
        // Interval bounds identify phases; message moments retain their own timestamps.
        recordingStart = Objects.requireNonNull(recordingStart, "recordingStart").gameMoment();
        capturedPhase = Objects.requireNonNull(capturedPhase, "capturedPhase").gameMoment();

        if (capturedPhase.compareTo(recordingStart) < 0)
            throw new IllegalArgumentException("Capture precedes the recording interval");

        // The list fixes the within-phase cutoff and preserves source append order.
        messages = List.copyOf(Objects.requireNonNull(messages, "messages"));

        Map<Nation, PressCoverage> copiedCoverage = new EnumMap<>(Nation.class);
        copiedCoverage.putAll(Map.copyOf(Objects.requireNonNull(coverage, "coverage")));
        if (!copiedCoverage.keySet().equals(EnumSet.allOf(Nation.class)))
            throw new IllegalArgumentException("Press coverage is required for every nation");

        coverage = Collections.unmodifiableMap(copiedCoverage);

        Set<UUID> ids = new HashSet<>();
        for (PressMessage message : messages) {
            if (!ids.add(message.id()))
                throw new IllegalArgumentException("Duplicate press message ID: " + message.id());

            if (message.phase().compareTo(recordingStart) < 0
                    || message.phase().compareTo(capturedPhase) > 0)
                throw new IllegalArgumentException("Message is outside the recording interval");

            for (Nation nation : Nation.values()) {
                if (message.isVisibleTo(nation) && coverage.get(nation) == PressCoverage.UNAVAILABLE)
                    throw new IllegalArgumentException(
                            "Visible messages contradict unavailable coverage for " + nation);
            }
        }

        // Imported append order may disagree with timestamps or phase order.
        // Importers must retain any uncertainty about chronology in their source metadata.
    }


    /** Captures all recorded broadcasts through this history's cutoff. */
    public PublicPress publicPress() {
        return ( new PublicPress(this) );
    }

    /** Captures the messages available to one power. */
    public PressView viewFor(Nation nation) {
        // The session authorizes this perspective before handing the view to a caller.
        return ( new PressView(this, Objects.requireNonNull(nation, "nation")) );
    }

}