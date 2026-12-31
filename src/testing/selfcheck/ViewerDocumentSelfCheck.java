package testing.selfcheck;

import domain.Nation;
import domain.Province;
import game.StandardGameFactory;
import io.json.JsonAccess;
import io.json.JsonReader;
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
            checkPress(root);
            checkPublicPress(root);
            checkRenaming(root);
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
        check(sandbox.canEdit(0) && !sandbox.canAdjudicate(0) && sandbox.canBranch(0)
                        && sandbox.canEdit(session.turn(sandbox)) && sandbox.canAdjudicate(session.turn(sandbox)),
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

    private static void checkPress(Path root) throws Exception {
        var sandbox = new SandboxDocument(Sandbox.createBlank("Press"));
        var history = sandbox.history();
        MoveNotes.Press incoming = new MoveNotes.Press(UUID.randomUUID(), 0, Nation.RUSSIA,
                List.of(Nation.FRANCE), "Would you agree to a DMZ?");
        MoveNotes.Press outgoing = new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                List.of(Nation.RUSSIA), "Yes, for this spring.");
        sandbox.annotations().putPress(incoming);
        sandbox.annotations().putPress(outgoing);
        check(sandbox.dirty() && sandbox.annotationsDirty()
                        && sandbox.annotations().protagonist() == null && sandbox.history().equals(history),
                "Press without a protagonist did not track unsaved annotations or changed the game history");
        sandbox.annotations().setProtagonist(Nation.FRANCE);
        Path file = root.resolve("press.sandbox.json");
        sandbox.save(file);
        check(!sandbox.dirty(), "Saving sandbox press did not establish its saved baseline");
        sandbox.annotations().setProtagonist(Nation.RUSSIA);
        check(sandbox.dirty() && sandbox.annotations().press(0).equals(List.of(incoming, outgoing)),
                "Changing perspective rewrote the exchange or was omitted from dirty tracking");
        sandbox.annotations().setProtagonist(Nation.FRANCE);
        check(!sandbox.dirty(), "Restoring the protagonist did not restore the saved baseline");
        MoveNotes.Press edited = new MoveNotes.Press(incoming.id(), 0, Nation.RUSSIA,
                List.of(Nation.FRANCE, Nation.ENGLAND), "A group proposal.");
        sandbox.annotations().putPress(edited);
        check(sandbox.annotations().press(0).equals(List.of(edited, outgoing))
                        && edited.recipients().equals(List.of(Nation.ENGLAND, Nation.FRANCE)),
                "Editing press reordered the exchange or failed to canonicalize recipient order");
        sandbox.annotations().putPress(incoming);
        check(!sandbox.dirty(), "Undoing a press edit did not restore its saved baseline");
        var before = sandbox.annotations().content();
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE, List.of(), "Message"));
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE, List.of(Nation.FRANCE), "Message"));
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                List.of(Nation.RUSSIA, Nation.RUSSIA), "Message"));
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE, List.of(Nation.RUSSIA), " \n "));
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                List.of(Nation.RUSSIA), "x".repeat(MoveNotes.MAX_TEXT + 1)));
        var longest = new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                List.of(Nation.RUSSIA), "x".repeat(MoveNotes.MAX_TEXT));
        sandbox.annotations().putPress(longest);
        check(sandbox.annotations().press(0).getLast().text().length() == MoveNotes.MAX_TEXT,
                "Press rejected a message at its documented length limit");
        sandbox.annotations().removePress(longest);
        rejects(() -> sandbox.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 1, Nation.FRANCE,
                List.of(Nation.RUSSIA), "Missing phase")));
        rejects(() -> sandbox.annotations().replace(new MoveNotes.Content(List.of(), List.of(), "", Map.of(),
                Nation.TURKEY, List.of(incoming, incoming))));
        check(sandbox.annotations().content().equals(before) && !sandbox.dirty(),
                "Invalid press partially replaced the saved content");
        sandbox.adjudicate();
        MoveNotes.Press autumn = new MoveNotes.Press(UUID.randomUUID(), 1, Nation.ITALY,
                List.of(Nation.FRANCE), "Autumn proposal.");
        sandbox.annotations().putPress(autumn);
        sandbox.click(Province.Par);
        sandbox.click(Province.Bur);
        check(sandbox.annotations().press(0).equals(List.of(incoming, outgoing))
                        && sandbox.annotations().press(1).equals(List.of(autumn))
                        && sandbox.annotations().protagonist() == Nation.FRANCE,
                "Adjudication or order editing lost phase-specific press or perspective");
        sandbox.save(file);
        var reopened = new SandboxDocument(Sandbox.read(file));
        check(reopened.annotations().content().equals(sandbox.annotations().content()) && !reopened.dirty(),
                "Sandbox round trip lost press, recipients or perspective");
        var branch = sandbox.branch("Opening alternative", 0);
        check(branch.annotations().press().equals(List.of(incoming, outgoing))
                        && branch.annotations().protagonist() == Nation.FRANCE,
                "Branch retained future press or lost the source phase's exchange");
        branch.annotations().removePress(incoming);
        branch.annotations().setProtagonist(null);
        check(sandbox.annotations().press().equals(List.of(incoming, outgoing, autumn))
                        && sandbox.annotations().protagonist() == Nation.FRANCE && !sandbox.dirty(),
                "Editing a branch's press modified the original game");
        branch.adjudicate();
        check(branch.annotations().press(0).equals(List.of(outgoing)) && branch.annotations().press(1).isEmpty(),
                "Advancing a branch resurrected source press or lost an earlier message");
        var duplicate = new SandboxDocument(Sandbox.duplicate("Press copy",
                sandbox.history(), sandbox.annotations().content()));
        check(duplicate.annotations().press().equals(sandbox.annotations().press())
                        && duplicate.annotations().protagonist() == Nation.FRANCE,
                "Duplicating a game dropped press or its viewing perspective");

        var recorded = new RecordedGameDocument("Recorded press", sandbox.history(), "catalog:press");
        recorded.annotations().replace(sandbox.annotations().content());
        Path sidecar = root.resolve("press.notes.json");
        recorded.save(sidecar);
        var loaded = new RecordedGameDocument("Recorded press", sandbox.history(), "catalog:press");
        loaded.annotationFile().load(sidecar, loaded.annotations().read(sidecar));
        check(loaded.annotations().content().equals(recorded.annotations().content()) && !loaded.dirty()
                        && loaded.history().equals(sandbox.history()),
                "Recorded-game sidecar did not round-trip press independently of its history");
        loaded.annotations().removePress(autumn);
        check(loaded.dirty() && loaded.annotations().press(1).isEmpty(),
                "Deleting a message did not update its phase or dirty baseline");
        rejects(() -> loaded.annotations().removePress(autumn));
        var json = new JsonAccess((path, message) -> new IllegalArgumentException(path + ": " + message));
        Map<String, Object> state = json.object(JsonReader.read(Files.readString(sidecar)), "$");
        var entries = json.array(state.get("press"), "press");
        entries.add(entries.getFirst());
        Path invalid = root.resolve("invalid-press.notes.json");
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> loaded.annotations().read(invalid));
        entries.removeLast();
        json.object(entries.getFirst(), "press").put("turn", 90);
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> loaded.annotations().read(invalid));
        state = json.object(JsonReader.read(Files.readString(sidecar)), "$");
        state.remove("protagonist");
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> loaded.annotations().read(invalid));
        state.put("protagonist", "UNKNOWN");
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> loaded.annotations().read(invalid));
        check(loaded.annotations().press().equals(List.of(incoming, outgoing)),
                "Reading invalid press changed the live ledger");
        for (int version = 1; version <= 4; version++) {
            state = json.object(JsonReader.read(Files.readString(sidecar)), "$");
            state.put("schema", "jreferee-move-notes-v" + version);
            state.remove("protagonist");
            state.remove("press");
            Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
            var legacy = loaded.annotations().read(invalid);
            check(legacy.protagonist() == null && legacy.press().isEmpty(),
                    "Legacy annotation files did not open with an empty press ledger");
        }
        state.put("gameId", "catalog:another-game");
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> loaded.annotations().read(invalid));
        rejects(() -> loaded.save(invalid));
    }

    private static void checkPublicPress(Path root) throws Exception {
        var sandbox = new SandboxDocument(Sandbox.createBlank("Public press"));
        var notes = sandbox.annotations();
        var privateGroup = new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                Arrays.stream(Nation.values()).filter(nation -> nation != Nation.FRANCE).toList(), "Private group.");
        var broadcast = MoveNotes.Press.broadcast(UUID.randomUUID(), 0, Nation.RUSSIA, "A public proposal.");
        notes.putPress(privateGroup);
        notes.putPress(broadcast);
        var snapshot = notes.publicPress();
        var phase = sandbox.history().positions().getFirst().moment();
        check(snapshot.at(phase).size() == 1 && snapshot.messages().getFirst().id().equals(broadcast.id())
                        && snapshot.messages().getFirst().audience() instanceof game.press.PressAudience.Broadcast,
                "A private all-power exchange leaked into PublicPress or a broadcast lost its audience");
        for (Nation nation : Nation.values())
            check(notes.press(0, nation).contains(broadcast), "Broadcast is invisible to " + nation);
        var game = StandardGameFactory.create1901();
        var board = game.snapshot();
        game.recordPress(notes.pressMessage(broadcast));
        check(game.snapshot().equals(board) && game.pressHistory().size() == 1,
                "Recording an untimed broadcast changed game state");
        var annotation = new MoveNotes.PressAnnotation(UUID.randomUUID(), 2, 8, "public", "A promise",
                MoveNotes.PressColor.BLUE);
        broadcast = broadcast.withAnnotations(List.of(annotation));
        notes.putPress(broadcast);
        var revised = broadcast.revised(Nation.ENGLAND, broadcast.recipients(), "A public proposal. Agreed.");
        check(revised.broadcast() && revised.annotations().equals(List.of(annotation)),
                "Editing public press dropped the audience or unchanged annotations");
        notes.putPress(revised);
        check(snapshot.messages().getFirst().body().equals("A public proposal.")
                        && snapshot.messages().getFirst().sender() == Nation.RUSSIA,
                "Editing viewer press mutated an existing PublicPress snapshot");
        Path sidecar = root.resolve("public.notes.json");
        sandbox.annotationFile().save(sidecar);
        check(notes.read(sidecar).equals(notes.content()), "Public sidecar round trip changed press or annotations");
        String saved = Files.readString(sidecar);
        check(saved.contains("jreferee-move-notes-v7"), "Broadcast save omitted the audience-aware schema");
        var json = new JsonAccess((path, message) -> new IllegalArgumentException(path + ": " + message));
        var state = json.object(JsonReader.read(saved), "$");
        var rows = json.array(state.get("press"), "press");
        check(Boolean.FALSE.equals(json.object(rows.getFirst(), "press").get("broadcast")),
                "Saving a broadcast changed an adjacent private message's audience");
        Path invalid = root.resolve("bad-public.notes.json");
        json.object(rows.getLast(), "press").remove("broadcast");
        Files.writeString(invalid, io.training.SelfPlayFiles.json(state));
        rejects(() -> notes.read(invalid));
        rejects(() -> new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE, List.of(Nation.RUSSIA),
                "Missing broadcast recipients", List.of(), true));
        notes.removePress(revised);
        check(notes.publicPress().messages().isEmpty() && notes.press().equals(List.of(privateGroup)),
                "Deleting a broadcast removed private press or retained stale public messages");
        notes.putPress(revised);
        sandbox.adjudicate();
        var autumn = MoveNotes.Press.broadcast(UUID.randomUUID(), 1, Nation.TURKEY, "Autumn broadcast.");
        sandbox.annotations().putPress(autumn);
        check(sandbox.annotations().publicPress().at(phase).size() == 1
                        && sandbox.annotations().publicPress().at(sandbox.position().moment()).size() == 1,
                "Adjudication merged public press from different phases");
        var branch = sandbox.branch("Public branch", 0);
        check(branch.annotations().publicPress().messages().size() == 1
                        && branch.annotations().press(0).contains(revised),
                "A branch lost source public annotations or retained future broadcasts");
        branch.annotations().removePress(revised);
        check(sandbox.annotations().publicPress().messages().size() == 2,
                "Deleting branch press mutated its source");
        Path file = root.resolve("public.sandbox.json");
        sandbox.save(file);
        var reopened = new SandboxDocument(Sandbox.read(file));
        check(reopened.annotations().content().equals(sandbox.annotations().content()) && !reopened.dirty(),
                "Sandbox round trip lost public press or changed the clean baseline");
        var legacyNotes = reopened.annotations();
        var legacy = new MoveNotes.Press(privateGroup.id(), 0, Nation.FRANCE, privateGroup.recipients(),
                privateGroup.text(), List.of(new MoveNotes.PressAnnotation(UUID.randomUUID(), 0, 7,
                "Private", "Legacy note")));
        legacyNotes.replace(new MoveNotes.Content(List.of(), List.of(), "", Map.of(), null, List.of(legacy)));
        Path old = root.resolve("legacy-private.notes.json");
        legacyNotes.write(old);
        check(Files.readString(old).contains("jreferee-move-notes-v6")
                        && legacyNotes.read(old).press().equals(List.of(legacy))
                        && legacyNotes.publicPress().messages().isEmpty(),
                "Legacy annotated private messages acquired a public audience");
        var first = sandbox.history().positions().getFirst();
        var skipped = new game.record.GameHistory.Position(null, "CURRENT",
                new game.GameMoment(1903, domain.GamePhase.FALL_MOVEMENT), first.board(),
                List.of(), List.of(), Map.of(), true, true, false);
        var sparse = new MoveNotes(new game.record.GameHistory(null, List.of(first, skipped)));
        var later = MoveNotes.Press.broadcast(UUID.randomUUID(), 1, Nation.AUSTRIA, "Later phase.");
        sparse.putPress(later);
        check(sparse.publicPress().at(skipped.moment()).getFirst().id().equals(later.id())
                        && sparse.publicPress().at(first.moment()).isEmpty(),
                "Public press inferred the wrong phase from a skipped viewer turn");
    }

    private static void checkRenaming(Path root) throws Exception {
        EditableGameDocument sandbox = new SandboxDocument(Sandbox.createBlank("Original name"));
        Path file = root.resolve("rename.sandbox.json");
        Path notes = root.resolve("rename.notes.json");
        sandbox.annotations().setProtagonist(Nation.FRANCE);
        sandbox.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 0, Nation.RUSSIA,
                List.of(Nation.FRANCE), "Keep this exchange."));
        sandbox.annotationFile().save(notes);
        sandbox.save(file);
        String saved = Files.readString(file);
        String id = sandbox.id();
        var history = sandbox.history();
        var content = sandbox.annotations().content();
        var session = new ViewerSession();
        session.open(sandbox);
        session.select(sandbox, 0);
        EditableGameDocument branch = sandbox.branch("Alternative", 0);
        session.open(branch);
        Path branchFile = root.resolve("rename-branch.sandbox.json");
        branch.save(branchFile);
        var origin = branch.branchOrigin();
        sandbox.rename("  New name  ");
        check(sandbox.title().equals("New name") && sandbox.id().equals(id)
                        && sandbox.history().equals(history) && sandbox.annotations().content().equals(content)
                        && sandbox.file().equals(file) && sandbox.annotationFile().path().equals(notes),
                "Renaming changed sandbox identity, content or file associations");
        check(sandbox.dirty() && !sandbox.annotationsDirty() && !sandbox.annotationFile().dirty()
                        && session.dirtyDocuments().equals(List.of(sandbox)),
                "A title-only edit did not use the sandbox's own save boundary");
        check(session.selected().orElseThrow() == sandbox && session.turn(sandbox) == 0
                        && session.branchSource(branch).orElseThrow() == sandbox
                        && session.branchesFrom(sandbox, 0).equals(List.of(branch)) && !branch.dirty()
                        && branch.branchOrigin().equals(origin) && Files.readString(file).equals(saved),
                "Renaming changed navigation, source links, another document or a source file");
        sandbox.annotationFile().save(notes);
        check(sandbox.dirty(), "Saving annotations incorrectly cleared an unsaved sandbox name");
        rejects(() -> sandbox.rename(" \t "));
        rejects(() -> sandbox.rename("x".repeat(201)));
        check(sandbox.title().equals("New name"), "An invalid rename changed the title");
        rejects(() -> sandbox.save(root.resolve("missing/name.sandbox.json")));
        check(sandbox.dirty() && sandbox.file().equals(file) && Files.readString(file).equals(saved),
                "A failed rename save changed the baseline or original file");
        sandbox.rename("Original name");
        check(!sandbox.dirty(), "Reverting a sandbox name did not restore the save baseline");
        sandbox.rename(" Original name ");
        check(!sandbox.dirty(), "An unchanged normalized title made the sandbox dirty");
        sandbox.rename("x".repeat(200));
        check(sandbox.title().length() == 200 && sandbox.dirty(), "A 200-character sandbox name was rejected");
        sandbox.rename("Saved new name");
        sandbox.save(file);
        var reopened = new SandboxDocument(Sandbox.read(file));
        check(reopened.title().equals("Saved new name") && reopened.id().equals(id) && !reopened.dirty()
                        && reopened.annotations().content().equals(content),
                "Sandbox rename did not survive saving and reopening");
        check(session.open(reopened) == sandbox && session.documents().size() == 2,
                "Reopening a renamed sandbox duplicated its identity");
        session.close(sandbox);
        check(session.branchSource(branch).isEmpty(), "Closed source remained linked after rename");
        session.open(reopened);
        check(session.branchSource(branch).orElseThrow() == reopened,
                "Renamed source failed to restore an existing branch link");
        branch.rename("Renamed alternative");
        check(branch.branchOrigin().equals(origin) && branch.dirty() && !reopened.dirty(),
                "Renaming a branch changed its source or origin metadata");
        branch.save(branchFile);
        check(Sandbox.read(branchFile).title().equals("Renamed alternative"),
                "Branch's renamed title did not persist");
        var copy = new SandboxDocument(Sandbox.duplicate("Copy", history, content));
        copy.save(root.resolve("rename-copy.sandbox.json"));
        copy.rename("Renamed copy");
        check(!copy.editable() && copy.title().equals("Renamed copy") && copy.dirty(),
                "A duplicated sandbox required an editable phase to be renamed");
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
