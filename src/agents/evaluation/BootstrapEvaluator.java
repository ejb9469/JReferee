package agents.evaluation;

import agents.execution.GameRunner;
import agents.generation.*;
import agents.simulation.Simulator;
import agents.policy.AdjustmentPolicy;
import agents.policy.AuxiliaryPolicy;
import domain.Nation;
import game.*;
import misc.scoring.ScoringSystem;

import java.util.*;
import java.util.function.Function;

/**
 * Values at the next movement, conditional on surviving its year-start draw.
 * Legacy callers retain uniform auxiliary sampling. Guided callers supply
 * frozen, per-seat adjustment policies; retreats retain their original sampler.
 */
public final class BootstrapEvaluator implements Evaluator {

    public static final String CONTRACT = "jreferee-movement-bootstrap-sos-v1";
    public static final String ENDING_CONTRACT = "jreferee-movement-bootstrap-sos-v2";
    public static final String NAME = "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY";
    public static final String GUIDED_NAME = "BOOTSTRAP_NEXT_MOVEMENT_LEARNED_ADJUSTMENTS_V1";

    public record Observation(GameState state, Map<Nation, Double> values, String termination,
                              double stoppingWeight, Map<Nation, Double> continuation) {
        public Observation {
            Objects.requireNonNull(state, "state");
            values = Map.copyOf(values);
            continuation = Map.copyOf(continuation);
            if (!Set.of("CONTINUATION", "SOLO", "HORIZON").contains(termination))
                throw new IllegalArgumentException("Unknown bootstrap termination");
            checkValues(values);
            if (!Double.isFinite(stoppingWeight) || stoppingWeight < 0 || stoppingWeight > 1)
                throw new IllegalArgumentException("Invalid stopping weight");
            if (termination.equals("CONTINUATION"))
                checkValues(continuation);
            else if (!continuation.isEmpty() || stoppingWeight != 1)
                throw new IllegalArgumentException("Terminal observations have no continuation");
        }
    }

    private final Evaluator leaf;
    private final Function<GameState, Game> factory;
    private final GameEnder gameEnder;
    private final int candidates;
    private final long seed;
    private final Map<Nation, AdjustmentPolicy> adjustments;

    public BootstrapEvaluator(Evaluator leaf, Function<GameState, Game> factory,
                              int lastYear, int candidates, long seed) {
        this(leaf, factory, GameEnder.fixed(lastYear), candidates, seed);
    }

    public BootstrapEvaluator(Evaluator leaf, Function<GameState, Game> factory,
                              GameEnder gameEnder, int candidates, long seed) {
        this(leaf, factory, gameEnder, candidates, seed, Map.of());
    }

    public BootstrapEvaluator(Evaluator leaf, Function<GameState, Game> factory,
                              GameEnder gameEnder, int candidates, long seed,
                              Map<Nation, AdjustmentPolicy> adjustments) {
        this.leaf = Objects.requireNonNull(leaf, "leaf");
        this.factory = Objects.requireNonNull(factory, "factory");
        if (candidates < 1)
            throw new IllegalArgumentException("Invalid bootstrap horizon or auxiliary budget");
        this.gameEnder = Objects.requireNonNull(gameEnder, "gameEnder");
        this.candidates = candidates;
        this.seed = seed;
        this.adjustments = Map.copyOf(adjustments);
    }

    public BootstrapEvaluator(NeuralValueModel model, Function<GameState, Game> factory,
                              int lastYear, int candidates, long seed) {
        this(model, factory, GameEnder.fixed(lastYear), candidates, seed);
    }

    public BootstrapEvaluator(NeuralValueModel model, Function<GameState, Game> factory,
                              GameEnder gameEnder, int candidates, long seed) {
        this(model, factory, gameEnder, candidates, seed, Map.of());
    }

    public BootstrapEvaluator(NeuralValueModel model, Function<GameState, Game> factory,
                              GameEnder gameEnder, int candidates, long seed,
                              Map<Nation, AdjustmentPolicy> adjustments) {
        this(state -> model.predict(state.moment(), state.board()), factory, gameEnder, candidates, seed, adjustments);
        if (model.bootstrap().isEmpty()
                || !model.bootstrap().orElseThrow().gameEnder().equals(gameEnder))
            throw new IllegalArgumentException("Bootstrap value ending rule differs from the game");
    }

    @Override
    public Map<Nation, Double> evaluate(GameState state) {
        return observe(state).values();
    }

    public Observation observe(GameState state) {
        Objects.requireNonNull(state, "state");
        this.gameEnder.checkYear(state.moment().year());
        Game game = Objects.requireNonNull(this.factory.apply(state), "game");
        if (game.getSnapshot() != null || !game.snapshot().equals(state))
            throw new IllegalStateException("Bootstrap game differs from its input");
        Random random = new Random(this.seed);
        Simulator simulator = new Simulator();
        GameState current = state;
        while (!this.gameEnder.terminal(current) && !(current instanceof GameState_Movement)) {
            GameState next = simulator.advance(game, AuxiliaryPolicy.sample(current, this.candidates, random, adjustments));
            this.gameEnder.checkYear(next.moment().year());
            if (next.moment().compareTo(current.moment()) <= 0)
                throw new IllegalStateException("Auxiliary transition exceeded its boundary");
            current = next;
        }
        if (this.gameEnder.terminal(current))
            return new Observation(current,
                    new ScoringEvaluator(ScoringSystem.SUM_OF_SQUARES).evaluate(current),
                    GameRunner.solo(current) != null ? "SOLO" : "HORIZON", 1, Map.of());
        Map<Nation, Double> predicted = this.leaf.evaluate(current);
        checkValues(predicted);
        double mass = current.aliveNations().stream().mapToDouble(predicted::get).sum();
        if (!Double.isFinite(mass) || mass <= 0)
            throw new IllegalStateException("Value model assigns no mass to living powers");
        Map<Nation, Double> values = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            values.put(nation, current.aliveNations().contains(nation) ? predicted.get(nation) / mass : 0.0);
        double weight = this.gameEnder.stoppingWeight(current.moment());
        Map<Nation, Double> expected = weight == 0 ? values : this.gameEnder.expectation(
                current.moment().year(), GameEnder.scores(current), values);
        return new Observation(current, expected, "CONTINUATION", weight, values);
    }

    public static boolean terminal(GameState state, int lastYear) {
        return GameEnder.fixed(lastYear).terminal(state);
    }

    public static Map<Nation, ActionCandidate> auxiliary(GameState state, int limit, Random random) {
        return AuxiliaryPolicy.sample(state, limit, random, Map.of());
    }

    public static void checkValues(Map<Nation, Double> values) {
        if (values == null || !values.keySet().equals(EnumSet.allOf(Nation.class))
                || values.values().stream().anyMatch(value ->
                value == null || !Double.isFinite(value) || value < 0 || value > 1)
                || Math.abs(values.values().stream().mapToDouble(Double::doubleValue).sum() - 1) > 1e-9)
            throw new IllegalArgumentException("Expected seven normalized SoS values");
    }

}