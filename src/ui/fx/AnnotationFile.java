package ui.fx;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Map;
import java.util.function.Supplier;

/** Tracks a separate annotation file; sandbox saves retain their own baseline. */
public final class AnnotationFile {
    private final Supplier<MoveNotes> notes;
    static final class SaveBoundary {
        private String saved;
        private Path path;
        SaveBoundary(String saved) { this.saved = saved; }
    }
    private final SaveBoundary boundary;

    public AnnotationFile(Supplier<MoveNotes> notes) {
        this(notes, new SaveBoundary(notes.get().contentKey()));
    }

    AnnotationFile(Supplier<MoveNotes> notes, SaveBoundary boundary) {
        this.notes = Objects.requireNonNull(notes);
        this.boundary = Objects.requireNonNull(boundary);
    }

    SaveBoundary saveBoundary() { return boundary; }
    public MoveNotes notes() { return Objects.requireNonNull(notes.get()); }
    public Path path() { return boundary.path; }
    public boolean dirty() { return !notes().contentKey().equals(boundary.saved); }

    Map<String, Object> projectState() {
        return io.training.SelfPlayFiles.object("path", boundary.path == null ? null : boundary.path.toString(),
                "saved", boundary.saved, "notes", notes().encode());
    }

    void restoreProject(Object value) {
        var state = ViewerProject.JSON.object(value, "annotationFile");
        notes().replace(notes().decode(state.get("notes")));
        boundary.path = ViewerProject.path(state.get("path"));
        boundary.saved = ViewerProject.JSON.string(state.get("saved"), "annotationFile.saved");
        ViewerProject.JSON.object(io.json.JsonReader.read(boundary.saved), "annotationFile.saved");
    }

    public void load(Path path, MoveNotes.Content content) {
        notes().replace(content);
        remember(path);
    }

    public void save(Path path) throws IOException {
        notes().write(path);
        remember(path);
    }

    private void remember(Path path) {
        boundary.path = path.toAbsolutePath().normalize();
        boundary.saved = notes().contentKey();
    }
}
