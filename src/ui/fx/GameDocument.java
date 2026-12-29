package ui.fx;

import game.record.GameHistory;

import java.io.IOException;
import java.nio.file.Path;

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

    default MoveNotes annotations() { return annotationFile().notes(); }
    default boolean annotationsDirty() { return annotationFile().dirty(); }

}
