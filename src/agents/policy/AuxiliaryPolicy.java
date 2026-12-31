package agents.policy;

import agents.generation.*;
import domain.Nation;
import game.*;

import java.util.*;

/** Shared continuation sampler, with legacy retreat sampling preserved. */
public final class AuxiliaryPolicy {
    private AuxiliaryPolicy() { }

    public static Map<Nation, ActionCandidate> sample(GameState state, int candidates, Random random,
                                                      Map<Nation, AdjustmentPolicy> adjustments) {
        if (state instanceof GameState_Movement)
            throw new IllegalArgumentException("Auxiliary sampling requires retreats or adjustments");
        Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
        LegalOrderGenerator legal = new LegalOrderGenerator();
        UniformActionGenerator generator = new UniformActionGenerator();
        for (Nation power : state.aliveNations()) {
            if (state instanceof GameState_Adjustments winter && adjustments.containsKey(power)) {
                actions.put(power, adjustments.get(power).sample(winter, power, random));
            } else {
                var pool = generator.generate(new ActionGenerationRequest(state, power, candidates, random.nextLong()),
                        legal.generate(state, power));
                actions.put(power, ActionDistribution.fromPriors(pool).sample(random));
            }
        }
        return Collections.unmodifiableMap(actions);
    }

    public static Map<Nation, AdjustmentPolicy> all(AdjustmentPolicy policy) {
        Map<Nation, AdjustmentPolicy> result = new EnumMap<>(Nation.class);
        for (Nation power : Nation.values()) result.put(power, policy);
        return Collections.unmodifiableMap(result);
    }
}
