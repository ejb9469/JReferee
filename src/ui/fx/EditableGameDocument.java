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
    void editFrom(int turn);
    String adjudicationSummary();
    void adjudicate();
    String export(Path database) throws IOException, SQLException;

    default boolean canEdit(int turn) {
        return editable() && turn == history().positions().size() - 1;
    }

    default boolean canBranch(int turn) {
        return !canEdit(turn) && history().positions().get(turn).board() != null;
    }

    default GameHistory.Position position() { return history().positions().getLast(); }

}
