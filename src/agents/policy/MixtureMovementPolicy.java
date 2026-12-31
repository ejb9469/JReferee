package agents.policy;

import agents.encoding.MovementInput;

import java.util.*;

/** A mixture over complete actions, with posterior type weights at each prefix. */
public final class MixtureMovementPolicy implements MovementPolicy {

    private final List<MovementPolicy> components;
    private final double[] logWeights;

    public MixtureMovementPolicy(List<MovementPolicy> components, List<Double> weights) {
        this.components = List.copyOf(components);
        weights = List.copyOf(weights);
        if (components.isEmpty() || components.size() != weights.size()
                || weights.stream().anyMatch(weight -> !Double.isFinite(weight) || weight <= 0 || weight > 1)
                || Math.abs(weights.stream().mapToDouble(Double::doubleValue).sum() - 1) > 1e-10)
            throw new IllegalArgumentException("Expected positive normalized mixture weights");
        this.logWeights = weights.stream().mapToDouble(Math::log).toArray();
    }

    @Override
    public Prepared prepare(MovementInput input) {
        Objects.requireNonNull(input, "input");
        List<Prepared> prepared = components.stream().map(policy -> policy.prepare(input)).toList();
        return new Prepared() {
            @Override public MovementInput input() { return input; }

            @Override
            public Decoder decoder() {
                return new MixtureDecoder(prepared.stream().map(Prepared::decoder).toList(),
                        logWeights, input.slots().size());
            }

            @Override
            public double[] logProbabilities(List<Integer> prefix) {
                input.requirePrefix(prefix);
                Decoder decoder = decoder();
                for (int option : prefix)
                    decoder = decoder.advance(option);
                return decoder.logProbabilities();
            }

            @Override
            public double logProbability(List<Integer> action) {
                input.requireAction(action);
                double[] scores = logWeights.clone();
                for (int type = 0; type < scores.length; type++)
                    scores[type] += prepared.get(type).logProbability(action);
                return Math.min(0, logSum(scores));
            }
        };
    }

    private record MixtureDecoder(List<Decoder> components, double[] weights, int remaining) implements Decoder {
        private MixtureDecoder {
            components = List.copyOf(components);
            weights = weights.clone();
        }

        private List<double[]> probabilities() {
            if (remaining == 0)
                throw new IllegalArgumentException("The action is already complete");
            List<double[]> values = components.stream().map(Decoder::logProbabilities).toList();
            int options = values.getFirst().length;
            values.forEach(value -> MovementPolicy.requireDistribution(value, options));
            return values;
        }

        @Override
        public double[] logProbabilities() {
            List<double[]> values = probabilities();
            double[] result = new double[values.getFirst().length];
            double[] terms = new double[weights.length];
            for (int option = 0; option < result.length; option++) {
                for (int type = 0; type < terms.length; type++)
                    terms[type] = weights[type] + values.get(type)[option];
                result[option] = Math.min(0, logSum(terms));
            }
            MovementPolicy.requireDistribution(result, result.length);
            return result;
        }

        @Override
        public Decoder advance(int option) {
            List<double[]> values = probabilities();
            if (option < 0 || option >= values.getFirst().length)
                throw new IllegalArgumentException("Invalid mixture option index");
            double[] posterior = weights.clone();
            for (int type = 0; type < posterior.length; type++)
                posterior[type] += values.get(type)[option];
            double normalizer = logSum(posterior);
            if (!Double.isFinite(normalizer))
                throw new IllegalArgumentException("Prefix has zero probability under every mixture component");
            for (int type = 0; type < posterior.length; type++)
                posterior[type] -= normalizer;
            return new MixtureDecoder(components.stream().map(decoder -> decoder.advance(option)).toList(),
                    posterior, remaining - 1);
        }
    }

    private static double logSum(double[] values) {
        double maximum = Arrays.stream(values).max().orElseThrow();
        if (maximum == Double.NEGATIVE_INFINITY)
            return maximum;
        if (!Double.isFinite(maximum))
            throw new IllegalArgumentException("Nonfinite mixture probability");
        double sum = 0;
        for (double value : values)
            sum += Math.exp(value - maximum);
        return maximum + Math.log(sum);
    }
}
