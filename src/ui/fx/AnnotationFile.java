package ui.fx;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;

/** Tracks a separate annotation file; sandbox saves retain their own baseline. */
public final class AnnotationFile {

    private final Supplier<MoveNotes> notes;
    private MoveNotes.Content saved;
    private Path path;

    public AnnotationFile(Supplier<MoveNotes> notes) {
        this.notes = Objects.requireNonNull(notes);
        saved = notes().content();
    }

    public MoveNotes notes() { return Objects.requireNonNull(notes.get()); }
    public Path path() { return path; }
    public boolean dirty() { return !notes().content().equals(saved); }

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
        saved = notes().content();
    }

}
