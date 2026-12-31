package agents.learning;

import agents.encoding.NeuralSearchType;
import agents.evaluation.*;
import agents.execution.AgentModels;
import agents.generation.*;
import agents.policy.MovementPolicy;
import agents.policy.AdjustmentPolicy;
import agents.search.*;
import agents.simulation.Simulator;
import domain.Nation;
import game.*;

import java.util.*;
import java.util.function.Function;

/**
 * One shared population solve, sampled-type policy labels, and fresh value backups.
 */
public final class PolicyValueSearch {

    public record Settings(int candidates, int iterations, int valueSamples,
                           int auxiliaryCandidates, double exploration, TrainingSearchProfile profile) {
        public Settings {
            Objects.requireNonNull(profile, "profile");
            if (candidates < 2 || candidates > PolicyActionGenerator.MAX_CANDIDATES
                    || iterations < 2 || valueSamples < 1 || valueSamples > 256
                    || auxiliaryCandidates < 1 || auxiliaryCandidates > 256
                    || !Double.isFinite(exploration) || exploration < 0 || exploration > 1)
                throw new IllegalArgumentException("Invalid policy/value search settings");
        }
    }

    public record Policy(NeuralSearchType type, ActionDistribution distribution,
                         int selected, boolean exploration) { }

    public record Sample(Map<Nation, Integer> actions, BootstrapEvaluator.Observation observation) {
        public Sample {
            actions = Map.copyOf(actions);
        }
    }

    public record Result(Map<Nation, Policy> policies, Map<Nation, ActionCandidate> actions,
                         Map<Nation, Double> values, List<Sample> samples) {
        public Result {
            policies = Map.copyOf(policies);
            actions = Map.copyOf(actions);
            values = Map.copyOf(values);
            samples = List.copyOf(samples);
            BootstrapEvaluator.checkValues(values);
        }
    }

    private final AgentModels models;
    private final NeuralValueModel value;
    private final Function<GameState, Game> factory;
    private final GameEnder gameEnder;
    private final Settings settings;
    private final Map<Nation, AdjustmentPolicy> adjustments;

    public PolicyValueSearch(AgentModels models, NeuralValueModel value,
                             Function<GameState, Game> factory, int lastYear, Settings settings) {
        this(models, value, factory, GameEnder.fixed(lastYear), settings);
    }

    public PolicyValueSearch(AgentModels models, NeuralValueModel value,
                             Function<GameState, Game> factory, GameEnder gameEnder, Settings settings) {
        this(models, value, factory, gameEnder, settings, Map.of());
    }

    public PolicyValueSearch(AgentModels models, NeuralValueModel value,
                             Function<GameState, Game> factory, GameEnder gameEnder, Settings settings,
                             Map<Nation, AdjustmentPolicy> adjustments) {
        this.models = Objects.requireNonNull(models, "models");
        this.value = Objects.requireNonNull(value, "value");
        this.factory = Objects.requireNonNull(factory, "factory");
        this.gameEnder = Objects.requireNonNull(gameEnder, "gameEnder");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.adjustments = Map.copyOf(adjustments);
        if (models.proposal().isEmpty())
            throw new IllegalArgumentException("Learning requires a proposal model");
        new BootstrapEvaluator(value, factory, gameEnder, settings.auxiliaryCandidates(), 0);
    }

    public Result search(GameState_Movement state, long seed) {
        this.gameEnder.checkYear(state.moment().year());
        if (this.gameEnder.terminal(state))
            throw new IllegalArgumentException("Learning root is terminal or outside the horizon");
        Random generation = new Random(seed);
        Random selection = new Random(seed ^ 0x6A09E667F3BCC909L);
        Random backup = new Random(seed ^ 0xBB67AE8584CAA73BL);
        Map<Nation, NeuralSearchType> types = new EnumMap<>(Nation.class);
        Map<Nation, List<ActionCandidate>> pools = new EnumMap<>(Nation.class);
        LegalOrderGenerator legal = new LegalOrderGenerator();
        for (Nation nation : state.aliveNations()) {
            NeuralSearchType type = this.settings.profile().encoding(
                    this.settings.profile().population().sample(generation));
            types.put(nation, type);
            MovementPolicy proposal = this.models.proposalFor(state, PolicyOutput.AVERAGE);
            ActionGenerator generator = new HybridActionGenerator(
                    new CoherentPolicyActionGenerator(proposal, this.models.anchor()),
                    new PlausibleActionGenerator(), this.models.anchor(), new UniformActionGenerator());
            pools.put(nation, generator.generate(new ActionGenerationRequest(
                    state, nation, this.settings.candidates(), generation.nextLong()), legal.generate(state, nation)));
        }
        Game game = this.factory.apply(state);
        var evaluator = new BootstrapEvaluator(this.value, this.factory, this.gameEnder,
                this.settings.auxiliaryCandidates(), seed ^ 0x3C6EF372FE94F82BL, adjustments);
        var solver = this.settings.profile().solver(evaluator, new UniformActionGenerator(),
                this.settings.candidates(), this.settings.iterations(), generation.nextLong(), PolicyOutput.AVERAGE);
        JointSearchResult solved = solver.solve(game, pools);
        Map<Nation, Policy> policies = new EnumMap<>(Nation.class);
        Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
        for (Nation nation : state.aliveNations()) {
            ActionDistribution distribution = solved.policy(nation, types.get(nation).playingLambda());
            boolean explore = selection.nextDouble() < this.settings.exploration();
            ActionCandidate action = explore ? pools.get(nation).get(selection.nextInt(pools.get(nation).size()))
                    : distribution.sample(selection);
            policies.put(nation, new Policy(types.get(nation), distribution,
                    distribution.candidates().indexOf(action), explore));
            actions.put(nation, action);
        }
        Map<Nation, Double> values = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            values.put(nation, 0.0);
        List<Sample> samples = new ArrayList<>();
        Simulator simulator = new Simulator();
        for (int index = 0; index < this.settings.valueSamples(); index++) {
            Map<Nation, ActionCandidate> joint = new EnumMap<>(Nation.class);
            Map<Nation, Integer> indices = new EnumMap<>(Nation.class);
            for (Nation nation : state.aliveNations()) {
                ActionCandidate action = solved.populationPolicies().get(nation).sample(backup);
                joint.put(nation, action);
                indices.put(nation, pools.get(nation).indexOf(action));
            }
            GameState successor = simulator.peek(game, joint);
            var observation = new BootstrapEvaluator(this.value, this.factory, this.gameEnder,
                    this.settings.auxiliaryCandidates(), backup.nextLong(), adjustments).observe(successor);
            samples.add(new Sample(indices, observation));
            for (Nation nation : Nation.values())
                values.merge(nation, observation.values().get(nation) / this.settings.valueSamples(), Double::sum);
        }
        if (!game.snapshot().equals(state) || game.getSnapshot() != null || !game.processorHistory().isEmpty())
            throw new IllegalStateException("Learning search changed its simulation root");
        return new Result(policies, actions, values, samples);
    }

}