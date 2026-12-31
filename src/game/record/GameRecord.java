package game.record;

import domain.Nation;
import game.BoardState;
import game.GameMoment;
import game.press.PressCoverage;
import game.press.PressHistory;
import game.press.PressMessage;
import game.press.PublicPress;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable, replayable record of one Diplomacy game.
 *
 * <p>The record preserves three independent histories:</p>
 * <ul>
 *     <li>the initial board;</li>
 *     <li>resolved phase records, in game-phase order;</li>
 *     <li>press messages, in authoritative append order.</li>
 * </ul>
 *
 * <p>Ruleset ID is persisted because adjudication behavior is part of a
 * game's "meaning". This is particularly important for JReferee-specific
 * choices such as convoy-kidnapping policy and convoy-paradox handling.
 * i.e. 2 games may be adjudicated differently, but only 1 is authoritative.</p>
 */
public record GameRecord(
        UUID id,
        String rulesetId,
        GameMoment initialMoment,
        BoardState initialBoard,
        List<ResolvedPhaseRecord> resolvedPhases,
        PressHistory pressHistory
) {

    public GameRecord {

        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(rulesetId, "rulesetId");

        if (rulesetId.isBlank())
            throw new IllegalArgumentException("rulesetId must not be blank");

        initialMoment = Objects.requireNonNull(initialMoment, "initialMoment").gameMoment();
        Objects.requireNonNull(initialBoard, "initialBoard");

        resolvedPhases = List.copyOf(Objects.requireNonNull(resolvedPhases, "resolvedPhases"));
        Objects.requireNonNull(pressHistory, "pressHistory");
        if (!id.equals(pressHistory.gameId()) || !initialMoment.equals(pressHistory.recordingStart()))
            throw new IllegalArgumentException("Press identity differs from the game record");

        verifyPhaseTimeline(
                initialMoment,
                initialBoard,
                resolvedPhases
        );

        if (!resolvedPhases.isEmpty()
                && pressHistory.capturedPhase().comparePhaseTo(resolvedPhases.getLast().gameMoment()) < 0)
            throw new IllegalArgumentException("Press capture precedes the recorded phases");

    }

    /** Accepts older records that carry messages without coverage metadata. */
    public GameRecord(
            UUID id,
            String rulesetId,
            GameMoment initialMoment,
            BoardState initialBoard,
            List<ResolvedPhaseRecord> resolvedPhases,
            List<PressMessage> pressMessages
    ) {
        this(id, rulesetId, initialMoment, initialBoard, resolvedPhases,
                legacyPress(id, initialMoment, resolvedPhases, pressMessages));
    }

    public List<PressMessage> pressMessages() {
        return this.pressHistory.messages();
    }

    /** Returns the archive's broadcast ledger. */
    public PublicPress publicPress() {
        return this.pressHistory.publicPress();
    }

    /**
     * Returns the final archived board, or the initial board when no phase has
     * yet been resolved.
     */
    public BoardState latestBoard() {
        if (resolvedPhases.isEmpty())
            return initialBoard;
        return resolvedPhases.getLast().boardAfter();
    }

    /**
     * Returns the most recently resolved game phase, or the initial phase when
     * no phase record has been added.
     */
    public GameMoment latestGameMoment() {
        if (resolvedPhases.isEmpty())
            return initialMoment;
        return resolvedPhases.getLast().gameMoment();
    }

    /**
     * Finds a resolved phase by its GameMoment (timestamp-free)
     */
    public Optional<ResolvedPhaseRecord> resolvedPhaseAt(GameMoment gameMoment) {

        Objects.requireNonNull(gameMoment, "gameMoment");

        for (ResolvedPhaseRecord phase : resolvedPhases)
            if (phase.gameMoment().samePhaseAs(gameMoment))
                return Optional.of(phase);

        return Optional.empty();

    }

    /**
     * Returns press recorded during one logical game phase, preserving
     * append order. i.e. NOT BY CLOCK
     */
    public List<PressMessage> pressAt(GameMoment gameMoment) {

        Objects.requireNonNull(gameMoment, "gameMoment");

        List<PressMessage> matching = new ArrayList<>();

        for (PressMessage message : pressMessages())
            if (message.moment().samePhaseAs(gameMoment))
                matching.add(message);

        return List.copyOf(matching);

    }

    /**
     * Returns press visible to one nation in append order.
     */
    public List<PressMessage> pressVisibleTo(Nation nation) {

        Objects.requireNonNull(nation, "nation");

        return this.pressHistory.viewFor(nation).messages();

    }

    private static void verifyPhaseTimeline(GameMoment initialMoment, BoardState initialBoard,
                                            List<ResolvedPhaseRecord> resolvedPhases) {

        BoardState expectedBoardBefore = initialBoard;
        GameMoment previousMoment = null;

        for (int i = 0; i < resolvedPhases.size(); i++) {

            ResolvedPhaseRecord phase = resolvedPhases.get(i);

            if (i == 0 && !phase.gameMoment().equals(initialMoment))
                throw new IllegalArgumentException("First resolved phase must match initialMoment");

            if ( previousMoment != null && (phase.gameMoment().compareTo(previousMoment) <= 0) )
                throw new IllegalArgumentException("Resolved phases must be in strictly increasing game order");

            if (!expectedBoardBefore.equals(phase.boardBefore()))
                throw new IllegalArgumentException(
                        "Phase boardBefore does not match the preceding "
                                + "boardAfter: "
                                + phase.gameMoment());

            previousMoment = phase.gameMoment();
            expectedBoardBefore = phase.boardAfter();

        }

    }

    private static PressHistory legacyPress(
            UUID id,
            GameMoment initialMoment,
            List<ResolvedPhaseRecord> phases,
            List<PressMessage> messages
    ) {
        GameMoment captured = Objects.requireNonNull(initialMoment, "initialMoment").gameMoment();
        Objects.requireNonNull(phases, "resolvedPhases");
        Objects.requireNonNull(messages, "pressMessages");
        Map<Nation, PressCoverage> coverage = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            coverage.put(nation, PressCoverage.UNAVAILABLE);

        for (ResolvedPhaseRecord phase : phases) {
            if (phase.gameMoment().compareTo(captured) > 0)
                captured = phase.gameMoment();
        }
        for (PressMessage message : messages) {
            if (message.phase().compareTo(captured) > 0)
                captured = message.phase();
            for (Nation nation : Nation.values()) {
                if (message.isVisibleTo(nation))
                    coverage.put(nation, PressCoverage.PARTIAL);
            }
        }

        // A bare message list cannot establish transcript completeness.
        return new PressHistory(id, initialMoment, captured, messages, coverage);
    }

}