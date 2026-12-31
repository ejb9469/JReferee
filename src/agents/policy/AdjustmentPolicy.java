package agents.policy;

import agents.encoding.AdjustmentEncoding;
import agents.generation.ActionCandidate;
import domain.Nation;
import game.GameState_Adjustments;
import io.Fingerprints;
import io.training.ValueDatasetJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.random.RandomGenerator;

/** Frozen supervised adjustment scorer; legal masks are supplied by the engine. */
public final class AdjustmentPolicy {
    public static final String SCHEMA = "jreferee-adjustment-policy-v1";
    public static final String SAMPLING = "CANONICAL_MASKED_ADJUSTMENTS_V1";
    private final String sha256;
    private final double[][] input;
    private final double[] bias, output;
    private final double outputBias;

    private AdjustmentPolicy(Map<String, Object> model, String sha256) {
        if (!SCHEMA.equals(model.get("schema")) || !AdjustmentEncoding.FEATURES.equals(model.get("feature_names"))
                || ValueDatasetJson.count(model, "split_seed") != 7
                || !ValueDatasetJson.text(model, "dataset_sha256").matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Incompatible adjustment model");
        int hidden = Math.toIntExact(ValueDatasetJson.count(model, "hidden"));
        if (hidden < 16 || hidden > 128) throw new IllegalArgumentException("Invalid adjustment hidden size");
        this.sha256 = sha256;
        if (!(model.get("input_weight") instanceof List<?> rows) || rows.size() != hidden)
            throw new IllegalArgumentException("Invalid adjustment input weights");
        this.input = rows.stream().map(row -> vector(row, AdjustmentEncoding.FEATURES.size())).toArray(double[][]::new);
        this.bias = vector(model.get("input_bias"), hidden);
        this.output = vector(model.get("output_weight"), hidden);
        this.outputBias = number(model.get("output_bias"));
    }

    public static AdjustmentPolicy load(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Symlinked adjustment model");
        byte[] bytes;
        try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(4 * 1024 * 1024 + 1); }
        if (bytes.length > 4 * 1024 * 1024) throw new IOException("Oversized adjustment model");
        return new AdjustmentPolicy(ValueDatasetJson.parse(new String(bytes, StandardCharsets.UTF_8)),
                Fingerprints.sha256Hex(bytes));
    }

    public double score(List<Double> features) {
        if (features.size() != AdjustmentEncoding.FEATURES.size())
            throw new IllegalArgumentException("Adjustment feature size differs");
        double result = outputBias;
        for (int row = 0; row < input.length; row++) {
            double value = bias[row];
            for (int column = 0; column < features.size(); column++)
                value += input[row][column] * number(features.get(column));
            result += output[row] * Math.tanh(value);
        }
        if (!Double.isFinite(result)) throw new IllegalArgumentException("Nonfinite adjustment prediction");
        return result;
    }

    public ActionCandidate sample(GameState_Adjustments state, Nation power, RandomGenerator random) {
        return new AdjustmentEncoding(state, power).sample(this::score, random);
    }

    public String sha256() { return sha256; }
    public Map<String, Object> identity() {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("schema", SCHEMA);
        identity.put("sha256", sha256);
        identity.put("sampling", SAMPLING);
        return Collections.unmodifiableMap(identity);
    }
    @Override public String toString() { return identity().toString(); }

    private static double[] vector(Object value, int size) {
        if (!(value instanceof List<?> values) || values.size() != size)
            throw new IllegalArgumentException("Adjustment tensor shape differs");
        return values.stream().mapToDouble(AdjustmentPolicy::number).toArray();
    }

    private static double number(Object value) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))
            throw new IllegalArgumentException("Nonfinite adjustment parameter or feature");
        return number.doubleValue();
    }
}
