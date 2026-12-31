package agents.encoding;

import agents.generation.*;
import contracts.OrderForm;
import contracts.OrderForms;
import domain.*;
import game.*;
import phase.UnitId;
import phase.adjustments.*;

import java.util.*;
import java.util.function.ToDoubleFunction;
import java.util.random.RandomGenerator;

/**
 * Canonical site/unit decoding with quota masks and position-level strategic
 * features. Omitted build slots consume no quota; final unused builds are waived.
 */
public final class AdjustmentEncoding {
    private static final List<Province> LOCATIONS = Arrays.stream(Province.values())
            .filter(p -> p != Province.Swi).sorted(Comparator.comparing(Enum::name)).toList();
    public static final List<String> FEATURES = featureNames();

    public record Decision(List<List<Double>> features, int selected) { }
    private record Slot(Province location, UnitType type, List<AdjustmentOrder> orders) { }
    private record Choice(Optional<AdjustmentOrder> order, List<Double> features) { }

    private final GameState_Adjustments state;
    private final Nation power;
    private final LegalOrderCatalog catalog;
    private final boolean removal;
    private final int quota;
    private final List<Slot> slots;

    public AdjustmentEncoding(GameState_Adjustments state, Nation power) {
        this.state = Objects.requireNonNull(state);
        this.power = Objects.requireNonNull(power);
        this.catalog = new LegalOrderGenerator().generate(state, power);
        this.removal = catalog.adjustmentBalance().requiredDisbands() > 0;
        this.quota = removal ? catalog.adjustmentBalance().requiredDisbands()
                : catalog.adjustmentBalance().availableBuilds();
        List<Slot> ordered = new ArrayList<>();
        if (removal) {
            state.board().locations().forEach((unit, location) -> {
                if (unit.owner() == power)
                    ordered.add(new Slot(location, unit.unitType(), List.of(new DisbandOrder(power, unit))));
            });
        } else if (quota > 0) {
            Map<Province, List<AdjustmentOrder>> sites = new TreeMap<>(Comparator.comparing(Enum::name));
            for (BuildOrder build : catalog.buildOptions())
                sites.computeIfAbsent(Province.canonical(build.location()), ignored -> new ArrayList<>()).add(build);
            sites.forEach((site, builds) -> {
                builds.sort(Comparator.comparing((AdjustmentOrder order) -> order.unitType().name())
                        .thenComparing(order -> ((BuildOrder) order).location().name()));
                ordered.add(new Slot(site, null, List.copyOf(builds)));
            });
        }
        ordered.sort(Comparator.comparing(slot -> slot.location().name()));
        this.slots = List.copyOf(ordered);
    }

    public String kind() { return removal ? "REMOVE" : "BUILD"; }

    public List<Decision> encode(Collection<? extends OrderForm> orders) {
        ActionCandidate action = new ActionCandidate(power, List.copyOf(orders), 0, ActionCandidate.Source.POLICY);
        var errors = new CatalogActionValidator().validate(state, action, catalog);
        if (!errors.isEmpty())
            throw new IllegalArgumentException("Invalid adjustment label: " + errors);
        long explicit = orders.stream().filter(o -> o instanceof BuildOrder || o instanceof WaiveOrder).count();
        if (!removal && explicit != quota)
            throw new IllegalArgumentException("Missing explicit build/waive submissions");
        Set<OrderForm> remaining = new HashSet<>(orders);
        remaining.removeIf(order -> order instanceof WaiveOrder);
        List<AdjustmentOrder> selected = new ArrayList<>();
        List<Decision> result = new ArrayList<>();
        for (int index = 0; index < slots.size(); index++) {
            List<Choice> choices = choices(index, selected);
            int label = -1;
            for (int choice = 0; choice < choices.size(); choice++)
                if (choices.get(choice).order().filter(remaining::contains).isPresent())
                    label = choice;
            if (label < 0 && choices.getFirst().order().isEmpty())
                label = 0;
            if (label < 0)
                throw new IllegalArgumentException("Label violates adjustment quota");
            Choice choice = choices.get(label);
            choice.order().ifPresent(order -> { selected.add(order); remaining.remove(order); });
            result.add(new Decision(choices.stream().map(Choice::features).toList(), label));
        }
        if (!remaining.isEmpty())
            throw new IllegalArgumentException("Unencoded adjustment submissions");
        return List.copyOf(result);
    }

    public ActionCandidate sample(ToDoubleFunction<List<Double>> score, RandomGenerator random) {
        Objects.requireNonNull(score);
        Objects.requireNonNull(random);
        List<AdjustmentOrder> selected = new ArrayList<>();
        double logProbability = 0;
        for (int index = 0; index < slots.size(); index++) {
            List<Choice> choices = choices(index, selected);
            double[] logits = choices.stream().mapToDouble(choice -> score.applyAsDouble(choice.features())).toArray();
            if (Arrays.stream(logits).anyMatch(value -> !Double.isFinite(value)))
                throw new IllegalArgumentException("Nonfinite adjustment logits");
            double max = Arrays.stream(logits).max().orElseThrow();
            double total = Arrays.stream(logits).map(value -> Math.exp(value - max)).sum();
            double draw = random.nextDouble() * total;
            int chosen = logits.length - 1;
            for (int i = 0; i < logits.length; i++) {
                draw -= Math.exp(logits[i] - max);
                if (draw < 0) { chosen = i; break; }
            }
            logProbability += logits[chosen] - max - Math.log(total);
            choices.get(chosen).order().ifPresent(selected::add);
        }
        if (!removal) {
            int unused = quota - selected.size();
            for (int i = 0; i < unused; i++) selected.add(new WaiveOrder(power));
        }
        ActionCandidate action = new ActionCandidate(power, selected, logProbability, ActionCandidate.Source.POLICY);
        var errors = new CatalogActionValidator().validate(state, action, catalog);
        if (!errors.isEmpty())
            throw new IllegalStateException("Adjustment decoder produced illegal action: " + errors);
        return action;
    }

    private List<Choice> choices(int index, List<AdjustmentOrder> selected) {
        Slot slot = slots.get(index);
        int remaining = quota - selected.size();
        List<Choice> choices = new ArrayList<>();
        if (!removal || remaining < slots.size() - index)
            choices.add(new Choice(Optional.empty(), features(slot, null, selected, index)));
        if (remaining > 0)
            for (AdjustmentOrder order : slot.orders())
                choices.add(new Choice(Optional.of(order), features(slot, order, selected, index)));
        if (choices.isEmpty())
            throw new IllegalStateException("Empty adjustment mask");
        return choices;
    }

    private List<Double> features(Slot slot, AdjustmentOrder order, List<AdjustmentOrder> selected, int index) {
        List<Double> values = new ArrayList<>();
        for (Nation nation : Nation.values()) {
            values.add(Collections.frequency(new ArrayList<>(state.board().owners().values()), nation) / 34.0);
            for (UnitType type : UnitType.values())
                values.add(state.board().locations().keySet().stream()
                        .filter(unit -> unit.owner() == nation && unit.unitType() == type).count() / 34.0);
        }
        for (Nation nation : Nation.values()) values.add(nation == power ? 1.0 : 0.0);
        values.add((state.moment().year() - 1901) / 100.0);
        values.add(quota / 34.0);
        values.add((quota - selected.size()) / 34.0);
        values.add((slots.size() - index) / 34.0);
        for (UnitType type : UnitType.values())
            values.add(selected.stream().filter(o -> o.unitType() == type).count() / 34.0);
        Province location = order instanceof BuildOrder build ? build.location() : slot.location();
        UnitType type = order instanceof BuildOrder build ? build.unitType() : slot.type();
        for (Province province : LOCATIONS) values.add(province == location ? 1.0 : 0.0);
        values.add(order == null ? 1.0 : 0.0);
        values.add(order instanceof BuildOrder && type == UnitType.ARMY ? 1.0 : 0.0);
        values.add(order instanceof BuildOrder && type == UnitType.FLEET ? 1.0 : 0.0);
        values.add(order instanceof DisbandOrder ? 1.0 : 0.0);
        values.add(type == UnitType.ARMY ? 1.0 : 0.0);
        values.add(type == UnitType.FLEET ? 1.0 : 0.0);
        for (Nation nation : Nation.values())
            values.add(state.board().owners().get(Province.canonical(location)) == nation ? 1.0 : 0.0);
        for (boolean friendly : new boolean[]{true, false})
            for (UnitType unitType : UnitType.values())
                values.add(state.board().locations().entrySet().stream()
                        .filter(entry -> (entry.getKey().owner() == power) == friendly
                                && entry.getKey().unitType() == unitType
                                && location.isAdjacentTo(entry.getValue())).count() / 34.0);
        for (UnitType unitType : UnitType.values())
            values.add(distance(location, unitType) / 81.0);
        if (values.size() != FEATURES.size())
            throw new IllegalStateException("Adjustment feature shape differs");
        return List.copyOf(values);
    }

    private int distance(Province start, UnitType type) {
        if (!OrderForms.isValidUnitLocation(type, start)) return 81;
        Set<Province> seen = EnumSet.of(start);
        List<Province> frontier = List.of(start);
        for (int distance = 0; !frontier.isEmpty(); distance++) {
            List<Province> next = new ArrayList<>();
            for (Province province : frontier) {
                if (province.supplyCenter && state.board().owners().get(Province.canonical(province)) != power)
                    return distance;
                for (Province target : OrderForms.potentialMoveDestinations(type, province))
                    if (province.isAdjacentTo(target) && seen.add(target)) next.add(target);
            }
            frontier = next;
        }
        return 81;
    }

    private static List<String> featureNames() {
        List<String> names = new ArrayList<>();
        for (Nation nation : Nation.values()) {
            names.add(nation + "_centers");
            for (UnitType type : UnitType.values()) names.add(nation + "_" + type);
        }
        for (Nation nation : Nation.values()) names.add("power_" + nation);
        names.addAll(List.of("year", "quota", "remaining_quota", "remaining_slots", "selected_ARMY", "selected_FLEET"));
        for (Province province : LOCATIONS) names.add("location_" + province);
        names.addAll(List.of("skip", "build_army", "build_fleet", "remove", "army", "fleet"));
        for (Nation nation : Nation.values()) names.add("center_owner_" + nation);
        names.addAll(List.of("adjacent_friendly_armies", "adjacent_friendly_fleets",
                "adjacent_enemy_armies", "adjacent_enemy_fleets", "army_center_distance", "fleet_center_distance"));
        return List.copyOf(names);
    }
}
