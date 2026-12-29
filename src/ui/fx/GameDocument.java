package ui.fx;

import game.record.GameHistory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Map;

/** An open game and its persistence boundary, independent of JavaFX controls. */
public interface GameDocument {
    enum SaveKind { ANNOTATIONS, SANDBOX }

    String id();
    String title();
    GameHistory history();
    AnnotationFile annotationFile();
    boolean dirty();
    Path file();
    SaveKind saveKind();
    void save(Path path) throws IOException;
    Map<String, Object> projectState();

    default MoveNotes annotations() { return annotationFile().notes(); }
    default boolean annotationsDirty() { return annotationFile().dirty(); }

    default GameDocument phaseView(int turn) { return this; }

    default Optional<BranchOrigin> branchOrigin() { return Optional.empty(); }

    /** Absolute history index where this document's browsable phases begin. */
    default int firstTurn() { return branchOrigin().map(BranchOrigin::turn).orElse(0); }

    default boolean canBranch(int turn) { return false; }

    /** Creates an independent continuation; restoration failures leave this document unchanged. */
    default EditableGameDocument branch(String title, int turn) {
        throw new IllegalArgumentException("Only sandboxes can be branched. Duplicate this game as a sandbox first.");
    }
}
