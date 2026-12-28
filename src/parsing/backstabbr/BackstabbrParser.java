package parsing.backstabbr;

import domain.*;
import game.BoardState;
import game.GameMoment;
import game.record.GameHistory;
import io.catalog.SourceFingerprints;
import io.json.JsonAccess;
import io.json.JsonReader;
import parsing.ParseException;
import phase.UnitId;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Decodes Backstabbr season snapshots and their source-reported orders. */
public final class BackstabbrParser {

    public static final String SCHEMA = "jreferee-backstabbr-raw-v1";
    private static final JsonAccess JSON = new JsonAccess(ParseException::new);
    private static final Pattern SEASON = Pattern.compile(
            "(spring|fall|winter)\\s+(\\d{4})", Pattern.CASE_INSENSITIVE);

    public record Page(String title, GameHistory.Position position) { }

    public GameHistory parse(String source) {
        Map<String, Object> bundle = JSON.object(JsonReader.read(source), "$");
        require(SCHEMA.equals(text(bundle, "schema")), "$.schema", "Unsupported Backstabbr bundle schema");
        URI gameUri = BackstabbrGameClient.canonicalUri(URI.create(text(bundle, "url")));
        List<Object> pages = JSON.array(bundle.get("pages"), "$.pages");
        List<GameHistory.Position> positions = new ArrayList<>();
        GameMoment previous = null;
        GameMoment nextMovement = new GameMoment(Constants.STARTING_YEAR, GamePhase.SPRING_MOVEMENT);
        for (Object value : pages) {
            Map<String, Object> document = JSON.object(value, "$.pages[]");
            URI uri = URI.create(text(document, "url"));
            require(gameUri.equals(BackstabbrGameClient.canonicalUri(uri)), "url", "Game identity mismatch");
            String html = text(document, "html");
            require(SourceFingerprints.sha256Hex(html).equals(text(document, "sha256")),
                    "sha256", "Page fingerprint mismatch");
            var position = parsePage(html).position();
            var moment = position.moment();
            require(uri.getPath().endsWith("/" + seasonPath(moment)), "url", "Page season differs from URL");
            require(previous == null || moment.compareTo(previous) > 0, "pages", "Unordered or repeated season");
            if (moment.gamePhase().isMovement()) {
                require(moment.equals(nextMovement), "pages", "Missing movement season: " + nextMovement);
                nextMovement = moment.gamePhase() == GamePhase.SPRING_MOVEMENT
                        ? new GameMoment(moment.year(), GamePhase.FALL_MOVEMENT)
                        : new GameMoment(moment.year() + 1, GamePhase.SPRING_MOVEMENT);
            } else {
                require(previous != null && previous.year() == moment.year()
                                && previous.gamePhase() == GamePhase.FALL_MOVEMENT,
                        "pages", "Winter must follow Fall");
            }
            positions.add(position);
            previous = moment;
        }
        require(!positions.isEmpty(), "pages", "No Backstabbr seasons");
        return new GameHistory(null, positions);
    }

    public Page parsePage(String html) {
        BackstabbrPage page = new BackstabbrPage(html);
        var season = SEASON.matcher(page.season.toString().strip());
        require(season.matches(), "history_current_season", "Missing or unsupported displayed season");
        int year = Integer.parseInt(season.group(2));
        require(year >= Constants.STARTING_YEAR, "year", "Game predates standard Diplomacy");
        GamePhase phase = switch (season.group(1).toLowerCase(Locale.ROOT)) {
            case "spring" -> GamePhase.SPRING_MOVEMENT;
            case "fall" -> GamePhase.FALL_MOVEMENT;
            case "winter" -> GamePhase.WINTER_ADJUSTMENT;
            default -> throw new AssertionError();
        };
        GameMoment moment = new GameMoment(year, phase);
        Map<UnitId, Province> units = new LinkedHashMap<>();
        Map<Nation, Map<Province, UnitId>> byNation = new EnumMap<>(Nation.class);
        for (var country : JSON.object(page.variables.get("unitsByPlayer"), "unitsByPlayer").entrySet()) {
            Nation nation = nation(country.getKey());
            Map<Province, UnitId> nationalUnits = new EnumMap<>(Province.class);
            require(byNation.putIfAbsent(nation, nationalUnits) == null, "unitsByPlayer", "Repeated nation");
            for (var entry : JSON.object(country.getValue(), country.getKey()).entrySet()) {
                Object descriptor = entry.getValue();
                Map<String, Object> details = descriptor instanceof String ? null : JSON.object(descriptor, entry.getKey());
                UnitType type = unitType(details == null ? JSON.string(descriptor, entry.getKey()) : text(details, "type"));
                Province location = province(entry.getKey(), details == null ? null : optional(details, "coast"));
                require(type != UnitType.ARMY || location.parent == null, entry.getKey(), "Army has a fleet coast");
                UnitId unit = new UnitId(UUID.nameUUIDFromBytes(
                        ("BACKSTABBR:" + moment + ":" + nation + ":" + location).getBytes(StandardCharsets.UTF_8)),
                        nation, type, location);
                require(nationalUnits.putIfAbsent(Province.canonical(location), unit) == null,
                        entry.getKey(), "Repeated unit territory");
                units.put(unit, location);
            }
        }
        Map<Province, Nation> owners = new EnumMap<>(Province.class);
        Set<Province> reported = EnumSet.noneOf(Province.class);
        for (var entry : JSON.object(page.variables.get("territories"), "territories").entrySet()) {
            Province territory = province(entry.getKey(), null);
            require(territory.parent == null, entry.getKey(), "Ownership must use parent territories");
            String owner = entry.getValue() == null ? null : JSON.string(entry.getValue(), entry.getKey());
            Nation nation = owner == null || owner.isEmpty() || owner.equalsIgnoreCase("Neutral") ? null : nation(owner);
            if (territory.supplyCenter) {
                require(reported.add(territory), entry.getKey(), "Repeated supply center");
                if (nation != null)
                    owners.put(territory, nation);
            }
        }
        BoardState board = new BoardState(units, owners);
        List<GameHistory.Submission> orders = new ArrayList<>();
        List<GameHistory.Annotation> annotations = new ArrayList<>();
        boolean ordersKnown = page.variables.containsKey("orders") && page.variables.get("orders") != null;
        if (ordersKnown) {
            Set<Nation> seen = EnumSet.noneOf(Nation.class);
            for (var country : JSON.object(page.variables.get("orders"), "orders").entrySet()) {
                Nation nation = nation(country.getKey());
                require(seen.add(nation), "orders", "Repeated nation");
                Set<Province> origins = EnumSet.noneOf(Province.class);
                for (var entry : JSON.object(country.getValue(), country.getKey()).entrySet()) {
                    Map<String, Object> order = JSON.object(entry.getValue(), entry.getKey());
                    Province origin = province(entry.getKey(), optional(order, "unit_coast"));
                    require(origins.add(Province.canonical(origin)), entry.getKey(), "Repeated order territory");
                    UnitId unit = byNation.getOrDefault(nation, Map.of()).get(Province.canonical(origin));
                    boolean build = text(order, "type").equalsIgnoreCase("Build");
                    UnitType type;
                    if (build) {
                        type = unitType(text(order, "unit_type"));
                        require(type != UnitType.ARMY || origin.parent == null, entry.getKey(), "Army build has a fleet coast");
                    } else {
                        require(unit != null, entry.getKey(), "Order has no unit belonging to " + nation);
                        require(origin.parent == null || origin == unit.origin(), entry.getKey(), "Order coast differs from unit");
                        if (order.get("unit_type") != null)
                            require(unit.unitType() == unitType(text(order, "unit_type")), entry.getKey(), "Order unit type mismatch");
                        origin = unit.origin();
                        type = unit.unitType();
                    }
                    decodeOrder(order, nation, type, origin, false, phase, orders, annotations);
                    if (order.get("retreat") != null) {
                        require(phase.isMovement(), "retreat", "Retreat attached to adjustment");
                        Map<String, Object> retreat = JSON.object(order.get("retreat"), "retreat");
                        if (!retreat.isEmpty())
                            decodeOrder(retreat, nation, type, origin, true, phase, orders, annotations);
                    }
                }
            }
        }
        String title = page.title.toString().strip().replaceFirst("^Game:\\s*", "")
                .replaceFirst("\\s*\\|\\s*Backstabbr\\s*$", "");
        return new Page(title.isBlank() ? null : title,
                new GameHistory.Position(null, text(page.variables, "stage"), moment, board,
                        orders, annotations, Map.of(), false, ordersKnown, false, reported, null));
    }

    private static void decodeOrder(Map<String, Object> order, Nation nation, UnitType unitType, Province origin,
                                    boolean retreat, GamePhase phase, List<GameHistory.Submission> orders,
                                    List<GameHistory.Annotation> annotations) {
        String type = text(order, "type").toUpperCase(Locale.ROOT);
        OrderType translated = switch (type) {
            case "MOVE" -> retreat ? OrderType.RETREAT : OrderType.MOVE;
            case "HOLD" -> OrderType.HOLD;
            case "SUPPORT" -> OrderType.SUPPORT;
            case "CONVOY" -> OrderType.CONVOY;
            case "BUILD" -> OrderType.BUILD;
            case "DISBAND" -> retreat ? OrderType.RETREAT : OrderType.DESTROY;
            default -> throw new ParseException("type", "Unsupported Backstabbr order: " + type);
        };
        require(retreat ? translated == OrderType.RETREAT
                        : phase.isAdjustment() == (translated == OrderType.BUILD || translated == OrderType.DESTROY),
                "type", "Order does not belong to this season");
        Province target = null;
        Province auxiliary = null;
        if (translated == OrderType.MOVE || translated == OrderType.RETREAT && !type.equals("DISBAND")) {
            String to = optional(order, "to");
            require(retreat || to != null, "to", "Move has no destination");
            if (to != null)
                target = province(to, optional(order, "to_coast"));
        } else if (translated == OrderType.SUPPORT || translated == OrderType.CONVOY) {
            String from = optional(order, "from");
            String to = optional(order, "to");
            require(from != null || translated == OrderType.SUPPORT && to != null, "from", "Missing supported unit");
            target = province(from == null ? to : from, null);
            if (from != null && to != null) {
                auxiliary = province(to, optional(order, "to_coast"));
                if (translated == OrderType.SUPPORT && target == auxiliary)
                    auxiliary = null;
            }
            require(translated != OrderType.CONVOY || auxiliary != null, "to", "Convoy has no destination");
        }
        Boolean viaConvoy = order.get("via_convoy") == null ? null : JSON.bool(order.get("via_convoy"), "via_convoy");
        orders.add(new GameHistory.Submission(nation, unitType, origin,
                translated, target, auxiliary, viaConvoy));
        String result = optional(order, "result");
        Boolean success = result == null || result.isBlank() ? null : switch (result.toLowerCase(Locale.ROOT)) {
            case "succeeds" -> true;
            case "fails" -> false;
            default -> throw new ParseException("result", "Unknown order result: " + result);
        };
        String reason = optional(order, "result_reason");
        annotations.add(new GameHistory.Annotation(nation, origin, retreat, success,
                type + (result == null ? "" : ": " + result) + (reason == null ? "" : "; " + reason)));
    }

    static String seasonPath(GameMoment moment) {
        return moment.year() + "/" + switch (moment.gamePhase()) {
            case SPRING_MOVEMENT -> "spring";
            case FALL_MOVEMENT -> "fall";
            case WINTER_ADJUSTMENT -> "winter";
            default -> throw new IllegalArgumentException("Backstabbr pages are season snapshots");
        };
    }

    private static Province province(String name, String coast) {
        String normalized = name.replace(".", "");
        if (coast != null && !coast.isEmpty()) {
            require(!name.contains("."), name, "Coast supplied twice");
            normalized += coast;
        }
        for (Province province : Province.values())
            if (province != Province.Swi && province.name().equalsIgnoreCase(normalized))
                return province;
        throw new ParseException(name, "Unknown Backstabbr province or coast");
    }

    private static Nation nation(String name) {
        for (Nation nation : Nation.values())
            if (nation.name().equalsIgnoreCase(name))
                return nation;
        throw new ParseException(name, "Unknown Backstabbr nation");
    }

    private static UnitType unitType(String type) {
        return switch (type) {
            case "A" -> UnitType.ARMY;
            case "F" -> UnitType.FLEET;
            default -> throw new ParseException("type", "Unknown unit type: " + type);
        };
    }

    private static String text(Map<String, Object> object, String key) {
        return JSON.string(object.get(key), key);
    }

    private static String optional(Map<String, Object> object, String key) {
        return JSON.optionalString(object, key, "$");
    }

    private static void require(boolean condition, String path, String message) {
        if (!condition)
            throw new ParseException(path, message);
    }
}