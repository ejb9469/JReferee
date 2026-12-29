package ui.fx;

import domain.OrderType;
import domain.Province;
import game.record.GameHistory;
import phase.UnitId;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;

/** Adapts the existing sandbox engine and file format to an open document. */
public final class SandboxDocument implements EditableGameDocument {
    private final Sandbox sandbox;
    private final AnnotationFile annotations;
    private final Map<Integer, SandboxDocument> editors = new HashMap<>();
    private final Map<UUID, AnnotationFile.SaveBoundary> editorFiles = new HashMap<>();

    public SandboxDocument(Sandbox sandbox) {
        this(sandbox, null);
    }

    private SandboxDocument(Sandbox sandbox, AnnotationFile.SaveBoundary boundary) {
        this.sandbox = Objects.requireNonNull(sandbox);
        annotations = boundary == null ? new AnnotationFile(sandbox::annotations)
                : new AnnotationFile(sandbox::annotations, boundary);
    }

    @Override public String id() { return "sandbox:" + sandbox.id(); }
    @Override public String title() { return sandbox.title(); }
    @Override public void rename(String title) { sandbox.rename(title); }
    @Override public GameHistory history() { return sandbox.history(); }
    @Override public AnnotationFile annotationFile() { return annotations; }
    @Override public boolean annotationsDirty() { return sandbox.annotationsDirty(); }
    @Override public boolean dirty() { return sandbox.dirty(); }
    @Override public Path file() { return sandbox.file(); }
    @Override public SaveKind saveKind() { return SaveKind.SANDBOX; }
    @Override public Optional<BranchOrigin> branchOrigin() { return sandbox.branchOrigin(); }
    @Override public void save(Path path) throws IOException { sandbox.write(path); }
    private record SavedEdit(SandboxDocument document, Sandbox.EditState state) implements EditState {
        @Override public void restore() {
            document.sandbox.restoreEditState(state);
            document.editors.clear();
        }
    }
    @Override public EditState editState() { return new SavedEdit(this, sandbox.editState()); }

    @Override public Map<String, Object> projectState() {
        return io.training.SelfPlayFiles.object("type", "sandbox", "sandbox", sandbox.projectState(),
                "annotationFile", annotations.projectState());
    }

    static SandboxDocument restoreProject(Map<String, Object> state) {
        var document = new SandboxDocument(Sandbox.restoreProject(state.get("sandbox")));
        var notes = document.annotations().content();
        document.annotations.restoreProject(state.get("annotationFile"));
        if (!notes.equals(document.annotations().content()))
            throw new IllegalArgumentException("Project sandbox and annotation content disagree.");
        return document;
    }

    @Override public boolean canEdit(int turn) { return canBranch(turn); }

    @Override public EditableGameDocument phaseView(int turn) {
        Sandbox draft = sandbox.phaseView(turn);
        return draft == sandbox ? this : editors.computeIfAbsent(turn, key -> {
            var document = new SandboxDocument(draft, editorFiles.get(draft.id()));
            editorFiles.put(draft.id(), document.annotations.saveBoundary());
            return document;
        });
    }

    @Override public EditableGameDocument editPhase(int turn) {
        if (!canEdit(turn))
            throw new IllegalArgumentException("Choose a phase with an available board and known dislodgements.");
        sandbox.editPhase(turn, BranchOrigin.capture(this, turn));
        return phaseView(turn);
    }

    @Override public boolean canAdjudicate(int turn) {
        return canEdit(turn) && (turn == history().positions().size() - 1 || sandbox.ordersChanged(turn));
    }

    @Override public void discardPhaseEdits(int turn) {
        sandbox.discardPhaseEdits(turn);
        editors.remove(turn);
    }

    @Override public EditableGameDocument branch(String title, int turn) {
        if (!canBranch(turn))
            throw new IllegalArgumentException("Choose a phase with an available board and known dislodgements.");
        return new SandboxDocument(sandbox.branchFrom(title, turn, BranchOrigin.capture(this, turn)));
    }

    @Override public EditableGameDocument adjudicatePhase(int turn) {
        if (!canAdjudicate(turn))
            throw new IllegalArgumentException("Change historical orders before adjudicating a new branch.");
        editPhase(turn);
        Sandbox result = sandbox.adjudicatePhase(turn);
        SandboxDocument draft = editors.remove(turn);
        return result == sandbox ? this : Objects.requireNonNull(draft);
    }
    @Override public boolean editable() { return sandbox.editable(); }
    @Override public boolean isRetreat() { return sandbox.isRetreat(); }
    @Override public boolean isAdjustment() { return sandbox.isAdjustment(); }
    @Override public Province origin() { return sandbox.origin(); }
    @Override public String prompt() { return sandbox.prompt(); }
    @Override public void cancel() { sandbox.cancel(); }
    @Override public void mode(OrderType type) { sandbox.mode(type); }
    @Override public List<Province> destinations(Province clicked) { return sandbox.destinations(clicked); }
    @Override public boolean click(Province clicked) { return sandbox.click(clicked); }
    @Override public UnitId unitAt(Province province) { return sandbox.unitAt(province); }
    @Override public GameHistory.Submission orderAt(Province province) { return sandbox.orderAt(province); }
    @Override public boolean removeOrder(GameHistory.Submission order) { return sandbox.removeOrder(order); }
    @Override public List<GameHistory.Submission> buildOptions(Province province) {
        return sandbox.buildOptions(province);
    }
    @Override public boolean submit(GameHistory.Submission order) { return sandbox.submit(order); }
    @Override public String adjudicationSummary() { return sandbox.adjudicationSummary(); }
    @Override public void adjudicate() { sandbox.adjudicate(); }
    @Override public String export(Path database) throws IOException, SQLException { return sandbox.export(database); }
}
