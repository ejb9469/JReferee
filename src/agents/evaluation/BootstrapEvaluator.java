package agents.evaluation;

import agents.execution.GameRunner;
import agents.generation.*;
import agents.simulation.Simulator;
import domain.Nation;
import game.*;
import misc.scoring.ScoringSystem;

import java.util.*;
import java.util.function.Function;

/**
 * Undiscounted finite-horizon values at the next movement decision.
 * Retreats and adjustments use uniform candidate sampling in this contract.
 */
public final class BootstrapEvaluator implements Evaluator {

    public static final String CONTRACT = "jreferee-movement-bootstrap-sos-v1";
    public static final String NAME = "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY";

    public record Observation(GameState state, Map<Nation, Double> values, String termination) {
        public Observation {
            Objects.requireNonNull(state, "state");
            values = Map.copyOf(values);
            if (!Set.of("CONTINUATION", "SOLO", "HORIZON").contains(termination))
                throw new IllegalArgumentException("Unknown bootstrap termination");
            checkValues(values);
        }
    }

    private final Evaluator leaf;
    private final Function<GameState, Game> factory;
    private final int lastYear, candidates;
    private final long seed;

    public BootstrapEvaluator(Evaluator leaf, Function<GameState, Game> factory,
                              int lastYear, int candidates, long seed) {
        this.leaf = Objects.requireNonNull(leaf, "leaf");
        this.factory = Objects.requireNonNull(factory, "factory");
        if (lastYear < 1902 || lastYear == Integer.MAX_VALUE || candidates < 1)
            throw new IllegalArgumentException("Invalid bootstrap horizon or auxiliary budget");
        this.lastYear = lastYear;
        this.candidates = candidates;
        this.seed = seed;
    }

    public BootstrapEvaluator(NeuralValueModel model, Function<GameState, Game> factory,
                              int lastYear, int candidates, long seed) {
        this(state -> model.predict(state.moment(), state.board()), factory, lastYear, candidates, seed);
        if (model.bootstrap().isEmpty() || model.bootstrap().orElseThrow().lastYear() != lastYear)
            throw new IllegalArgumentException("Bootstrap value horizon differs from the game");
    }

    @Override
    public Map<Nation, Double> evaluate(GameState state) {
        return observe(state).values();
    }

    public Observation observe(GameState state) {
        Objects.requireNonNull(state, "state");
        if (state.moment().year() > this.lastYear)
            throw new IllegalArgumentException("Bootstrap position exceeds the horizon");
        Game game = Objects.requireNonNull(this.factory.apply(state), "game");
        if (game.getSnapshot() != null || !game.snapshot().equals(state))
            throw new IllegalStateException("Bootstrap game differs from its input");
        Random random = new Random(this.seed);
        Simulator simulator = new Simulator();
        GameState current = state;
        while (!terminal(current, this.lastYear) && !(current instanceof GameState_Movement)) {
            GameState next = simulator.advance(game, auxiliary(current, this.candidates, random));
            if (next.moment().compareTo(current.moment()) <= 0 || next.moment().year() > this.lastYear)
                throw new IllegalStateException("Auxiliary transition exceeded its boundary");
            current = next;
        }
        if (terminal(current, this.lastYear))
            return new Observation(current,
                    new ScoringEvaluator(ScoringSystem.SUM_OF_SQUARES).evaluate(current),
                    GameRunner.solo(current) != null ? "SOLO" : "HORIZON");
        Map<Nation, Double> predicted = this.leaf.evaluate(current);
        checkValues(predicted);
        double mass = current.aliveNations().stream().mapToDouble(predicted::get).sum();
        if (!Double.isFinite(mass) || mass <= 0)
            throw new IllegalStateException("Value model assigns no mass to living powers");
        Map<Nation, Double> values = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            values.put(nation, current.aliveNations().contains(nation) ? predicted.get(nation) / mass : 0.0);
        return new Observation(current, values, "CONTINUATION");
    }

    public static boolean terminal(GameState state, int lastYear) {
        return !(state instanceof GameState_Retreats) && GameRunner.solo(state) != null
                || state instanceof GameState_Adjustments && state.moment().year() == lastYear;
    }

    public static Map<Nation, ActionCandidate> auxiliary(GameState state, int limit, Random random) {
        if (state instanceof GameState_Movement)
            throw new IllegalArgumentException("Auxiliary sampling requires retreats or adjustments");
        Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
        LegalOrderGenerator legal = new LegalOrderGenerator();
        UniformActionGenerator generator = new UniformActionGenerator();
        for (Nation nation : state.aliveNations()) {
            var candidates = generator.generate(
                    new ActionGenerationRequest(state, nation, limit, random.nextLong()),
                    legal.generate(state, nation));
            actions.put(nation, ActionDistribution.fromPriors(candidates).sample(random));
        }
        return Collections.unmodifiableMap(actions);
    }

    public static void checkValues(Map<Nation, Double> values) {
        if (values == null || !values.keySet().equals(EnumSet.allOf(Nation.class))
                || values.values().stream().anyMatch(value ->
                value == null || !Double.isFinite(value) || value < 0 || value > 1)
                || Math.abs(values.values().stream().mapToDouble(Double::doubleValue).sum() - 1) > 1e-9)
            throw new IllegalArgumentException("Expected seven normalized SoS values");
    }

}
