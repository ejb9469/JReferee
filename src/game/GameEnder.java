package game;

import domain.Constants;

import domain.GamePhase;
import domain.Nation;
import misc.scoring.ScoringSystem;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Fixed winter limits or piecewise-constant stopping probabilities at spring boundaries. */
public record GameEnder(Integer lastYear, NavigableMap<Integer, Double> stoppingWeights) {

    public static final String DIPLODOCUS = "DIPLODOCUS_V1";
    public static final String SCHEDULE = "YEAR_START_SCHEDULE_V1";
    public static final String RANDOM_DOMAIN = "jreferee-game-ending-v1";

    public static final int EMERGENCY_YEAR = 2000;

    private static final Map<Integer, Double> DIPLODOCUS_WEIGHTS = Map.of(1909, 0.2, 1913, 0.4);

    public GameEnder {
        if (lastYear != null && (lastYear < Constants.STARTING_YEAR || lastYear == Integer.MAX_VALUE))
            throw new IllegalArgumentException("Invalid fixed ending year");
        TreeMap<Integer, Double> checked = new TreeMap<>(Objects.requireNonNull(stoppingWeights, "stoppingWeights"));
        if (lastYear == null ? checked.isEmpty() : !checked.isEmpty())
            throw new IllegalArgumentException("Choose a fixed year or a nonempty stopping schedule");
        for (var entry : checked.entrySet()) {
            double weight = Objects.requireNonNull(entry.getValue(), "stopping weight");
            if (entry.getKey() < Constants.STARTING_YEAR || entry.getKey() > EMERGENCY_YEAR
                    || !Double.isFinite(weight) || weight < 0 || weight > 1)
                throw new IllegalArgumentException("Invalid year or stopping probability");
        }
        stoppingWeights = Collections.unmodifiableNavigableMap(checked);
    }

    public GameEnder(int lastYear) {
        this(lastYear, Collections.emptyNavigableMap());
    }

    public static GameEnder fixed(int year) {
        return ( new GameEnder(year) );
    }

    public static GameEnder stochastic(Map<Integer, Double> stoppingWeights) {
        return ( new GameEnder(null, new TreeMap<>(stoppingWeights)) );
    }  // tricky way to make this class part-enum - using its null case

    public static GameEnder diplodocus() {
        return stochastic(DIPLODOCUS_WEIGHTS);
    }  // tricky way to make this class part-enum - using its null case

    public static GameEnder parse(String argument) {
        if (DIPLODOCUS.equals(argument))
            return diplodocus();
        if (!argument.startsWith(SCHEDULE + ":"))
            return fixed(Integer.parseInt(argument));
        Map<Integer, Double> weights = new TreeMap<>();
        for (String item : argument.substring(SCHEDULE.length() + 1).split(",", -1)) {
            String[] pair = item.split("=", -1);
            if (pair.length != 2 || weights.putIfAbsent(Integer.parseInt(pair[0]),
                    Double.parseDouble(pair[1])) != null)
                throw new IllegalArgumentException("Invalid or duplicate stopping schedule entry");
        }
        return stochastic(weights);
    }

    public String argument() {
        if (!stochastic())
            return Integer.toString(fixedYear());
        if (this.stoppingWeights.equals(DIPLODOCUS_WEIGHTS))
            return DIPLODOCUS;
        return ( SCHEDULE + ":" + String.join(",", this.stoppingWeights.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue()).toList()) );
    }

    public boolean stochastic() {
        return ( this.lastYear == null );
    }

    public int fixedYear() {
        if (stochastic())
            throw new IllegalStateException("Stochastic games have no fixed ending year");
        return this.lastYear;
    }

    public Map<String, Object> specification() {
        if (!stochastic())
            return Map.of("rule", "FIXED_YEAR", "last_year", this.lastYear);
        if (this.stoppingWeights.equals(DIPLODOCUS_WEIGHTS))
            return Map.of("rule", DIPLODOCUS);
        Map<String, Double> weights = new LinkedHashMap<>();
        this.stoppingWeights.forEach((year, weight) -> weights.put(year.toString(), weight));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rule", SCHEDULE);
        result.put("stopping_weights", Collections.unmodifiableMap(weights));
        return ( Collections.unmodifiableMap(result) );
    }

    public static GameEnder from(Map<?, ?> specification) {
        if (specification.equals(Map.of("rule", DIPLODOCUS)))
            return diplodocus();
        if (specification.keySet().equals(Set.of("rule", "stopping_weights"))
                && SCHEDULE.equals(specification.get("rule"))
                && specification.get("stopping_weights") instanceof Map<?, ?> entries) {
            Map<Integer, Double> weights = new TreeMap<>();
            for (var entry : entries.entrySet()) {
                if (!(entry.getKey() instanceof String year) || !year.matches("[1-9][0-9]{3}")
                        || !(entry.getValue() instanceof Number weight))
                    throw new IllegalArgumentException("Invalid stopping year key");
                weights.put(Integer.parseInt(year), weight.doubleValue());
            }
            return stochastic(weights);
        }
        if (!specification.keySet().equals(Set.of("rule", "last_year"))
                || !"FIXED_YEAR".equals(specification.get("rule")))
            throw new IllegalArgumentException("Unknown game ending rule");
        return ( fixed(Integer.parseInt(Objects.toString(specification.get("last_year")))) );
    }

    /** Fixed-year headers retain their original serialized representation. */
    public Map<String, Object> fields() {
        return stochastic() ? Map.of("game_ender", specification()) : Map.of("last_year", this.lastYear);
    }

    public static GameEnder fromFields(Map<String, Object> header) {
        if (header.containsKey("last_year") == header.containsKey("game_ender"))
            throw new IllegalArgumentException("Expected exactly one ending contract");
        if (header.containsKey("last_year"))
            return fixed(Integer.parseInt(Objects.toString(header.get("last_year"))));
        if (!(header.get("game_ender") instanceof Map<?, ?> specification))
            throw new IllegalArgumentException("Missing stochastic ending contract");
        GameEnder ender = from(specification);
        if (!ender.stochastic())
            throw new IllegalArgumentException("Fixed-year headers must use last_year");
        return ender;
    }

    public void checkYear(int year) {
        if (year < Constants.STARTING_YEAR || year > (stochastic() ? EMERGENCY_YEAR : fixedYear()))
            throw new IllegalArgumentException("Game exceeded its execution boundary; no completed score is available");
    }

    public double stoppingWeight(int springYear) {
        if (springYear < Constants.STARTING_YEAR)
            throw new IllegalArgumentException("Year precedes the standard game");
        var entry = this.stoppingWeights.floorEntry(springYear);
        return entry == null ? 0.0 : entry.getValue();
    }

    public double stoppingWeight(GameMoment moment) {
        return ( moment.gamePhase() == GamePhase.SPRING_MOVEMENT ? stoppingWeight(moment.year()) : 0.0 );
    }

    public double continuationWeight(int springYear) {
        return ( 1.0 - stoppingWeight(springYear) );
    }

    public boolean horizon(GameState state) {
        return ( !stochastic() && state instanceof GameState_Adjustments
                && state.moment().year() == fixedYear() );
    }

    public boolean terminal(GameState state) {
        return !(state instanceof GameState_Retreats) && winner(state) != null || horizon(state);
    }

    /** Terminal outcomes take precedence over year-stop draws. */
    public boolean ended(GameState state, long seed) {
        checkYear(state.moment().year());
        if (terminal(state))
            return true;
        double weight = stoppingWeight(state.moment());
        return ( weight > 0 && draw(seed, state.moment().year()) < weight );
    }

    /** A separate keyed draw is independent of searches, phase skips and execution order. */
    public static double draw(long gameSeed, int year) {
        try {
            byte[] key = (RANDOM_DOMAIN + ":" + gameSeed + ":" + year).getBytes(StandardCharsets.US_ASCII);
            long bits = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(key)).getLong();
            return (bits >>> 11) * 0x1.0p-53;
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public Map<Nation, Double> expectation(
            int springYear, Map<Nation, Double> stopped, Map<Nation, Double> continued
    ) {
        double weight = stoppingWeight(springYear);
        Map<Nation, Double> result = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values()) {
            double a = Objects.requireNonNull(stopped.get(nation));
            double b = Objects.requireNonNull(continued.get(nation));
            if (!Double.isFinite(a) || !Double.isFinite(b))
                throw new IllegalArgumentException("Nonfinite ending value");
            result.put(nation, weight * a + (1.0 - weight) * b);
        }
        return ( Collections.unmodifiableMap(result) );
    }

    public static Map<Nation, Integer> centers(GameState state) {
        Map<Nation, Integer> counts = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            counts.put(nation, 0);
        state.board().owners().values().forEach(nation -> counts.merge(nation, 1, Integer::sum));
        return ( Collections.unmodifiableMap(counts) );
    }

    public static Nation winner(GameState state) {
        return ( centers(state).entrySet().stream().filter(entry -> entry.getValue() >= Constants.SOLO_SUPPLY_CENTERS)
                .map(Map.Entry::getKey).findFirst().orElse(null) );
    }

    public static Map<Nation, Double> scores(GameState state) {
        return ( ScoringSystem.SUM_OF_SQUARES.rewards(centers(state)) );
    }

}