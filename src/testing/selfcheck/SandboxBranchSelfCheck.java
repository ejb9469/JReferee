package testing.selfcheck;

import domain.*;
import game.*;
import game.record.GameHistory;
import io.GameHistoryJson;
import io.json.JsonAccess;
import io.json.JsonReader;
import phase.UnitId;
import ui.fx.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.json;

/** Named branch isolation, source links, phase restoration and sandbox compatibility. */
public final class SandboxBranchSelfCheck {
    private static int assertions;
    private static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("sandbox-branches-");
        try {
            verify(root);
            verifyPhaseDrafts(root);
            System.out.println("SandboxBranchSelfCheck passed: " + assertions + " assertions.");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(file);
            }
        }
    }

    private static void verify(Path root) throws Exception {
        var engine = fixture();
        GameDocument sandbox = new SandboxDocument(engine);
        var recorded = new RecordedGameDocument("Original", sandbox.history(), "catalog:original");
        recorded.annotations().replace(sandbox.annotations().content());
        Path original = root.resolve("original.sandbox.json");
        sandbox.save(original);
        String savedSource = Files.readString(original);
        GameHistory history = sandbox.history();
        MoveNotes.Content notes = sandbox.annotations().content();
        var session = new ViewerSession();
        session.open(sandbox);
        session.open(recorded);
        session.select(sandbox, 3);
        for (GameDocument source : List.of(recorded,
                new RecordedGameDocument("Archive", history, "archive:original"))) {
            check(!source.canBranch(0) && !source.canBranch(3), "Read-only games must not expose branching");
            rejects(() -> source.branch("Forbidden", 0));
        }
        GameDocument copy = new SandboxDocument(Sandbox.duplicate(
                "Sandbox copy", recorded.history(), recorded.annotations().content()));
        session.open(copy);

        for (GameDocument source : List.of(sandbox, copy)) {
            for (int turn = 0; turn < 4; turn++) {
                var branch = source.branch("  Alternative " + turn + "  ", turn);
                check(branch.title().equals("Alternative " + turn) && !branch.id().equals(source.id())
                                && branch.dirty() && branch.canEdit(turn) && branch.file() == null,
                        "Branch must have an independent identity, name, save boundary and editable phase");
                check(branch.history().positions().size() == turn + 1
                                && branch.history().positions().subList(0, turn)
                                    .equals(source.history().positions().subList(0, turn))
                                && branch.position().orders().equals(source.history().positions().get(turn).orders()),
                        "Branch did not copy the recorded prefix and selected submissions");
                check(branch.annotations().gameNote().equals("Game note")
                                && branch.annotations().phaseNotes().size() == turn + 1
                                && branch.annotations().marks().equals(notes.marks())
                                && branch.annotations().entries().equals(notes.notes()),
                        "Branch lost copied annotations or retained notes after its starting phase");
                BranchOrigin origin = branch.branchOrigin().orElseThrow();
                check(origin.documentId().equals(source.id()) && origin.turn() == turn && origin.matches(source),
                        "Source identity or phase link is incorrect");
                session.open(branch);
                check(branch.firstTurn() == turn && session.turn(branch) == turn && branch.canBranch(turn),
                        "Branch navigation must start at its source phase");
                if (turn > 0) {
                    check(!branch.canBranch(turn - 1), "A branch exposed a phase before its origin");
                    rejects(() -> session.select(branch, branch.firstTurn() - 1));
                    rejects(() -> branch.branch("Before origin", branch.firstTurn() - 1));
                }
                check(session.branchSource(branch).orElseThrow() == source
                                && session.branchesFrom(source, turn).contains(branch),
                        "Links cannot be followed in both directions");
                Path file = root.resolve(UUID.randomUUID() + ".sandbox.json");
                branch.save(file);
                var reopened = new SandboxDocument(Sandbox.read(file));
                check(!reopened.dirty() && reopened.id().equals(branch.id())
                                && reopened.branchOrigin().equals(branch.branchOrigin())
                                && reopened.firstTurn() == turn
                                && reopened.history().equals(branch.history())
                                && reopened.annotations().content().equals(branch.annotations().content()),
                        "Saving and reopening changed the branch or dropped its origin");
                if (turn == 1) {
                    reopened.click(Province.Bur);
                    rejects(() -> reopened.click(Province.Par));
                    reopened.click(Province.Ruh);
                }
                if (turn == 2) {
                    reopened.removeOrder(reopened.orderAt(Province.Par));
                    reopened.submit(reopened.buildOptions(Province.Bre).stream()
                            .filter(order -> order.unitType() == UnitType.FLEET).findFirst().orElseThrow());
                }
                reopened.annotations().setGameNote("Independent");
                reopened.adjudicate();
                reopened.save(file);
                var advanced = Sandbox.read(file);
                check(advanced.branchOrigin().orElseThrow().equals(origin) && !advanced.dirty()
                                && advanced.history().positions().size() == turn + 2,
                        "Adjudication lost the source link or could not be reopened");
                rejects(() -> advanced.editFrom(0));
                rejects(() -> reopened.save(original));
                check(sandbox.history().equals(history) && recorded.history().equals(history)
                                && sandbox.annotations().content().equals(notes)
                                && recorded.annotations().content().equals(notes)
                                && savedSource.equals(Files.readString(original)) && !sandbox.dirty(),
                        "Branching, editing, adjudicating or saving modified a source");
            }
        }
        check(session.turn(sandbox) == 3 && session.selected().orElseThrow() == sandbox,
                "Creating branches changed source navigation");
        var spring = sandbox.branch("Spring 1902", 3);
        spring.annotations().setPhaseNote(3, "Branch opening");
        spring.adjudicate();
        var later = spring.branch("Later alternative", 4);
        session.open(spring);
        session.open(later);
        check(spring.firstTurn() == 3 && later.firstTurn() == 4 && session.turn(later) == 4
                        && session.branchSource(later).orElseThrow() == spring
                        && spring.annotations().phaseNote(3).equals("Branch opening"),
                "Nested branches lost their independent phase range or absolute annotation indices");
        session.select(later, 4);
        rejects(() -> session.select(later, 3));
        check(session.selected().orElseThrow() == later && session.turn(later) == 4,
                "Rejected navigation changed the branch's selected phase");
        session.select(sandbox, 3);
        var first = sandbox.branch("Same name", 0);
        var second = sandbox.branch("Same name", 0);
        session.open(first);
        session.open(second);
        check(!first.id().equals(second.id()) && session.branchesFrom(sandbox, 0).containsAll(List.of(first, second)),
                "Identical branch names collided");
        var nested = first.branch("Nested", 0);
        session.open(nested);
        check(session.branchSource(nested).orElseThrow() == first
                        && nested.branchOrigin().orElseThrow().documentId().equals(first.id()),
                "A branch of a branch lost its immediate parent");
        session.close(first);
        check(session.branchSource(nested).isEmpty() && nested.canEdit(0)
                        && session.documents().contains(nested),
                "Closing the source closed or disabled its alternative");
        session.open(first);
        first.click(Province.Par);
        first.click(Province.Par);
        check(session.branchSource(nested).isEmpty() && session.branchesFrom(first, 0).isEmpty(),
                "Changed source orders were silently linked to an older branch");
        first.click(Province.Par);
        first.click(Province.Bur);
        check(session.branchSource(nested).orElseThrow() == first, "Restored source prefix did not relink");
        first.adjudicate();
        check(session.branchSource(nested).orElseThrow() == first, "Advancing the parent broke an unchanged prefix link");
        Path linked = root.resolve("linked.sandbox.json");
        nested.save(linked);
        var fresh = new ViewerSession();
        var loaded = new SandboxDocument(Sandbox.read(linked));
        fresh.open(loaded);
        check(fresh.branchSource(loaded).isEmpty(), "Reopened branch fabricated a missing parent");
        Path parentFile = root.resolve("parent.sandbox.json");
        first.save(parentFile);
        var parent = new SandboxDocument(Sandbox.read(parentFile));
        fresh.open(parent);
        check(fresh.branchSource(loaded).orElseThrow() == parent, "Opening parent later failed to restore link");

        var versionFive = JSON.object(JsonReader.read(Files.readString(linked)), "$");
        versionFive.put("schema", "jreferee-sandbox-v5");
        versionFive.remove("drafts");
        Path olderBranch = root.resolve("version-five.sandbox.json");
        Files.writeString(olderBranch, json(versionFive));
        var restoredBranch = new SandboxDocument(Sandbox.read(olderBranch));
        check(restoredBranch.history().equals(loaded.history())
                        && restoredBranch.branchOrigin().equals(loaded.branchOrigin())
                        && restoredBranch.firstTurn() == loaded.firstTurn() && !restoredBranch.dirty(),
                "Version-five branches lost their history, source link or save baseline");

        var unlinked = Sandbox.duplicate("Legacy copy", history, notes);
        unlinked.editFrom(2);
        Path legacy = root.resolve("legacy.sandbox.json");
        unlinked.write(legacy);
        var old = JSON.object(JsonReader.read(Files.readString(legacy)), "$");
        old.put("schema", "jreferee-sandbox-v4");
        old.remove("branchOrigin");
        Files.writeString(legacy, json(old));
        Sandbox oldCopy = Sandbox.read(legacy);
        check(oldCopy.branchOrigin().isEmpty() && oldCopy.history().equals(unlinked.history())
                        && new SandboxDocument(oldCopy).firstTurn() == 0
                        && oldCopy.annotations().content().equals(unlinked.annotations().content()),
                "Legacy sandbox files no longer reopen with their history and annotations");
        var blank = Sandbox.createBlank("Older file");
        Path older = root.resolve("older.sandbox.json");
        blank.write(older);
        var oldBlank = JSON.object(JsonReader.read(Files.readString(older)), "$");
        oldBlank.remove("branchOrigin");
        for (int version = 1; version <= 3; version++) {
            oldBlank.put("schema", "jreferee-sandbox-v" + version);
            Files.writeString(older, json(oldBlank));
            check(Sandbox.read(older).history().equals(blank.history()),
                    "Older unlinked sandbox format did not reopen");
        }
        var tampered = JSON.object(JsonReader.read(Files.readString(linked)), "$");
        var link = JSON.object(tampered.get("branchOrigin"), "$.branchOrigin");
        link.put("turn", 2);
        Path invalid = root.resolve("invalid.sandbox.json");
        Files.writeString(invalid, json(tampered));
        rejects(() -> Sandbox.read(invalid));
        link.put("turn", 0);
        link.put("documentId", loaded.id());
        Files.writeString(invalid, json(tampered));
        rejects(() -> Sandbox.read(invalid));
        rejects(() -> sandbox.branch(" ", 0));
        rejects(() -> sandbox.branch("x".repeat(201), 0));
        rejects(() -> sandbox.branch("Invalid", -1));
        rejects(() -> sandbox.branch("Invalid", 4));
        var incomplete = new SandboxDocument(Sandbox.duplicate("Missing context",
                new GameHistory(null, List.of(history.positions().get(1))), new MoveNotes.Content(List.of(), List.of())));
        String before = GameHistoryJson.write(incomplete.history());
        boolean dirty = incomplete.dirty();
        rejects(() -> incomplete.branch("Retreat", 0));
        check(before.equals(GameHistoryJson.write(incomplete.history())) && incomplete.dirty() == dirty,
                "Failed restoration modified its source");
    }

    private static Sandbox fixture() {
        Map<UnitId, Province> units = new LinkedHashMap<>();
        units.put(new UnitId(UUID.randomUUID(), Nation.FRANCE, UnitType.ARMY, Province.Par), Province.Par);
        units.put(new UnitId(UUID.randomUUID(), Nation.FRANCE, UnitType.ARMY, Province.Pic), Province.Pic);
        units.put(new UnitId(UUID.randomUUID(), Nation.GERMANY, UnitType.ARMY, Province.Bur), Province.Bur);
        var board = new BoardState(units, Map.of(Province.Par, Nation.FRANCE, Province.Mar, Nation.FRANCE,
                Province.Bre, Nation.FRANCE, Province.Mun, Nation.GERMANY));
        var sandbox = Sandbox.create("Original", new GameHistory.Position(null, "CURRENT",
                new GameMoment(1901, GamePhase.FALL_MOVEMENT), board, List.of(), List.of(), Map.of(),
                true, true, false));
        sandbox.click(Province.Par); sandbox.click(Province.Bur);
        sandbox.click(Province.Pic); sandbox.mode(OrderType.SUPPORT);
        sandbox.click(Province.Par); sandbox.click(Province.Bur);
        String move = MoveNotes.key(sandbox.orderAt(Province.Par));
        sandbox.annotations().setGameNote("Game note");
        sandbox.annotations().setPhaseNote(0, "Attack");
        sandbox.annotations().setSymbol(0, List.of(move), MoveNotes.Symbol.GOOD);
        sandbox.annotations().put(new MoveNotes.Note(UUID.randomUUID(), 0, List.of(move), "Supported attack"));
        sandbox.adjudicate();
        sandbox.click(Province.Bur); sandbox.click(Province.Mun);
        sandbox.annotations().setPhaseNote(1, "Retreat");
        sandbox.adjudicate();
        sandbox.submit(sandbox.buildOptions(Province.Par).getFirst());
        sandbox.annotations().setPhaseNote(2, "Build");
        sandbox.adjudicate();
        sandbox.annotations().setPhaseNote(3, "Spring");
        return sandbox;
    }

    private static void verifyPhaseDrafts(Path root) throws Exception {
        for (int turn = 0; turn < 3; turn++) {
            EditableGameDocument source = new SandboxDocument(fixture());
            Path file = root.resolve("draft-source-" + turn + ".sandbox.json");
            source.save(file);
            String originalFile = Files.readString(file);
            var original = source.history();
            var originalNotes = source.annotations().content();
            String baseline = source.projectState().toString();
            check(source.canEdit(turn) && !source.canAdjudicate(turn),
                    "Historical phases must accept edits and require changed orders before adjudication");
            EditableGameDocument draft = source.editPhase(turn);
            check(draft != source && source.phaseView(turn) == draft && !source.dirty()
                            && source.projectState().toString().equals(baseline),
                    "Preparing a historical editor changed persisted data or document identity");
            int phase = turn;
            rejects(() -> source.adjudicatePhase(phase));
            if (turn == 0) {
                draft.click(Province.Par);
                draft.click(Province.Par);
            } else if (turn == 1) {
                draft.click(Province.Bur);
                rejects(() -> draft.click(Province.Par));
                draft.click(Province.Ruh);
            } else {
                draft.removeOrder(draft.orderAt(Province.Par));
                draft.submit(draft.buildOptions(Province.Bre).stream()
                        .filter(order -> order.unitType() == UnitType.FLEET).findFirst().orElseThrow());
            }
            draft.annotations().setPhaseNote(turn, "Draft note");
            draft.annotations().putPress(new MoveNotes.Press(UUID.randomUUID(), turn, Nation.FRANCE,
                    List.of(Nation.GERMANY), "Draft press"));
            check(source.canAdjudicate(turn) && source.dirty() && source.history().equals(original)
                            && source.annotations().content().equals(originalNotes),
                    "Historical edits overwrote the source timeline or its annotations");
            var selectedDraft = draft.history();
            var explicit = source.branch("Explicit draft branch", turn);
            check(explicit.position().orders().equals(draft.position().orders())
                            && explicit.annotations().content().equals(draft.annotations().content())
                            && explicit.branchOrigin().orElseThrow().matches(source),
                    "Explicit branching ignored the selected phase's pending edits");
            source.save(file);
            check(!source.dirty() && Files.readString(file).contains("\"drafts\""),
                    "Saving a sandbox did not establish its phase-draft baseline");
            var reopened = new SandboxDocument(Sandbox.read(file));
            var restoredDraft = (EditableGameDocument) reopened.phaseView(turn);
            check(restoredDraft != reopened && !reopened.dirty()
                            && restoredDraft.history().equals(selectedDraft)
                            && restoredDraft.annotations().content().equals(draft.annotations().content())
                            && reopened.canAdjudicate(turn),
                    "Sandbox reopen lost draft orders, annotations or adjudication capability");
            var alternative = reopened.adjudicatePhase(turn);
            check(alternative != reopened && alternative.id().equals(restoredDraft.id())
                            && alternative.firstTurn() == turn
                            && alternative.history().positions().size() == turn + 2
                            && alternative.branchOrigin().orElseThrow().matches(reopened)
                            && reopened.phaseView(turn) == reopened
                            && reopened.history().equals(original) && reopened.annotations().content().equals(originalNotes),
                    "Historical adjudication failed to promote an independent, linked continuation");
            check(alternative.annotations().phaseNote(turn).equals("Draft note")
                            && alternative.annotations().press(turn).size() == 1
                            && alternative.dirty() && alternative.file() == null,
                    "Adjudication lost draft content or saved an unnamed branch");
            Path branch = root.resolve("adjudicated-draft-" + turn + ".sandbox.json");
            alternative.save(branch);
            check(Sandbox.read(branch).history().equals(alternative.history()),
                    "A branch adjudicated from a draft did not replay after saving");
            int end = alternative.history().positions().size() - 1;
            String identity = alternative.id();
            var link = alternative.branchOrigin();
            check(alternative.adjudicatePhase(end) == alternative && alternative.id().equals(identity)
                            && alternative.branchOrigin().equals(link)
                            && alternative.history().positions().size() == end + 2,
                    "Adjudicating a branch's final phase spawned another branch");
            source.discardPhaseEdits(turn);
            check(source.history().equals(original) && source.annotations().content().equals(originalNotes),
                    "Discarding a phase draft changed its source");
            source.save(file);
            check(!source.dirty() && Files.readString(file).equals(originalFile),
                    "Discarding and saving a draft failed to restore the original sandbox data");
        }

        EditableGameDocument source = new SandboxDocument(fixture());
        Path file = root.resolve("continue-source.sandbox.json");
        source.save(file);
        String before = Files.readString(file);
        var draft = source.editPhase(0);
        draft.click(Province.Par); draft.click(Province.Par);
        check(source.canAdjudicate(0) && source.dirty(), "Changed order was ignored");
        draft.click(Province.Par); draft.click(Province.Bur);
        check(!source.canAdjudicate(0) && !source.dirty(), "Reverted draft orders still required a branch or save");
        draft.click(Province.Par);
        check(!source.dirty(), "Pending clicks were persisted as draft data");
        draft.cancel();
        source.discardPhaseEdits(0);
        var latest = source.editPhase(3);
        check(latest == source, "Final live phase was copied into a draft");
        latest.click(Province.Par); latest.click(Province.Gas);
        var history = source.history();
        check(source.adjudicatePhase(3) == source && source.history().positions().size() == 5
                        && source.history().positions().subList(0, 3).equals(history.positions().subList(0, 3))
                        && source.file().equals(file) && source.branchOrigin().isEmpty()
                        && Files.readString(file).equals(before),
                "Final-phase adjudication changed identity, source prefix, file association or created a branch");
        source.save(file);
        check(Sandbox.read(file).history().equals(source.history()), "Final continuation did not replay");

        var recorded = new RecordedGameDocument("Database", source.history(), "catalog:draft-fixture");
        EditableGameDocument copy = new SandboxDocument(Sandbox.duplicate("Copy", recorded.history(),
                recorded.annotations().content()));
        Path copyFile = root.resolve("continue-copy.sandbox.json");
        copy.save(copyFile);
        var copied = copy.history();
        int end = copied.positions().size() - 1;
        var copyEditor = copy.editPhase(end);
        check(copyEditor != copy && !copy.dirty() && copy.canAdjudicate(end),
                "A copied final phase could not prepare an unchanged continuation");
        copyEditor.click(Province.Bur); copyEditor.click(Province.Bur);
        copy.save(copyFile);
        copy = new SandboxDocument(Sandbox.read(copyFile));
        check(!copy.dirty() && copy.phaseView(end) != copy, "Copied final-phase draft did not save");
        String id = copy.id();
        check(copy.adjudicatePhase(end) == copy && copy.id().equals(id)
                        && copy.branchOrigin().isEmpty() && copy.file().equals(copyFile)
                        && copy.history().positions().size() == copied.positions().size() + 1
                        && recorded.history().equals(copied) && !recorded.canBranch(end),
                "Adjudicating a copied final phase created an alternative or changed the recorded game");
        copy.save(copyFile);
        check(Sandbox.read(copyFile).history().equals(copy.history()), "Copied continuation failed to reopen");

        var limited = new SandboxDocument(Sandbox.duplicate("Unknown ownership",
                new GameHistory(null, List.of(new GameHistory.Position(null, "ARCHIVED",
                        source.history().positions().getFirst().moment(),
                        source.history().positions().getFirst().board(), List.of(), List.of(), Map.of(),
                        true, true, false, Set.of(Province.Par, Province.Mar, Province.Bre, Province.Mun), null))),
                new MoveNotes.Content(List.of(), List.of())));
        limited.editPhase(0).click(Province.Par);
        rejects(() -> limited.adjudicatePhase(0));
        var pending = limited.phaseView(0);
        ((EditableGameDocument) pending).cancel();
        String preserved = limited.projectState().toString();
        rejects(() -> limited.adjudicatePhase(0));
        check(limited.phaseView(0) == pending && limited.projectState().toString().equals(preserved),
                "Failed adjudication discarded a draft or partially adopted the continuation");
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
        throw new AssertionError("Expected operation to be rejected");
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
