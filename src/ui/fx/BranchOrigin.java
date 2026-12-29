package ui.fx;

import game.GameMoment;
import game.record.GameHistory;

import java.util.Objects;

/** Identifies the source phase and the recorded prefix copied into an alternative. */
public record BranchOrigin(String documentId, String title, int turn, GameMoment moment, String fingerprint) {
    public BranchOrigin {
        Objects.requireNonNull(documentId);
        Objects.requireNonNull(title);
        Objects.requireNonNull(moment);
        Objects.requireNonNull(fingerprint);
        if (documentId.isBlank() || title.isBlank() || turn < 0 || !fingerprint.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("A branch needs a source game, phase and history fingerprint.");
    }

    public static BranchOrigin capture(GameDocument document, int turn) {
        GameHistory history = document.history();
        Objects.checkIndex(turn, history.positions().size());
        return new BranchOrigin(document.id(), document.title(), turn,
                history.positions().get(turn).moment(), fingerprint(history, turn));
    }

    public boolean matches(GameDocument document) {
        return documentId.equals(document.id()) && matches(document.history());
    }

    boolean matches(GameHistory history) {
        return turn < history.positions().size() && moment.equals(history.positions().get(turn).moment())
                && fingerprint.equals(fingerprint(history, turn));
    }

    private static String fingerprint(GameHistory history, int turn) {
        return new MoveNotes(new GameHistory(history.rulesetId(),
                history.positions().subList(0, turn + 1))).fingerprint();
    }
}
