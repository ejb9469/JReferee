package agents.search;

import agents.encoding.NeuralSearchType;

import java.util.List;

/**
 * Fixed training populations from Appendix H of arXiv:2210.05492.
 */
public enum TrainingSearchProfile implements SearchProfile {

    LOW(3, 1e-4),
    HIGH(4, 1e-2);

    private final int id;
    private final LambdaDistribution population;

    TrainingSearchProfile(int id, double lower) {
        this.id = id;
        this.population = LambdaDistribution.uniform(lower, 1e-1);
    }

    @Override
    public LambdaDistribution population() {
        return this.population;
    }

    @Override
    public double agentLambda() {
        return this.population.values().getFirst();
    }

    @Override
    public TemperatureSchedule temperature() {
        return TemperatureSchedule.ADAPTIVE;
    }

    public NeuralSearchType encoding(double lambda) {
        if (!this.population.values().contains(lambda))
            throw new IllegalArgumentException("Lambda is outside the training population");
        // Zero-weight slots preserve the existing eleven-feature policy adapter.
        return new NeuralSearchType(this.id, 2, lambda,
                List.of(this.population.values().get(0), this.population.values().get(1), 1.0, 1.0),
                List.of(0.5, 0.5, 0.0, 0.0));
    }

}
