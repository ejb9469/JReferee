package ui.fx;

import domain.OrderType;
import domain.Province;
import game.record.GameHistory;
import phase.UnitId;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/** Order-entry and continuation capabilities of an editable game document. */
public interface EditableGameDocument extends GameDocument {
    @Override EditState editState();
    void rename(String title);
    boolean editable();
    boolean isRetreat();
    boolean isAdjustment();
    Province origin();
    String prompt();
    void cancel();
    void mode(OrderType type);
    List<Province> destinations(Province clicked);
    boolean click(Province clicked);
    UnitId unitAt(Province province);
    GameHistory.Submission orderAt(Province province);
    boolean removeOrder(GameHistory.Submission order);
    List<GameHistory.Submission> buildOptions(Province province);
    boolean submit(GameHistory.Submission order);
    String adjudicationSummary();
    void adjudicate();
    String export(Path database) throws IOException, SQLException;

    default boolean canEdit(int turn) {
        return editable() && turn == history().positions().size() - 1;
    }

    @Override default EditableGameDocument phaseView(int turn) { return this; }

    default EditableGameDocument editPhase(int turn) {
        if (!canEdit(turn))
            throw new IllegalArgumentException("This phase cannot be edited.");
        return this;
    }

    default boolean canAdjudicate(int turn) { return canEdit(turn); }

    default void discardPhaseEdits(int turn) {
        throw new IllegalArgumentException("This phase has no order draft.");
    }

    /** Returns the continuing document, which can be a new historical alternative. */
    default EditableGameDocument adjudicatePhase(int turn) {
        if (!canAdjudicate(turn))
            throw new IllegalArgumentException("This phase cannot be adjudicated.");
        adjudicate();
        return this;
    }

    @Override default boolean canBranch(int turn) {
        if (turn < firstTurn() || turn >= history().positions().size())
            return false;
        var phase = history().positions().get(turn);
        return phase.board() != null
                && (!phase.moment().gamePhase().isRetreat() || phase.dislodgementsKnown());
    }

    @Override default EditableGameDocument branch(String title, int turn) {
        if (!canBranch(turn))
            throw new IllegalArgumentException("Choose a phase with an available board and known dislodgements.");
        return new SandboxDocument(Sandbox.branch(title, history(), annotations().content(),
                BranchOrigin.capture(this, turn)));
    }

    default GameHistory.Position position() { return history().positions().getLast(); }
}
