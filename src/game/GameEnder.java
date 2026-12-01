package game;

import domain.Nation;
import misc.scoring.ScoringSystem;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Ending rules and expected-value weights at a new year's boundary. */
public record GameEnder(Integer lastYear) {

    public static final String DIPLODOCUS = "DIPLODOCUS_V1";  // tricky way to make this class part-enum - using its null case
    public static final String RANDOM_DOMAIN = "jreferee-game-ending-v1";
    public static final int EMERGENCY_YEAR = 2000;

    public GameEnder {
        if (lastYear != null && (lastYear < 1901 || lastYear == Integer.MAX_VALUE))
            throw new IllegalArgumentException("Invalid fixed ending year");
    }

    public static GameEnder fixed(int year) {
        return new GameEnder(year);
    }

    public static GameEnder diplodocus() {
        return new GameEnder(null);
    }  // tricky way to make this class part-enum - using its null case

    public static GameEnder parse(String argument) {
        return ( DIPLODOCUS.equals(argument) ? diplodocus() : fixed(Integer.parseInt(argument)) );
    }

    public boolean stochastic() {
        return this.lastYear == null;
    }  // tricky way to make this class part-enum - using its null case

    public int fixedYear() {
        if (stochastic())
            throw new IllegalStateException("Stochastic games have no fixed ending year");
        return this.lastYear;
    }

    public Map<String, Object> specification() {
        return stochastic() ? Map.of("rule", DIPLODOCUS)
                : Map.of("rule", "FIXED_YEAR", "last_year", this.lastYear);
    }

    public static GameEnder from(Map<String, Object> specification) {
        if (specification.equals(Map.of("rule", DIPLODOCUS)))
            return diplodocus();
        if (!specification.keySet().equals(Set.of("rule", "last_year"))
                || !"FIXED_YEAR".equals(specification.get("rule")))
            throw new IllegalArgumentException("Unknown game ending rule");
        return fixed(Integer.parseInt(Objects.toString(specification.get("last_year"))));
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
        if (!(header.get("game_ender") instanceof Map<?, ?> specification)
                || !specification.equals(Map.of("rule", DIPLODOCUS)))
            throw new IllegalArgumentException("Unknown stochastic ending contract");
        return diplodocus();
    }

    public void checkYear(int year) {
        if (year < 1901 || year > (stochastic() ? EMERGENCY_YEAR : fixedYear()))
            throw new IllegalArgumentException("Game exceeded its execution boundary; no completed score is available");
    }

    public double stoppingWeight(int springYear) {
        if (springYear < 1901)
            throw new IllegalArgumentException("Year precedes the standard game");
        return !stochastic() || springYear < 1909 ? 0.0 : springYear < 1913 ? 0.2 : 0.4;
    }

    public double stoppingWeight(GameMoment moment) {
        return moment.gamePhase() == GamePhase.SPRING_MOVEMENT ? stoppingWeight(moment.year()) : 0.0;
    }

    public double continuationWeight(int springYear) {
        return 1.0 - stoppingWeight(springYear);
    }

    public boolean horizon(GameState state) {
        return !stochastic() && state instanceof GameState_Adjustments
                && state.moment().year() == fixedYear();
    }

    public boolean terminal(GameState state) {
        return !(state instanceof GameState_Retreats) && winner(state) != null || horizon(state);
    }

    public boolean ended(GameState state, long seed) {
        checkYear(state.moment().year());
        double weight = stoppingWeight(state.moment());
        return terminal(state) || weight > 0 && draw(seed, state.moment().year()) < weight;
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
        return Collections.unmodifiableMap(result);
    }

    public static Map<Nation, Integer> centers(GameState state) {
        Map<Nation, Integer> counts = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            counts.put(nation, 0);
        state.board().owners().values().forEach(nation -> counts.merge(nation, 1, Integer::sum));
        return Collections.unmodifiableMap(counts);
    }

    public static Nation winner(GameState state) {
        return centers(state).entrySet().stream().filter(entry -> entry.getValue() >= 18)
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    public static Map<Nation, Double> scores(GameState state) {
        return ScoringSystem.SUM_OF_SQUARES.rewards(centers(state));
    }

}