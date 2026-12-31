package testing.selfcheck;

import domain.Nation;
import domain.Province;
import io.json.JsonAccess;
import io.json.JsonReader;
import ui.fx.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.json;
import static io.training.SelfPlayFiles.object;

/** Project round trips preserve independent documents, edits, branches and source-save baselines. */
public final class ViewerProjectSelfCheck {
    private static int assertions;
    private static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("viewer-project-");
        try {
            roundTrip(root);
            branchRanges(root);
            renamedSandboxes(root);
            phaseDrafts(root);
            System.out.println("ViewerProjectSelfCheck passed: " + assertions + " assertions.");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(file);
            }
        }
    }

    private static void roundTrip(Path root) throws Exception {
        var sandbox = new SandboxDocument(Sandbox.createBlank("Original"));
        Path source = root.resolve("original.sandbox.json");
        sandbox.save(source);
        String sourceBefore = Files.readString(source);
        sandbox.click(Province.Par);
        sandbox.click(Province.Bur);
        sandbox.annotations().setGameNote("Unsaved source notes");
        sandbox.annotations().setPhaseNote(0, "Opening plan");
        String order = MoveNotes.key(sandbox.orderAt(Province.Par));
        sandbox.annotations().setSymbol(0, List.of(order), MoveNotes.Symbol.BOOK);
        UUID noteId = UUID.randomUUID();
        sandbox.annotations().put(new MoveNotes.Note(noteId, 0, List.of(order), "Plan"));
        sandbox.annotations().setProtagonist(Nation.FRANCE);
        sandbox.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 0, Nation.RUSSIA,
                List.of(Nation.FRANCE), "An opening proposal."));
        sandbox.annotations().putPress(MoveNotes.Press.broadcast(UUID.randomUUID(), 0, Nation.GERMANY,
                "An opening broadcast."));
        sandbox.annotationFile().save(root.resolve("source.notes.json"));
        sandbox.adjudicate();
        sandbox.adjudicate();
        sandbox.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 2, Nation.FRANCE,
                List.of(Nation.RUSSIA, Nation.ENGLAND), "Winter discussion."));
        var branch = sandbox.branch("Alternative", 0);
        branch.annotations().setGameNote("Independent notes");
        branch.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 0, Nation.FRANCE,
                List.of(Nation.RUSSIA), "Alternative reply."));
        var duplicate = new SandboxDocument(Sandbox.duplicate("Uneditable copy",
                sandbox.history(), sandbox.annotations().content()));
        var recorded = new RecordedGameDocument("Database game", sandbox.history(), "catalog:fixture#1");
        Path notes = root.resolve("recorded.notes.json");
        recorded.annotations().setGameNote("Saved notes");
        recorded.annotations().setProtagonist(Nation.RUSSIA);
        recorded.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 1, Nation.ENGLAND,
                List.of(Nation.RUSSIA), "A recorded autumn exchange."));
        recorded.annotations().putPress(MoveNotes.Press.broadcast(UUID.randomUUID(), 1, Nation.ITALY,
                "An autumn broadcast."));
        recorded.save(notes);
        String notesBefore = Files.readString(notes);
        recorded.annotations().setGameNote("Unsaved notes");
        var states = List.of(new ViewerProject.Document(sandbox), new ViewerProject.Document(branch),
                new ViewerProject.Document(duplicate), new ViewerProject.Document(recorded));
        var sourcePhases = new ArrayList<>(game(sandbox).children());
        sourcePhases.set(0, new ViewerProject.Phase(0, List.of(game(branch))));
        var pending = new ViewerProject.Pending(new ReplayArchive.SnapshotSource(new ReplayArchive.Item(
                "Unopened archive game", root.resolve("missing-archive/game"), "receipt"),
                recorded.history()));
        var archive = new ViewerProject.Archive(root.resolve("missing-archive"), 7, Long.MAX_VALUE,
                "Training archive", List.of(game(recorded), pending));
        List<ViewerProject.Node> packages = List.of(new ViewerProject.Folder("Analysis",
                List.of(new ViewerProject.Game(sandbox.id(), sourcePhases), game(duplicate), archive)),
                new ViewerProject.Folder("Aliases", List.of(game(recorded))));
        var catalog = new ViewerProject.Catalog(root.resolve("missing.sqlite"));
        var project = new ViewerProject(states, packages, catalog);
        Path target = root.resolve("analysis.project.json");
        String before = project.stateKey();
        project.write(target);
        check(project.stateKey().equals(before) && sandbox.dirty() && recorded.dirty()
                        && branch.file() == null && branch.dirty(),
                "Saving a project changed a document or standalone save boundary");
        check(Files.readString(source).equals(sourceBefore) && Files.readString(notes).equals(notesBefore),
                "Project save overwrote source files");
        var loaded = ViewerProject.read(target);
        check(loaded.documents().size() == 4 && loaded.project().packages().size() == 2,
                "Project restore duplicated alias documents or lost packages");
        check(loaded.project().catalog().equals(catalog), "Project restore lost the catalog source");
        checkDataOnly(JSON.object(JsonReader.read(Files.readString(target)), "project"));
        for (GameDocument original : List.of(sandbox, branch, duplicate, recorded)) {
            GameDocument restored = loaded.documents().get(original.id());
            check(restored.history().equals(original.history())
                            && restored.annotations().content().equals(original.annotations().content())
                            && restored.dirty() == original.dirty()
                            && restored.annotationsDirty() == original.annotationsDirty()
                            && Objects.equals(restored.file(), original.file())
                            && restored.annotationFile().dirty() == original.annotationFile().dirty()
                            && Objects.equals(restored.annotationFile().path(), original.annotationFile().path()),
                    "Project lost document content or its standalone-save baseline: " + original.title());
        }
        var restoredSandbox = (EditableGameDocument) loaded.documents().get(sandbox.id());
        var restoredBranch = (EditableGameDocument) loaded.documents().get(branch.id());
        var restoredCopy = (EditableGameDocument) loaded.documents().get(duplicate.id());
        check(restoredSandbox.editable() && restoredBranch.editable() && !restoredCopy.editable(),
                "Project restore changed editing capabilities");
        var session = new ViewerSession();
        loaded.documents().values().forEach(session::open);
        check(session.branchSource(restoredBranch).orElseThrow() == restoredSandbox
                        && restoredBranch.branchOrigin().equals(branch.branchOrigin()),
                "Project restore broke sandbox source identity");
        check(!loaded.documents().get(recorded.id()).canBranch(0), "Recorded game gained branching permissions");
        restoredBranch.adjudicate();
        check(restoredBranch.history().positions().size() == 2 && branch.history().positions().size() == 1
                        && restoredSandbox.history().equals(sandbox.history()),
                "Restored branch did not adjudicate independently");
        var restoredRecorded = loaded.documents().get(recorded.id());
        restoredRecorded.annotations().setGameNote("Saved notes");
        check(!restoredRecorded.dirty(), "Reverting notes did not restore the original standalone-save baseline");
        var savedArchive = (ViewerProject.Archive) loaded.project().packages().getFirst().children().get(2);
        var savedPending = (ViewerProject.Pending) savedArchive.children().get(1);
        check(savedPending.source().load().equals(recorded.history())
                        && savedArchive.round() == 7 && savedArchive.seed() == Long.MAX_VALUE,
                "Embedded pending archive game or filters required the missing source");
        Path second = root.resolve("second.project.json");
        loaded.project().write(second);
        check(ViewerProject.read(second).project().stateKey().equals(loaded.project().stateKey()),
                "Resaving an embedded archive required the source or changed project content");

        String valid = Files.readString(target);
        var legacy = JSON.object(JsonReader.read(valid), "project");
        legacy.put("schema", "jreferee-viewer-project-v1");
        legacy.put("view", object("selection", List.of(99), "displayed", List.of(99),
                "activePackage", 99, "selectedOrders", List.of("missing order"), "province", "unknown",
                "zoom", -1, "tab", 999, "width", -1, "height", -1));
        for (Object value : JSON.array(legacy.get("documents"), "documents"))
            JSON.object(value, "document").put("turn", 999);
        for (Object value : JSON.array(legacy.get("packages"), "packages"))
            legacyInterfaceNodes(value);
        var legacyCatalog = JSON.object(legacy.get("catalog"), "catalog");
        legacyCatalog.put("applied", "unused filter");
        legacyCatalog.put("draft", "unused draft");
        legacyCatalog.put("offset", "-1");
        legacyCatalog.put("selected", "missing catalog game");
        Path migrated = root.resolve("legacy-interface.project.json");
        Files.writeString(migrated, json(legacy));
        var legacyLoaded = ViewerProject.read(migrated);
        check(legacyLoaded.project().stateKey().equals(project.stateKey()),
                "Legacy interface fields changed data or prevented a project from loading");
        legacyLoaded.project().write(migrated);
        checkDataOnly(JSON.object(JsonReader.read(Files.readString(migrated)), "project"));
        check(ViewerProject.read(migrated).project().stateKey().equals(project.stateKey()),
                "Upgrading a legacy project in place changed its data");

        var malformed = JSON.object(JsonReader.read(valid), "project");
        malformed.put("packages", List.of());
        rejectsRead(root, malformed);
        malformed = JSON.object(JsonReader.read(valid), "project");
        JSON.object(JSON.array(malformed.get("documents"), "documents").getFirst(), "document").put("id", "wrong");
        rejectsRead(root, malformed);
        malformed = JSON.object(JsonReader.read(valid), "project");
        JSON.array(malformed.get("documents"), "documents").add(
                JSON.array(malformed.get("documents"), "documents").getFirst());
        rejectsRead(root, malformed);
        malformed = JSON.object(JsonReader.read(valid), "project");
        JSON.object(JSON.array(malformed.get("packages"), "packages").get(1), "folder").put("name", "analysis");
        rejectsRead(root, malformed);
        malformed = JSON.object(JsonReader.read(valid), "project");
        JSON.object(malformed.get("catalog"), "catalog").put("path", "relative.sqlite");
        rejectsRead(root, malformed);
        malformed = JSON.object(JsonReader.read(valid), "project");
        malformed.put("schema", "future-schema");
        rejectsRead(root, malformed);
        check(Files.readString(source).equals(sourceBefore) && Files.readString(notes).equals(notesBefore),
                "Failed project loads modified standalone sources");

        Path protectedFile = root.resolve("unrelated.project.json");
        Files.writeString(protectedFile, "{\"schema\":\"unrelated\",\"value\":42}");
        expectFailure(() -> project.write(protectedFile));
        check(Files.readString(protectedFile).equals("{\"schema\":\"unrelated\",\"value\":42}"),
                "Rejected project save damaged the destination");
        expectFailure(() -> project.write(source));
        expectFailure(() -> project.write(root.resolve("missing-parent/workspace.project.json")));
        check(Files.readString(target).equals(valid), "Failed save changed the existing project");

        var clean = new SandboxDocument(Sandbox.createBlank("Clean"));
        var cleanProject = new ViewerProject(List.of(new ViewerProject.Document(clean)),
                List.of(new ViewerProject.Folder("Games", List.of(game(clean)))), null);
        clean.click(Province.Par);
        clean.click(Province.Bur);
        cleanProject.write(second);
        check(!ViewerProject.read(second).documents().get(clean.id()).dirty(),
                "Snapshot captured later live edits or changed a clean unnamed sandbox's baseline");
        var legacyProject = JSON.object(JsonReader.read(Files.readString(second)), "project");
        var legacyState = JSON.object(JSON.object(JSON.array(legacyProject.get("documents"), "documents")
                .getFirst(), "document").get("state"), "state");
        var legacySandbox = JSON.object(JSON.object(legacyState.get("sandbox"), "sandbox")
                .get("content"), "content");
        var legacyAnnotations = JSON.object(legacySandbox.get("annotations"), "annotations");
        var legacySidecar = JSON.object(JSON.object(legacyState.get("annotationFile"), "annotationFile")
                .get("notes"), "notes");
        for (var content : List.of(legacyAnnotations, legacySidecar)) {
            content.put("schema", "jreferee-move-notes-v4");
            content.remove("protagonist");
            content.remove("press");
        }
        Path legacyPath = root.resolve("legacy-annotations.project.json");
        Files.writeString(legacyPath, json(legacyProject));
        GameDocument legacyDocument = ViewerProject.read(legacyPath).documents().get(clean.id());
        check(!legacyDocument.dirty() && !legacyDocument.annotationFile().dirty()
                        && legacyDocument.annotations().protagonist() == null
                        && legacyDocument.annotations().press().isEmpty(),
                "Adding press changed older project save baselines or invented messages");
        clean.click(Province.Mar);
        clean.click(Province.Mar);
        String paris = MoveNotes.key(clean.orderAt(Province.Par));
        String mar = MoveNotes.key(clean.orderAt(Province.Mar));
        clean.annotations().setSymbol(0, List.of(paris, mar), MoveNotes.Symbol.GOOD);
        clean.save(root.resolve("marked.sandbox.json"));
        var markedProject = new ViewerProject(List.of(new ViewerProject.Document(clean)),
                cleanProject.packages(), null);
        markedProject.write(second);
        GameDocument marked = ViewerProject.read(second).documents().get(clean.id());
        marked.annotations().setSymbol(0, List.of(paris), null);
        marked.annotations().setSymbol(0, List.of(paris), MoveNotes.Symbol.GOOD);
        check(!marked.dirty(), "Restoring a symbol in a different insertion order changed the project baseline");
        var winterEngine = Sandbox.createBlank("Winter");
        winterEngine.adjudicate();
        winterEngine.adjudicate();
        var winter = new SandboxDocument(winterEngine);
        var winterProject = new ViewerProject(List.of(new ViewerProject.Document(winter)),
                List.of(new ViewerProject.Folder("Games", List.of(game(winter)))), null);
        winterProject.write(second);
        var restoredWinter = (EditableGameDocument) ViewerProject.read(second).documents().get(winter.id());
        check(restoredWinter.isAdjustment(), "Winter phase was restored without its adjustment rules");
        restoredWinter.adjudicate();
        check(restoredWinter.position().moment().year() == 1902,
                "Restored winter sandbox could not advance");
        var empty = new ViewerProject(List.of(),
                List.of(new ViewerProject.Folder("Empty", List.of())), null);
        empty.write(second);
        check(ViewerProject.read(second).documents().isEmpty(),
                "An empty workspace could not round-trip without a selected game");
    }

    private static void branchRanges(Path root) throws Exception {
        var source = new SandboxDocument(Sandbox.createBlank("Source"));
        source.adjudicate();
        source.adjudicate();
        source.adjudicate();
        var branch = source.branch("Spring 1902", 3);
        branch.annotations().setPhaseNote(3, "Opening of this alternative");
        branch.adjudicate();
        var nested = branch.branch("Fall 1902", 4);
        var states = List.of(new ViewerProject.Document(source),
                new ViewerProject.Document(branch), new ViewerProject.Document(nested));
        var branchPhases = new ArrayList<>(game(branch).children());
        branchPhases.set(1, new ViewerProject.Phase(4, List.of(game(nested))));
        var sourcePhases = new ArrayList<>(game(source).children());
        sourcePhases.set(3, new ViewerProject.Phase(3,
                List.of(new ViewerProject.Game(branch.id(), branchPhases))));
        var project = new ViewerProject(states, List.of(new ViewerProject.Folder("Games",
                List.of(new ViewerProject.Game(source.id(), sourcePhases)))), null);
        Path file = root.resolve("branches.project.json");
        project.write(file);
        var loaded = ViewerProject.read(file);
        check(loaded.project().stateKey().equals(project.stateKey())
                        && ((ViewerProject.Phase) loaded.project().at(List.of(0, 0, 3, 0, 1, 0, 0))).index() == 4,
                "Project round trip confused branch-relative tree positions with absolute phase indices");
        var session = new ViewerSession();
        loaded.documents().values().forEach(session::open);
        GameDocument restoredBranch = loaded.documents().get(branch.id());
        GameDocument restoredNested = loaded.documents().get(nested.id());
        check(session.turn(restoredBranch) == 3 && session.turn(restoredNested) == 4
                        && session.branchSource(restoredNested).orElseThrow() == restoredBranch
                        && restoredBranch.annotations().phaseNote(3).equals("Opening of this alternative"),
                "Restored branches lost their range, source links or annotations");

        var invalid = JSON.object(JsonReader.read(Files.readString(file)), "project");
        var folder = JSON.object(JSON.array(invalid.get("packages"), "packages").getFirst(), "folder");
        var game = JSON.object(JSON.array(folder.get("children"), "children").getFirst(), "game");
        var origin = JSON.object(JSON.array(game.get("children"), "children").get(3), "phase");
        var alternative = JSON.object(JSON.array(origin.get("children"), "children").getFirst(), "branch");
        var phases = JSON.array(alternative.get("children"), "children");
        JSON.object(phases.getFirst(), "phase").put("index", 2);
        rejectsRead(root, invalid);
        JSON.object(phases.getFirst(), "phase").put("index", 3);
        JSON.object(phases.get(1), "phase").put("index", 3);
        rejectsRead(root, invalid);

        var legacyBranch = new ArrayList<>(game(branch, 0).children());
        legacyBranch.set(4, new ViewerProject.Phase(4, List.of(game(nested, 0))));
        sourcePhases.set(3, new ViewerProject.Phase(3,
                List.of(new ViewerProject.Game(branch.id(), legacyBranch))));
        var legacy = new ViewerProject(states, List.of(new ViewerProject.Folder("Games",
                List.of(new ViewerProject.Game(source.id(), sourcePhases)))), null);
        legacy.write(file);
        var legacyState = JSON.object(JsonReader.read(Files.readString(file)), "project");
        legacyState.put("schema", "jreferee-viewer-project-v1");
        Files.writeString(file, json(legacyState));
        check(((ViewerProject.Game) ViewerProject.read(file).project().at(List.of(0, 0, 3, 0)))
                        .children().size() == branch.history().positions().size(),
                "Legacy project trees with copied branch prefixes are no longer readable");
    }

    private static void renamedSandboxes(Path root) throws Exception {
        var sandbox = new SandboxDocument(Sandbox.createBlank("Saved title"));
        Path standalone = root.resolve("project-rename.sandbox.json");
        sandbox.save(standalone);
        String original = Files.readString(standalone);
        sandbox.rename("Project title");
        var project = new ViewerProject(List.of(new ViewerProject.Document(sandbox)),
                List.of(new ViewerProject.Folder("Games", List.of(game(sandbox)))), null);
        Path file = root.resolve("renamed.project.json");
        project.write(file);
        var restored = (EditableGameDocument) ViewerProject.read(file).documents().get(sandbox.id());
        check(restored.title().equals("Project title") && restored.dirty() && !restored.annotationsDirty()
                        && restored.file().equals(standalone) && Files.readString(standalone).equals(original),
                "Project save lost a title-only edit or incorrectly saved its standalone sandbox");
        restored.rename("Saved title");
        check(!restored.dirty(), "Project restore lost the independently saved title baseline");
        restored.rename("Project title");
        restored.save(standalone);
        check(!restored.dirty() && Sandbox.read(standalone).title().equals("Project title"),
                "A renamed sandbox restored from a project could not save its new name");

        var legacy = JSON.object(JsonReader.read(Files.readString(file)), "project");
        var state = JSON.object(JSON.object(JSON.array(legacy.get("documents"), "documents")
                .getFirst(), "document").get("state"), "state");
        JSON.object(state.get("sandbox"), "sandbox").remove("savedTitle");
        Files.writeString(file, json(legacy));
        var old = (EditableGameDocument) ViewerProject.read(file).documents().get(sandbox.id());
        check(old.title().equals("Project title") && !old.dirty(),
                "Older projects without a saved title baseline became unsaved on opening");
        old.rename("Another title");
        check(old.dirty(), "A sandbox loaded from an older project could not track a rename");

        JSON.object(state.get("sandbox"), "sandbox").put("savedTitle", "");
        rejectsRead(root, legacy);
    }

    private static ViewerProject.Game game(GameDocument document) {
        return game(document, document.firstTurn());
    }

    private static void phaseDrafts(Path root) throws Exception {
        EditableGameDocument source = new SandboxDocument(Sandbox.createBlank("Phase drafts"));
        source.adjudicate();
        source.adjudicate();
        source.adjudicate();
        Path standalone = root.resolve("phase-drafts.sandbox.json");
        source.save(standalone);
        var first = source.editPhase(0);
        first.click(Province.Par); first.click(Province.Bur);
        first.annotations().setPhaseNote(0, "Changed opening");
        var second = source.editPhase(1);
        second.click(Province.Par); second.click(Province.Gas);
        second.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), 1, Nation.FRANCE,
                List.of(Nation.RUSSIA), "Alternative autumn"));
        source.save(standalone);
        first.annotations().setGameNote("Unsaved draft notes");
        var project = new ViewerProject(List.of(new ViewerProject.Document(source)),
                List.of(new ViewerProject.Folder("Games", List.of(game(source)))), null);
        Path file = root.resolve("phase-drafts.project.json");
        project.write(file);
        var loaded = ViewerProject.read(file);
        var restored = (EditableGameDocument) loaded.documents().get(source.id());
        check(loaded.project().stateKey().equals(project.stateKey()) && restored.dirty()
                        && restored.history().equals(source.history()) && restored.phaseView(0) != restored
                        && restored.phaseView(1) != restored
                        && restored.phaseView(0).annotations().content().equals(first.annotations().content())
                        && restored.phaseView(1).annotations().content().equals(second.annotations().content()),
                "Project round trip lost independently edited phases or their source-save baseline");
        check(loaded.documents().size() == 1 && restored.canAdjudicate(0) && restored.canAdjudicate(1),
                "Saving drafts created open branches before adjudication or disabled historical continuation");
        restored.phaseView(0).annotations().setGameNote("");
        check(!restored.dirty(), "Project restore lost the saved draft baseline");
        var futureDraft = restored.phaseView(1);
        var alternative = restored.adjudicatePhase(0);
        check(alternative.branchOrigin().orElseThrow().matches(restored)
                        && restored.phaseView(1) == futureDraft && restored.canAdjudicate(1),
                "Adjudicating one historical draft discarded another phase's edits");
        var invalid = JSON.object(JsonReader.read(Files.readString(file)), "project");
        var document = JSON.object(JSON.array(invalid.get("documents"), "documents").getFirst(), "document");
        var content = JSON.object(JSON.object(JSON.object(document.get("state"), "state")
                .get("sandbox"), "sandbox").get("content"), "content");
        var draft = JSON.object(JSON.array(content.get("drafts"), "drafts").getFirst(), "draft");
        draft.put("turn", 999);
        rejectsRead(root, invalid);
        draft.put("turn", 0);
        var nested = JSON.object(JSON.object(draft.get("sandbox"), "sandbox").get("content"), "content");
        nested.put("drafts", List.of(Map.of()));
        rejectsRead(root, invalid);
    }

    private static ViewerProject.Game game(GameDocument document, int firstTurn) {
        List<ViewerProject.Node> phases = new ArrayList<>();
        for (int index = firstTurn; index < document.history().positions().size(); index++)
            phases.add(new ViewerProject.Phase(index, List.of()));
        return new ViewerProject.Game(document.id(), phases);
    }

    private static void checkDataOnly(Map<String, Object> project) {
        check(project.keySet().equals(Set.of("schema", "documents", "packages", "catalog"))
                        && project.get("schema").equals("jreferee-viewer-project-v2"),
                "A project persisted interface state or used the old schema");
        for (Object value : JSON.array(project.get("documents"), "documents"))
            check(JSON.object(value, "document").keySet().equals(Set.of("id", "state")),
                    "A document persisted its navigation phase");
        for (Object value : JSON.array(project.get("packages"), "packages"))
            checkDataNode(value);
        if (project.get("catalog") != null)
            check(JSON.object(project.get("catalog"), "catalog").keySet().equals(Set.of("path")),
                    "Catalog filters, paging or selection were saved");
    }

    private static void checkDataNode(Object value) {
        var row = JSON.object(value, "node");
        Set<String> fields = switch (JSON.string(row.get("kind"), "kind")) {
            case "package" -> Set.of("kind", "name", "children");
            case "archive" -> Set.of("kind", "directory", "round", "seed", "label", "children");
            case "game" -> Set.of("kind", "document", "children");
            case "phase" -> Set.of("kind", "index", "children");
            case "pending" -> Set.of("kind", "title", "directory", "fingerprint", "children", "history");
            default -> throw new AssertionError("Unknown project node");
        };
        check(row.keySet().equals(fields), "A project node persisted interface state");
        for (Object child : JSON.array(row.get("children"), "children"))
            checkDataNode(child);
    }

    private static void legacyInterfaceNodes(Object value) {
        var row = JSON.object(value, "node");
        row.put("expanded", true);
        if ("archive".equals(row.get("kind")))
            row.put("selectedSource", "missing source");
        for (Object child : JSON.array(row.get("children"), "children"))
            legacyInterfaceNodes(child);
    }

    private static void rejectsRead(Path root, Map<String, Object> value) throws Exception {
        Path path = root.resolve("invalid.project.json");
        Files.writeString(path, json(value));
        expectFailure(() -> ViewerProject.read(path));
    }

    private static void expectFailure(Checked action) throws Exception {
        try {
            action.run();
        } catch (IOException | IllegalArgumentException expected) {
            assertions++;
            return;
        }
        throw new AssertionError("Invalid project operation was accepted");
    }

    private static void check(boolean value, String message) {
        assertions++;
        if (!value)
            throw new AssertionError(message);
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
