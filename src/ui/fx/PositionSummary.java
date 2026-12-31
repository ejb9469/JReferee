package ui.fx;

import domain.Nation;
import domain.Province;
import game.record.GameHistory;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.TextAlignment;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Position totals with independently wrapping supply-center cells. */
final class PositionSummary extends ScrollPane {
    private final DiplomacyText heading = new DiplomacyText();
    private final GridPane nations = new GridPane();
    private final DiplomacyText notes = new DiplomacyText();

    PositionSummary() {
        setId("position-summary");
        heading.setId("position-text");
        nations.setId("position-nations");
        nations.setMinWidth(0);
        nations.setHgap(12);
        nations.setVgap(8);
        nations.managedProperty().bind(nations.visibleProperty());
        notes.setId("position-notes");
        notes.managedProperty().bind(notes.visibleProperty());
        for (double width : new double[]{24, 10, 12, 54}) {
            ColumnConstraints column = new ColumnConstraints();
            column.setPercentWidth(width);
            nations.getColumnConstraints().add(column);
        }
        VBox content = new VBox(12, heading, nations, notes);
        content.setPadding(new Insets(8));
        content.setMinWidth(0);
        setContent(content);
        setFitToWidth(true);
        getStyleClass().add("diplomacy-scroll");
        clear();
    }

    void clear() {
        heading.setText("");
        nations.getChildren().clear();
        nations.setVisible(false);
        notes.setText("");
        notes.setVisible(false);
        setVvalue(0);
    }

    void show(GameHistory.Position position, String title) {
        clear();
        heading.setText(title + "\nStatus: " + position.status()
                + (position.board() == null ? "\nBoard unavailable: " + position.boardError() : ""));
        if (position.board() == null)
            return;
        boolean partial = position.reportedCenters() != null && Arrays.stream(Province.values())
                .anyMatch(province -> province.parent == null && province.supplyCenter
                        && !position.reportedCenters().contains(province));
        List<String> columns = List.of("POWER", "UNITS", "CENTERS", "SUPPLY CENTERS");
        for (int index = 0; index < columns.size(); index++) {
            Label label = new Label(columns.get(index));
            label.setMinWidth(0);
            label.setMaxWidth(Double.MAX_VALUE);
            label.setWrapText(true);
            if (index == 1 || index == 2)
                label.setAlignment(Pos.TOP_RIGHT);
            label.setStyle("-fx-font-weight: bold;");
            GridPane.setValignment(label, VPos.TOP);
            nations.add(label, index, 0);
        }
        int row = 1;
        for (Nation nation : Nation.values()) {
            long units = position.board().locations().keySet().stream()
                    .filter(unit -> unit.owner() == nation).count();
            List<String> centers = position.board().owners().entrySet().stream()
                    .filter(entry -> entry.getValue() == nation)
                    .map(entry -> entry.getKey().name()).sorted().toList();
            addCell(row, 0, nation, "power", DiplomacyText.countryName(nation));
            addCell(row, 1, nation, "units", Long.toString(units));
            addCell(row, 2, nation, "centers", (partial ? ">=" : "") + centers.size());
            addCell(row, 3, nation, "supply-centers", centers.isEmpty()
                    ? partial ? "None reported" : "None" : String.join(", ", centers));
            row++;
        }
        nations.setVisible(true);
        StringBuilder help = new StringBuilder("A = army; F = fleet. Dashed red tokens are dislodged units.\n")
                .append("Pink arrows mark retreats; other arrows use their nation's color.\n");
        if (partial)
            help.append("Center ownership is partially reported; counts are lower bounds "
                    + "and lists include reported centers only.\n");
        if (!position.dislodgementsKnown())
            help.append("Dislodgement data is unavailable from this source.\n");
        if (!position.ordersKnown())
            help.append("Submitted orders are unavailable.\n");
        if (position.terminal())
            help.append("Final recorded position.\n");
        if (position.status().equals("ARCHIVED"))
            help.append("Archive submissions and verified boards are shown. "
                    + "Implicit non-retreat actions appear under Other results / notes in Orders.\n");
        notes.setText(help.toString());
        notes.setVisible(true);
    }

    private void addCell(int row, int column, Nation nation, String name, String value) {
        DiplomacyText cell = new DiplomacyText();
        cell.setId("position-" + nation.name().toLowerCase(Locale.ROOT) + "-" + name);
        cell.setPadding(new Insets(2, 0, 2, 0));
        cell.setText(value);
        if (column == 1 || column == 2)
            cell.setTextAlignment(TextAlignment.RIGHT);
        // TextFlow includes trailing spaces in selection shapes beyond the wrap width.
        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(cell.widthProperty());
        clip.heightProperty().bind(cell.heightProperty());
        cell.setClip(clip);
        GridPane.setValignment(cell, VPos.TOP);
        nations.add(cell, column, row);
    }
}
