package agents.evaluation;

import agents.generation.ActionGenerator;
import domain.Nation;
import game.*;
import misc.scoring.ScoringSystem;
import performance.PerformanceStats;

import java.util.*;
import java.util.function.Function;

/**
 * Existing year-end continuations with a neural non-terminal winter leaf.
 * The ending rule weights each crossed year boundary; terminal values use exact SoS.
 */
public final class NeuralRolloutEvaluator implements Evaluator {

    private final NeuralValueModel model;
    private final GameEnder gameEnder;
    private final RolloutEvaluator rollout;
    private final PerformanceStats timings;
    private final ScoringEvaluator scoring =
            new ScoringEvaluator(ScoringSystem.SUM_OF_SQUARES);

    public NeuralRolloutEvaluator(
            NeuralValueModel model,
            int lastYear,
            ActionGenerator generator,
            Function<GameState, Game> gameFactory,
            int rolloutCount,
            int candidateLimit,
            long seed
    ) {

        this(model, lastYear, generator, gameFactory, rolloutCount, candidateLimit, seed,
                new PerformanceStats(false));

    }

    public NeuralRolloutEvaluator(
            NeuralValueModel model,
            int lastYear,
            ActionGenerator generator,
            Function<GameState, Game> gameFactory,
            int rolloutCount,
            int candidateLimit,
            long seed,
            PerformanceStats timings
    ) {
        this(model, GameEnder.fixed(lastYear), generator, gameFactory, rolloutCount, candidateLimit, seed, timings);
    }

    public NeuralRolloutEvaluator(
            NeuralValueModel model, GameEnder gameEnder, ActionGenerator generator,
            Function<GameState, Game> gameFactory, int rolloutCount, int candidateLimit,
            long seed, PerformanceStats timings
    ) {

        this.model = Objects.requireNonNull(model, "model");
        this.timings = Objects.requireNonNull(timings, "timings");
        this.gameEnder = Objects.requireNonNull(gameEnder, "gameEnder");
        this.rollout = new RolloutEvaluator(this::leaf, generator, gameFactory,
                rolloutCount, candidateLimit, seed, this.timings);

    }

    @Override
    public Map<Nation, Double> evaluate(GameState state) {

        Objects.requireNonNull(state, "state");
        this.gameEnder.checkYear(state.moment().year());
        if (this.gameEnder.terminal(state))
            return this.scoring.evaluate(state);
        Map<Nation, Double> continued = this.rollout.evaluate(state);
        return this.gameEnder.stoppingWeight(state.moment()) == 0 ? continued
                : this.gameEnder.expectation(state.moment().year(), this.scoring.evaluate(state), continued);

    }

    private Map<Nation, Double> leaf(GameState state) {

        if (!(state instanceof GameState_Adjustments))
            throw new IllegalStateException("Neural rollout leaf must be a completed Fall turn");
        if (this.gameEnder.terminal(state))
            return this.scoring.evaluate(state);
        try (var timing = this.timings.measure("neural value inference")) {
            Map<Nation, Double> continued = this.model.predict(state.moment(), state.board());
            return this.gameEnder.stochastic() ? this.gameEnder.expectation(
                    state.moment().year() + 1, this.scoring.evaluate(state), continued) : continued;
        }

    }

}