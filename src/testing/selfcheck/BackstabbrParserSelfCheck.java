package testing.selfcheck;

import domain.*;
import game.record.GameHistory;
import io.GameHistoryJson;
import io.catalog.SourceFingerprints;
import parsing.ParseException;
import parsing.backstabbr.BackstabbrGameClient;
import parsing.backstabbr.BackstabbrParser;

import java.net.URI;
import java.util.List;

import static io.json.JsonEscaper.appendString;

public final class BackstabbrParserSelfCheck {

    public static final String URL = "https://www.backstabbr.com/game/5104611115794432";
    private static int checks;
    private static final String MOVEMENT = """
            {
              "France": {
                "Par": {"type":"Move","to":"Bur","result":"fails","result_reason":"A \\"quote\\"; bounce",
                        "retreat":{"type":"Move","to":null,"result":"succeeds"}},
                "Bre": {"type":"Support","from":"Par","result":"succeeds"}
              },
              "England": {
                "Lon": {"type":"Move","to":"Bel","via_convoy":true,"result":"succeeds"},
                "ENG": {"type":"Convoy","from":"Lon","to":"Bel","result":"succeeds"},
                "NTH": {"type":"Support","from":"Lon","to":"Bel","result":"succeeds"}
              },
              "Russia": {"StP":{"type":"Move","to":"BOT","result":"succeeds"}},
              "Germany": {"Ruh":{"type":"Hold","result":"succeeds"}},
              "Turkey": {"Bul":{"type":"Move","to":"Con","result":"succeeds"}}
            }
            """;

    private BackstabbrParserSelfCheck() { }

    public static void main(String[] args) {
        BackstabbrParser parser = new BackstabbrParser();
        GameHistory history = parser.parse(bundle());
        var spring = history.positions().getFirst();
        require(history.positions().size() == 3
                        && history.positions().getLast().moment().gamePhase() == GamePhase.WINTER_ADJUSTMENT,
                "Preserve source season ordering");
        require(parser.parsePage(spring()).title().equals("Fixture & history"), "Decode HTML title entities");
        require(spring.board().locations().containsValue(Province.StpSC)
                        && spring.board().locations().containsValue(Province.BulEC),
                "Preserve explicit fleet coasts");
        require(spring.board().owners().size() == 3 && !spring.board().owners().containsKey(Province.Bur)
                        && spring.reportedCenters().contains(Province.Bel),
                "Supply ownership must preserve reported neutral centers and exclude non-centers");
        require(spring.orders().size() == 9 && spring.annotations().get(1).retreatOrder()
                        && spring.orders().get(1).orderType() == OrderType.RETREAT
                        && spring.orders().get(1).target() == null,
                "Preserve nested retreat-off-board submissions");
        require(Boolean.FALSE.equals(spring.annotations().getFirst().successful())
                        && spring.annotations().getFirst().reason().contains("\"quote\"; bounce"),
                "JSON extraction must preserve quoted semicolons and source outcomes");
        require(spring.orders().get(2).orderType() == OrderType.SUPPORT
                        && spring.orders().get(2).target() == Province.Par
                        && spring.orders().get(2).auxiliaryTarget() == null,
                "Decode support-hold");
        require(Boolean.TRUE.equals(spring.orders().get(3).viaConvoy())
                        && spring.orders().get(4).orderType() == OrderType.CONVOY
                        && spring.orders().get(4).target() == Province.Lon
                        && spring.orders().get(4).auxiliaryTarget() == Province.Bel
                        && spring.orders().get(5).orderType() == OrderType.SUPPORT,
                "Decode movement, convoy, and support-move endpoints");
        require(!history.positions().get(1).ordersKnown() && history.positions().get(1).orders().isEmpty()
                        && !spring.dislodgementsKnown() && !history.positions().getLast().terminal(),
                "Do not manufacture hidden orders, dislodgements, or terminal boards");
        var winter = history.positions().getLast().orders();
        require(winter.getFirst().orderType() == OrderType.BUILD && winter.getFirst().origin() == Province.StpNC
                        && winter.getFirst().unitType() == UnitType.FLEET
                        && winter.get(1).orderType() == OrderType.DESTROY
                        && winter.get(1).unitType() == UnitType.FLEET,
                "Decode coasted builds and unit-backed disbands");
        require(history.equals(GameHistoryJson.read(GameHistoryJson.write(history))),
                "Shared history archive must preserve every imported field");
        require(history.equals(parser.parse(bundle())), "Imported snapshot identities must be deterministic");
        for (List<String> results : List.of(List.of("SUCCEEDS", "FAILS"), List.of("Succeeds", "Fails"))) {
            String success = results.getFirst();
            String failure = results.getLast();
            String movementPage = spring().replace("\"succeeds\"", "\"" + success + "\"")
                    .replace("\"fails\"", "\"" + failure + "\"");
            String winterPage = winter().replace("\"succeeds\"", "\"" + success + "\"")
                    .replace("\"fails\"", "\"" + failure + "\"");
            GameHistory varied = parser.parse(bundle(
                    List.of(movementPage, page("Fall", 1901, null), winterPage),
                    List.of("1901/spring", "1901/fall", "1901/winter")));
            var movementResults = varied.positions().getFirst().annotations();
            require(Boolean.FALSE.equals(movementResults.getFirst().successful())
                            && Boolean.TRUE.equals(movementResults.get(2).successful()),
                    "Movement results must ignore letter case");
            require(movementResults.get(1).retreatOrder()
                            && Boolean.TRUE.equals(movementResults.get(1).successful()),
                    "Nested retreat results must ignore letter case");
            var adjustmentResults = varied.positions().getLast().annotations();
            require(Boolean.FALSE.equals(adjustmentResults.getFirst().successful())
                            && Boolean.TRUE.equals(adjustmentResults.getLast().successful()),
                    "Build and disband results must ignore letter case");
            require(movementResults.getFirst().reason().contains(": " + failure + ";")
                            && movementResults.get(1).reason().equals("MOVE: " + success),
                    "Annotations must preserve the source result spelling");
        }
        var empty = parser.parsePage(page("Spring", 1901, "{}")).position();
        require(empty.ordersKnown() && empty.orders().isEmpty(), "Empty visible orders differ from unavailable orders");
        var coast = parser.parsePage(spring().replace("\"to\":\"BOT\"", "\"to\":\"Spa\",\"to_coast\":\"sc\""))
                .position().orders().get(6);
        require(coast.origin() == Province.StpSC && coast.target() == Province.SpaSC, "Decode separate destination coast");
        var retreat = parser.parsePage(spring().replace("\"type\":\"Move\",\"to\":null", "\"type\":\"Disband\""))
                .position().orders().get(1);
        require(retreat.orderType() == OrderType.RETREAT && retreat.target() == null, "Decode explicit retreat disband");
        expectInvalid(() -> parser.parsePage(spring().replace("unitsByPlayer", "missing")), "Missing unit board");
        expectInvalid(() -> parser.parsePage(spring().replace("\"Ruh\":\"A\"", "\"Ruh\":\"X\"")), "Unknown unit type");
        expectInvalid(() -> parser.parsePage(spring().replace("\"Ruh\"", "\"XYZ\"")), "Unknown province");
        expectInvalid(() -> parser.parsePage(spring().replace("\"Hold\"", "\"Teleport\"")), "Unknown order");
        expectInvalid(() -> parser.parsePage(spring().replace("\"succeeds\"", "\"maybe\"")), "Unknown outcome");
        expectInvalid(() -> parser.parsePage(spring().replace("\"Lon\":\"A\",", "")), "Order without own unit");
        expectInvalid(() -> parser.parsePage(spring().replace("Spring 1901", "Spring 1900")), "Pre-standard year");
        expectInvalid(() -> parser.parsePage(spring().replace("history_current_season", "wrong")), "Missing displayed season");
        expectInvalid(() -> parser.parse(bundle().replace("\"sha256\":\"", "\"sha256\":\"0")), "Fingerprint mismatch");
        expectInvalid(() -> parser.parse(bundle().replaceFirst("5104611115794432", "17")), "Wrong bundle identity");
        expectInvalid(() -> parser.parse(bundle(List.of(spring(), winter()), List.of("1901/spring", "1901/winter"))),
                "Missing movement season");
        expectInvalid(() -> parser.parse(bundle(List.of(spring(), spring()), List.of("1901/spring", "1901/spring"))),
                "Duplicate season");
        require(BackstabbrGameClient.canonicalUri(URI.create(
                        "http://backstabbr.com/game/Named-game/5104611115794432/1901/fall#orders")).toString().equals(URL),
                "Normalize named and season URLs using the long game ID");
        for (String invalid : List.of("https://backstabbr.com.evil.invalid/game/17",
                "https://backstabbr.com@evil.invalid/game/17", "https://www.backstabbr.com/sandbox/17",
                "https://www.backstabbr.com/game/0", "https://www.backstabbr.com:8443/game/17",
                "https://www.backstabbr.com/game/9223372036854775808", "/game/17")) {
            try {
                BackstabbrGameClient.canonicalUri(URI.create(invalid));
                throw new AssertionError("Accepted invalid URL: " + invalid);
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        }
        System.out.println("BackstabbrParserSelfCheck passed: " + checks + " checks");
    }

    public static String spring() {
        return page("Spring", 1901, MOVEMENT);
    }

    public static String winter() {
        return page("Winter", 1901, """
                {"Russia":{"StP":{"type":"Build","unit_type":"F","unit_coast":"nc","result":"fails"}},
                 "France":{"Bre":{"type":"Disband","result":"succeeds"}}}
                """);
    }

    public static String page(String season, int year, String orders) {
        return """
                <html><head><title>Game: Fixture &amp; history | Backstabbr</title></head>
                <body><a id="history_current_season"><span>%s %d</span></a>
                <script>
                var stage = "resolved";
                var unitsByPlayer = {
                  "France":{"Par":"A","Bre":"F"}, "England":{"Lon":"A","ENG":"F","NTH":"F"},
                  "Russia":{"StP":{"type":"F","coast":"sc"}}, "Germany":{"Ruh":"A"},
                  "Turkey":{"Bul":{"type":"F","coast":"ec"}}
                };
                var territories = {"Par":"France","StP":"Russia","Bul":"Turkey","Bel":null,"Bur":"France"};
                %s
                </script></body></html>
                """.formatted(season, year, orders == null ? "" : "var orders = " + orders + ";");
    }

    public static String bundle() {
        return bundle(List.of(spring(), page("Fall", 1901, null), winter()),
                List.of("1901/spring", "1901/fall", "1901/winter"));
    }

    private static String bundle(List<String> pages, List<String> paths) {
        StringBuilder out = new StringBuilder("{\"schema\":\"" + BackstabbrParser.SCHEMA + "\",\"url\":\"" + URL + "\",\"pages\":[");
        for (int index = 0; index < pages.size(); index++) {
            if (index != 0)
                out.append(',');
            out.append("{\"url\":");
            appendString(out, URL + "/" + paths.get(index));
            out.append(",\"sha256\":");
            appendString(out, SourceFingerprints.sha256Hex(pages.get(index)));
            out.append(",\"html\":");
            appendString(out, pages.get(index));
            out.append('}');
        }
        return out.append("]}").toString();
    }

    private static void expectInvalid(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (ParseException expected) {
            checks++;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
        checks++;
    }
}