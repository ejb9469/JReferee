package ui.fx;

import game.record.GameHistory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** Read-only history with editable, independently saved annotations. */
public final class RecordedGameDocument implements GameDocument {

    private final String title;
    private final GameHistory history;
    private final AnnotationFile annotations;
    private final String id;

    public RecordedGameDocument(String title, GameHistory history, String context) {
        this.title = Objects.requireNonNull(title);
        this.history = Objects.requireNonNull(history);
        MoveNotes notes = new MoveNotes(history, context);
        annotations = new AnnotationFile(() -> notes);
        id = notes.gameId() + "/" + notes.fingerprint();
    }

    @Override public String id() { return id; }
    @Override public String title() { return title; }
    @Override public GameHistory history() { return history; }
    @Override public AnnotationFile annotationFile() { return annotations; }
    @Override public boolean dirty() { return annotations.dirty(); }
    @Override public Path file() { return annotations.path(); }
    @Override public SaveKind saveKind() { return SaveKind.ANNOTATIONS; }
    @Override public void save(Path path) throws IOException { annotations.save(path); }

}
