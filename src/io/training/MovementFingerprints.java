package io.training;

import domain.Constants;

import domain.GamePhase;
import game.*;
import io.catalog.SourceFingerprints;

import java.util.ArrayList;
import java.util.List;

/** Source-independent identities for ordered Classic movement boards. */
public final class MovementFingerprints {

    private MovementFingerprints() { }

    public record Fingerprint(int frames, String trajectory, List<String> prefixes) {

        public Fingerprint {
            prefixes = List.copyOf(prefixes);
        }

        public String prefix() {
            return this.prefixes.size() < 4 ? null : this.prefixes.get(3);
        }

    }

    public static Fingerprint fingerprint(List<GameState_Movement> states) {
        require(!states.isEmpty(), "No movement snapshots");
        require(boardKey(states.getFirst().board()).equals(boardKey(StandardGameFactory.create1901().board())),
                "Fingerprint history does not start from standard Classic");
        List<String> hashes = new ArrayList<>();
        for (int turn = 0; turn < states.size(); turn++) {
            GameState_Movement state = states.get(turn);
            GamePhase phase = turn % 2 == 0 ? GamePhase.SPRING_MOVEMENT : GamePhase.FALL_MOVEMENT;
            require(state.moment().equals(new GameMoment(Constants.STARTING_YEAR + turn / 2, phase)),
                    "Fingerprint history has a missing or repeated movement snapshot");
            hashes.add(SourceFingerprints.sha256Hex("jreferee-movement-board-v1\n"
                    + state.moment().year() + "\n" + phase.name() + "\n" + boardKey(state.board())));
        }
        String trajectory = SourceFingerprints.sha256Hex(
                "jreferee-movement-trajectory-v1\n" + String.join("\n", hashes));
        List<String> prefixes = new ArrayList<>();
        for (int frames = 1; frames <= Math.min(4, hashes.size()); frames++)
            prefixes.add(SourceFingerprints.sha256Hex(
                    "jreferee-movement-prefix-" + frames + "-v1\n"
                            + String.join("\n", hashes.subList(0, frames))));
        return new Fingerprint(hashes.size(), trajectory, prefixes);
    }

    public static String split(String source, String key) {
        require(List.of("DIPLOBN", "WEBDIPLOMACY").contains(source)
                && key != null && key.matches("[1-9][0-9]*"), "Invalid source identity");
        String hash = SourceFingerprints.sha256Hex("7\n" + source + "\n" + key);
        long bucket = Long.remainderUnsigned(Long.parseUnsignedLong(hash.substring(0, 16), 16), 100);
        return bucket < 80 ? "TRAIN" : bucket < 90 ? "VALIDATION" : "TEST";
    }

    private static String boardKey(BoardState board) {
        List<String> units = board.locations().entrySet().stream().map(entry ->
                "U\t" + entry.getKey().owner().name() + "\t" + entry.getKey().unitType().name()
                        + "\t" + entry.getValue().name()).sorted().toList();
        List<String> centers = board.owners().entrySet().stream().map(entry ->
                "C\t" + entry.getKey().name() + "\t" + entry.getValue().name()).sorted().toList();
        return String.join("\n", units) + "\n" + String.join("\n", centers);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new IllegalArgumentException(message);
    }
}