package testing.selfcheck;

import domain.Province;
import ui.fx.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Document identity, navigation, and save-boundary checks without JavaFX startup. */
public final class ViewerDocumentSelfCheck {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("viewer-documents-");
        try {
            checkDocuments(root);
            System.out.println("ViewerDocumentSelfCheck passed: " + assertions + " assertions.");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(file);
            }
        }
    }

    private static void checkDocuments(Path root) throws Exception {
        Sandbox engine = Sandbox.createBlank("Sandbox");
        var sandbox = new SandboxDocument(engine);
        var session = new ViewerSession();
        check(session.open(sandbox) == sandbox && session.dirtyDocuments().isEmpty(),
                "Opening a blank sandbox should retain the document and its clean baseline");
        session.select(sandbox, 0);
        check(sandbox.canEdit(0) && sandbox.canBranch(0), "Initial phase must be editable and branchable");
        sandbox.click(Province.Par);
        sandbox.click(Province.Bur);
        String move = MoveNotes.key(sandbox.orderAt(Province.Par));
        sandbox.annotations().setGameNote("Sandbox note");
        sandbox.annotations().setPhaseNote(0, "Opening");
        sandbox.annotations().setSymbol(0, List.of(move), MoveNotes.Symbol.BOOK);
        check(session.dirtyDocuments().equals(List.of(sandbox)), "Sandbox edits must belong to one save unit");

        Path sidecar = root.resolve("sandbox.notes.json");
        sandbox.annotationFile().save(sidecar);
        check(sandbox.dirty() && sandbox.annotationsDirty() && !sandbox.annotationFile().dirty(),
                "Exporting annotations must leave the sandbox unsaved");
        Path savedSandbox = root.resolve("game.sandbox.json");
        GameDocument document = sandbox;
        document.save(savedSandbox);
        check(!document.dirty() && !document.annotationsDirty(), "Sandbox save did not establish a baseline");
        var reopened = new SandboxDocument(Sandbox.read(savedSandbox));
        check(reopened.history().equals(sandbox.history())
                        && reopened.annotations().content().equals(sandbox.annotations().content()),
                "Document save changed the sandbox format or omitted annotations");
        sandbox.annotations().setGameNote("Unsaved live edit");
        check(session.open(reopened) == sandbox && session.documents().size() == 1
                        && sandbox.annotations().gameNote().equals("Unsaved live edit"),
                "Reopening a sandbox replaced its live edits");
        sandbox.annotations().setGameNote("Sandbox note");
        check(!sandbox.dirty(), "Reverting notes to the sandbox baseline must be clean");

        var history = sandbox.history();
        var first = new RecordedGameDocument("Same title", history, "catalog:first");
        var second = new RecordedGameDocument("Same title", history, "catalog:second");
        session.open(first);
        session.open(second);
        first.annotations().setGameNote("First game's note");
        check(second.annotations().gameNote().isEmpty() && second.history() == history && !second.dirty(),
                "Annotations leaked between identical histories from different games");
        check(session.open(new RecordedGameDocument("Renamed", history, "catalog:first")) == first,
                "Reopening a recorded game discarded its annotation state");
        check(session.findSource("catalog:first").orElseThrow() == first, "Source lookup lost the existing document");
        Path notes = root.resolve("first.notes.json");
        GameDocument recorded = first;
        recorded.save(notes);
        check(!recorded.dirty() && recorded.file().equals(notes) && recorded.history() == history,
                "Recorded document save must only persist annotations");
        second.annotations().setGameNote("Second game's note");
        rejects(() -> second.save(notes));
        check(second.dirty() && second.file() == null, "Failed save changed the recorded document baseline");
        var firstReloaded = new RecordedGameDocument("Same title", history, "catalog:first");
        firstReloaded.annotationFile().load(notes, firstReloaded.annotations().read(notes));
        check(!firstReloaded.dirty() && firstReloaded.annotations().gameNote().equals("First game's note"),
                "Loaded recorded annotations must establish their saved baseline");
        first.annotations().setGameNote("Different");
        first.annotations().setGameNote("First game's note");
        check(!first.dirty(), "Reverted recorded annotations remained dirty");

        var originalNotes = sandbox.annotations().content();
        sandbox.annotations().setGameNote("Sidecar revision");
        sandbox.annotationFile().save(sidecar);
        sandbox.annotations().replace(originalNotes);
        sandbox.annotationFile().load(sidecar, sandbox.annotations().read(sidecar));
        check(sandbox.dirty() && sandbox.annotationsDirty(), "Loading a sidecar incorrectly saved the sandbox");
        sandbox.save(savedSandbox);
        var previousNotes = sandbox.annotations();
        sandbox.adjudicate();
        sandbox.adjudicate();
        session.select(sandbox, sandbox.history().positions().size() - 1);
        var currentNotes = sandbox.annotations();
        check(currentNotes != previousNotes && currentNotes == engine.annotations(),
                "Annotation file lost the current sandbox notes");
        check(!sandbox.canEdit(0) && sandbox.canBranch(0) && sandbox.canEdit(session.turn(sandbox)),
                "Editing capabilities ignored the selected phase");
        session.select(first, 0);
        check(session.turn(sandbox) == 2 && session.selected().orElseThrow() == first,
                "Changing games lost the sandbox's selected phase");
        EditableGameDocument alternative = sandbox.branch("Alternative", 0);
        check(session.turn(sandbox) == 2 && alternative.history().positions().size() == 1
                        && sandbox.annotationFile().notes() == engine.annotations(),
                "Branching changed the source navigation or left stale annotations");
        alternative.annotations().setGameNote("After branch");
        Path branchNotes = root.resolve("branch.notes.json");
        alternative.annotationFile().save(branchNotes);
        var sandboxNotes = new MoveNotes(alternative.history(), alternative.id());
        check(sandboxNotes.read(branchNotes).gameNote().equals("After branch") && alternative.dirty(),
                "Post-branch annotation export used stale notes or cleared the sandbox baseline");
        rejects(() -> session.select(sandbox, 5));
        check(session.selected().orElseThrow() == first, "Invalid navigation changed the active document");
        rejects(() -> session.select(reopened, 0));
        session.close(second);
        check(!session.documents().contains(second) && session.selected().orElseThrow() == first,
                "Closing another document changed the active game");
        session.close(first);
        check(session.selected().isEmpty() && session.documents().equals(List.of(sandbox)),
                "Closing the active document retained a stale selection");
        check(session.open(second) == second, "Closed identity could not be reopened");
        var copy = new SandboxDocument(Sandbox.duplicate("Copy", first.history(), first.annotations().content()));
        check(copy.dirty() && !copy.editable() && copy.canBranch(0),
                "Duplicated games must require saving and support an explicit editable branch");
        var continuation = copy.branch("Copy's continuation", 0);
        continuation.annotations().setGameNote("Copy's note");
        check(first.annotations().gameNote().equals("First game's note"),
                "Editing a duplicate changed the source annotations");
        rejects(() -> copy.save(savedSandbox));
        check(copy.dirty() && copy.file() == null, "Failed sandbox save changed its baseline");
    }

    private static void check(boolean value, String message) {
        assertions++;
        if (!value)
            throw new AssertionError(message);
    }

    private static void rejects(Checked action) throws Exception {
        try {
            action.run();
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException expected) {
            assertions++;
            return;
        }
        throw new AssertionError("Expected the operation to be rejected");
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
