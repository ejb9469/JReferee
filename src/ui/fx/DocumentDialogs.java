package ui.fx;

import javafx.scene.control.*;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** JavaFX file selection and a single save/discard/cancel flow for documents. */
public final class DocumentDialogs {
    private final Supplier<Window> owner;
    private final Runnable pause;
    private final BiConsumer<String, Throwable> failure;
    private final Consumer<GameDocument> changed;
    private final Consumer<String> status;

    public DocumentDialogs(Supplier<Window> owner, Runnable pause, BiConsumer<String, Throwable> failure,
                           Consumer<GameDocument> changed, Consumer<String> status) {
        this.owner = Objects.requireNonNull(owner);
        this.pause = Objects.requireNonNull(pause);
        this.failure = Objects.requireNonNull(failure);
        this.changed = Objects.requireNonNull(changed);
        this.status = Objects.requireNonNull(status);
    }

    public boolean save(GameDocument document) {
        return save(document, false);
    }

    public boolean saveAnnotations(GameDocument document) {
        return save(document, true);
    }

    private boolean save(GameDocument document, boolean annotationsOnly) {
        pause.run();
        boolean sandbox = !annotationsOnly && document.saveKind() == GameDocument.SaveKind.SANDBOX;
        String title = sandbox ? "Save sandbox with annotations and notes" : "Save annotations for " + document.title();
        Path existing = annotationsOnly ? document.annotationFile().path() : document.file();
        FileChooser chooser = chooser(title, sandbox);
        chooser.setInitialFileName(existing == null ? sandbox ? "sandbox.sandbox.json"
                : document.annotations().fileName(document.title()) : existing.getFileName().toString());
        if (existing != null && Files.isDirectory(existing.getParent()))
            chooser.setInitialDirectory(existing.getParent().toFile());
        File file = chooser.showSaveDialog(owner.get());
        if (file == null)
            return false;
        String extension = sandbox ? ".sandbox.json" : ".notes.json";
        Path path = file.toPath().toAbsolutePath();
        if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension)) {
            path = path.resolveSibling(path.getFileName() + extension);
            if (Files.exists(path) && confirm(sandbox ? "Replace sandbox file?" : "Replace annotation file?",
                    path.toString(), ButtonType.YES, ButtonType.NO) != ButtonType.YES)
                return false;
        }
        try {
            if (annotationsOnly)
                document.annotationFile().save(path);
            else
                document.save(path);
            changed.accept(document);
            status.accept((sandbox ? "Saved sandbox with all annotations and notes: " : "Saved annotations: ") + path);
            return true;
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept(sandbox ? "Unable to save sandbox" : "Unable to save annotations", exception);
            return false;
        }
    }

    public boolean loadAnnotations(GameDocument document) {
        pause.run();
        File file = chooser("Load annotations for " + document.title(), false).showOpenDialog(owner.get());
        if (file == null)
            return false;
        try {
            MoveNotes.Content content = document.annotations().read(file.toPath());
            if (document.annotationsDirty() && confirm("Replace unsaved annotations?",
                    "Loading will replace this game's move annotations, game notes, phase notes, press and protagonist.",
                    ButtonType.YES, ButtonType.CANCEL) != ButtonType.YES)
                return false;
            document.annotationFile().load(file.toPath(), content);
            changed.accept(document);
            return true;
        } catch (IOException | IllegalArgumentException exception) {
            failure.accept("Unable to load annotations", exception);
            return false;
        }
    }

    public boolean confirmClose(Collection<GameDocument> documents, boolean exiting) {
        pause.run();
        List<GameDocument> unsaved = documents.stream().distinct().filter(GameDocument::dirty)
                .sorted(Comparator.comparing(document -> document.saveKind() != GameDocument.SaveKind.SANDBOX))
                .toList();
        if (unsaved.isEmpty())
            return true;
        long sandboxes = unsaved.stream().filter(document ->
                document.saveKind() == GameDocument.SaveKind.SANDBOX).count();
        long annotations = unsaved.size() - sandboxes;
        ButtonType save = new ButtonType(exiting ? "Save all" : sandboxes > 0 ? "Save sandbox" : "Save annotations",
                ButtonBar.ButtonData.YES);
        ButtonType discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        List<String> changes = new ArrayList<>();
        if (sandboxes > 0)
            changes.add(sandboxes + " sandbox(es) have unsaved names, phases, orders, annotations or press.");
        if (annotations > 0)
            changes.add(annotations + " game(s) have unsaved annotations, notes or press.");
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                (exiting ? "Save changes before exiting?\n\n" : unsaved.getFirst().title() + "\n\n")
                        + String.join("\n", changes), save, discard, ButtonType.CANCEL);
        alert.initOwner(owner.get());
        alert.setTitle(exiting ? "Exit viewer" : "Close game");
        alert.setHeaderText(exiting ? "Unsaved changes"
                : sandboxes > 0 ? "Close unsaved sandbox?" : "Close game with unsaved annotations?");
        ButtonType answer = alert.showAndWait().orElse(ButtonType.CANCEL);
        if (answer == discard)
            return true;
        if (answer != save)
            return false;
        for (GameDocument document : unsaved)
            if (!save(document))
                return false;
        return true;
    }

    private ButtonType confirm(String title, String text, ButtonType... buttons) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, text, buttons);
        alert.initOwner(owner.get());
        alert.setHeaderText(title);
        return alert.showAndWait().orElse(ButtonType.CANCEL);
    }

    private static FileChooser chooser(String title, boolean sandbox) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                sandbox ? "Editable JReferee sandbox" : "JReferee annotations and notes",
                sandbox ? "*.sandbox.json" : "*.notes.json"));
        return chooser;
    }
}
