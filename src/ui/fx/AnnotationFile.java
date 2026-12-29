package ui.fx;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Map;
import java.util.function.Supplier;

/** Tracks a separate annotation file; sandbox saves retain their own baseline. */
public final class AnnotationFile {
    private final Supplier<MoveNotes> notes;
    private String saved;
    private Path path;

    public AnnotationFile(Supplier<MoveNotes> notes) {
        this.notes = Objects.requireNonNull(notes);
        saved = notes().contentKey();
    }

    public MoveNotes notes() { return Objects.requireNonNull(notes.get()); }
    public Path path() { return path; }
    public boolean dirty() { return !notes().contentKey().equals(saved); }

    Map<String, Object> projectState() {
        return io.training.SelfPlayFiles.object("path", path == null ? null : path.toString(),
                "saved", saved, "notes", notes().encode());
    }

    void restoreProject(Object value) {
        var state = ViewerProject.JSON.object(value, "annotationFile");
        notes().replace(notes().decode(state.get("notes")));
        path = ViewerProject.path(state.get("path"));
        saved = ViewerProject.JSON.string(state.get("saved"), "annotationFile.saved");
        ViewerProject.JSON.object(io.json.JsonReader.read(saved), "annotationFile.saved");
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
        this.path = path.toAbsolutePath().normalize();
        saved = notes().contentKey();
    }
}
