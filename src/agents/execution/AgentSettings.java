package agents.execution;

import agents.evaluation.*;
import agents.encoding.MovementEncoding;
import agents.generation.*;
import agents.policy.GruMovementPolicy;
import agents.policy.MovementPolicy;
import agents.policy.AdjustmentPolicy;
import agents.search.*;
import domain.Nation;
import game.Game;
import game.GameState;
import game.GameState_Movement;
import game.GameState_Adjustments;
import misc.scoring.ScoringSystem;
import performance.AgentPerformance;

import java.util.*;
import java.util.function.Function;

/**
 * Root proposals, continuation policy and optional neural winter values.
 * Existing constructors retain the original stop-now scoring leaf.
 */
public record AgentSettings(
        Method method, int candidateLimit, int iterations,
        int rolloutCount, int rolloutLimit, PolicyOutput output,
        Generator rootGenerator, Generator rolloutGenerator,
        Optional<AgentModels> models, Optional<NeuralValueModel> valueModel,
        Optional<AdjustmentPolicy> adjustmentPolicy
) {

    public enum Method { PRIOR, BEST_RESPONSE, DIL_PIKL }

    public enum Generator {
        UNIFORM, PLAUSIBLE, COHERENT_GRU_HYBRID;

        public ActionGenerator create() {
            return switch (this) {
                case UNIFORM -> new UniformActionGenerator();
                case PLAUSIBLE -> new PlausibleActionGenerator();
                case COHERENT_GRU_HYBRID -> throw new IllegalArgumentException(
                        "Coherent hybrid requires root models; use AgentSettings.createRootGenerator()");
            };
        }
    }

    public AgentSettings {

        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(rootGenerator, "rootGenerator");
        Objects.requireNonNull(rolloutGenerator, "rolloutGenerator");
        Objects.requireNonNull(models, "models");
        Objects.requireNonNull(valueModel, "valueModel");
        Objects.requireNonNull(adjustmentPolicy, "adjustmentPolicy");
        if (adjustmentPolicy.isPresent() && method != Method.PRIOR
                && valueModel.flatMap(NeuralValueModel::bootstrap).isEmpty())
            throw new IllegalArgumentException("Adjustment guidance requires a bootstrap evaluator or PRIOR");
        if (candidateLimit < 1 || iterations < 1 || rolloutCount < 1 || rolloutLimit < 1)
            throw new IllegalArgumentException("Agent budgets must be at least 1");
        if (valueModel.isPresent() && method == Method.PRIOR)
            throw new IllegalArgumentException("PRIOR does not use a value evaluator");
        if (valueModel.flatMap(NeuralValueModel::bootstrap).isPresent()
                && (method != Method.DIL_PIKL || rolloutGenerator != Generator.UNIFORM || rolloutCount != 1))
            throw new IllegalArgumentException("Bootstrap agents require DiL search and the uniform auxiliary base sampler");
        if (rolloutGenerator == Generator.COHERENT_GRU_HYBRID)
            throw new IllegalArgumentException(
                    "Learned generation is movement-root only; rollouts must be UNIFORM or PLAUSIBLE");
        if (rootGenerator == Generator.COHERENT_GRU_HYBRID) {
            if (models.isEmpty() || models.orElseThrow().proposal().isEmpty())
                throw new IllegalArgumentException(
                        "Coherent hybrid requires both a frozen anchor and a proposal model");
            if (candidateLimit > PolicyActionGenerator.MAX_CANDIDATES)
                throw new IllegalArgumentException("Coherent hybrid supports at most "
                        + PolicyActionGenerator.MAX_CANDIDATES + " candidates");
            if (models.orElseThrow().proposal().orElseThrow() instanceof GruMovementPolicy gru
                    && gru.typeConditioned() && method != Method.DIL_PIKL)
                throw new IllegalArgumentException("Typed proposals require an explicit DiL search profile");
        } else if (models.isPresent() && models.orElseThrow().proposal().isPresent()) {
            throw new IllegalArgumentException("A proposal model requires COHERENT_GRU_HYBRID root generation");
        }

    }

    public AgentSettings(
            Method method, int candidateLimit, int iterations, int rolloutCount, int rolloutLimit,
            PolicyOutput output, Generator rootGenerator, Generator rolloutGenerator,
            Optional<AgentModels> models, Optional<NeuralValueModel> valueModel
    ) {
        this(method, candidateLimit, iterations, rolloutCount, rolloutLimit, output,
                rootGenerator, rolloutGenerator, models, valueModel, Optional.empty());
    }

    public AgentSettings withAdjustmentPolicy(AdjustmentPolicy policy) {
        return new AgentSettings(method, candidateLimit, iterations, rolloutCount, rolloutLimit, output,
                rootGenerator, rolloutGenerator, models, valueModel, Optional.of(policy));
    }

    public AgentSettings(
            Method method, int candidateLimit, int iterations,
            int rolloutCount, int rolloutLimit, PolicyOutput output,
            Generator rootGenerator, Generator rolloutGenerator, Optional<AgentModels> models
    ) {
        this(method, candidateLimit, iterations, rolloutCount, rolloutLimit, output,
                rootGenerator, rolloutGenerator, models, Optional.empty());
    }

    public AgentSettings(
            Method method, int candidateLimit, int iterations,
            int rolloutCount, int rolloutLimit, PolicyOutput output,
            Generator rootGenerator, Generator rolloutGenerator
    ) {
        this(method, candidateLimit, iterations, rolloutCount, rolloutLimit, output,
                rootGenerator, rolloutGenerator, Optional.empty());
    }

    public AgentSettings(
            Method method, int candidateLimit, int iterations,
            int rolloutCount, int rolloutLimit, PolicyOutput output
    ) {
        this(method, candidateLimit, iterations, rolloutCount, rolloutLimit, output,
                Generator.UNIFORM, Generator.UNIFORM);
    }

    public static AgentSettings paper(int candidateLimit, int iterations) {
        return new AgentSettings(Method.DIL_PIKL, candidateLimit, iterations,
                1, candidateLimit, PolicyOutput.AVERAGE);
    }

    public AgentSettings withValueModel(NeuralValueModel model) {
        return new AgentSettings(this.method, this.candidateLimit, this.iterations,
                this.rolloutCount, this.rolloutLimit, this.output,
                this.rootGenerator, this.rolloutGenerator, this.models,
                Optional.of(Objects.requireNonNull(model, "model")), this.adjustmentPolicy);
    }

    public boolean priorPhase(GameState state) {
        return this.method == Method.PRIOR
                || this.valueModel.flatMap(NeuralValueModel::bootstrap).isPresent()
                && !(state instanceof GameState_Movement);
    }

    public Evaluator createEvaluator(GameRunner.Options options, long seed) {

        return createEvaluator(options, seed, AgentPerformance.disabled());

    }

    private Evaluator createEvaluator(
            GameRunner.Options options, long seed, AgentPerformance performance
    ) {

        Objects.requireNonNull(options, "options");
        if (this.method == Method.PRIOR)
            throw new IllegalStateException("PRIOR does not use a value evaluator");
        ActionGenerator generator = performance.rolloutGenerator(this.rolloutGenerator.create());
        Function<GameState, Game> factory = state -> options.createGame(state, performance.movement());
        if (this.valueModel.isPresent()) {
            if (options.scoring() != ScoringSystem.SUM_OF_SQUARES)
                throw new IllegalArgumentException("The neural value model requires SUM_OF_SQUARES");
            if (this.valueModel.orElseThrow().bootstrap().isPresent()) {
                Map<Nation, AdjustmentPolicy> adjustments = new EnumMap<>(Nation.class);
                // Frozen legacy seats retain their original continuation forecasts.
                if (adjustmentPolicy.isPresent())
                    options.agents().forEach((power, seat) -> seat.adjustmentPolicy().ifPresent(p -> adjustments.put(power, p)));
                return new BootstrapEvaluator(this.valueModel.orElseThrow(), factory,
                        options.gameEnder(), this.rolloutLimit, seed, adjustments);
            }
            return new NeuralRolloutEvaluator(this.valueModel.orElseThrow(), options.gameEnder(),
                    generator, factory, this.rolloutCount, this.rolloutLimit, seed,
                    performance.timings());
        }
        Evaluator rollout = new RolloutEvaluator(new ScoringEvaluator(options.scoring()),
                generator, factory,
                this.rolloutCount, this.rolloutLimit, seed, performance.timings());
        if (!options.gameEnder().stochastic())
            return rollout;
        return state -> {
            options.gameEnder().checkYear(state.moment().year());
            Evaluator scoring = new ScoringEvaluator(options.scoring());
            if (options.gameEnder().terminal(state))
                return scoring.evaluate(state);
            Map<Nation, Double> continued = rollout.evaluate(state);
            return options.gameEnder().stoppingWeight(state.moment()) == 0 ? continued
                    : options.gameEnder().expectation(state.moment().year(), scoring.evaluate(state), continued);
        };

    }

    public ActionGenerator createRootGenerator() {

        if (this.rootGenerator == Generator.COHERENT_GRU_HYBRID) {
            AgentModels loaded = this.models.orElseThrow();
            return (request, catalog) -> hybrid(loaded, loaded.proposalFor(request.state(), this.output))
                    .generate(request, catalog);
        }
        ActionGenerator generator = this.rootGenerator.create();
        if (this.models.isEmpty())
            return generator;
        var anchor = this.models.orElseThrow().anchor();
        return (request, catalog) -> {
            var candidates = generator.generate(request, catalog);
            if (!(request.state() instanceof GameState_Movement movement))
                return candidates;
            var encoding = new MovementEncoding(movement, request.power());
            var prepared = Objects.requireNonNull(anchor.prepare(encoding.input()), "prepared anchor");
            return candidates.stream().map(candidate -> new ActionCandidate(
                    candidate.power(), candidate.orders(),
                    prepared.logProbability(encoding.encode(candidate.orders())), candidate.source())).toList();
        };

    }

    private static ActionGenerator hybrid(AgentModels models, MovementPolicy proposal) {
        return new HybridActionGenerator(
                new CoherentPolicyActionGenerator(proposal, models.anchor()),
                new PlausibleActionGenerator(), models.anchor(), new UniformActionGenerator());
    }

    @Override
    public String toString() {

        return "AgentSettings[method=" + this.method + ", candidateLimit=" + this.candidateLimit
                + ", iterations=" + this.iterations + ", rolloutCount=" + this.rolloutCount
                + ", rolloutLimit=" + this.rolloutLimit + ", output=" + this.output
                + ", rootGenerator=" + this.rootGenerator + ", rolloutGenerator=" + this.rolloutGenerator
                + this.models.map(value -> ", models=" + value).orElse("")
                + this.valueModel.map(value -> ", valueModel=" + value.sha256()).orElse("")
                + this.adjustmentPolicy.map(value -> ", adjustmentPolicy=" + value.sha256()).orElse("") + "]";

    }

    AgentDecision decide(
            Game game, Nation power, GameRunner.Options options,
            long searchSeed, long rolloutSeed, long selectionSeed
    ) {

        return decide(game, power, options, searchSeed, rolloutSeed, selectionSeed,
                AgentPerformance.disabled());

    }

    /**
     * Reuses the normal decision path with optional caller-owned diagnostics.
     * The caller supplies an independent root game with the configured rules.
     */
    public AgentDecision decide(
            Game game, Nation power, GameRunner.Options options,
            long searchSeed, long rolloutSeed, long selectionSeed, AgentPerformance performance
    ) {

        Objects.requireNonNull(performance, "performance");
        long started = System.nanoTime();
        try (var decision = performance.timings().measure("agent decision")) {
            GameState root = game.snapshot();
            ActionGenerator generator = createRootGenerator();
            Map<Nation, List<ActionCandidate>> pools = new EnumMap<>(Nation.class);
            ActionGenerator recording = (request, catalog) -> {
                List<ActionCandidate> candidates = List.copyOf(generator.generate(request, catalog));
                if (pools.putIfAbsent(request.power(), candidates) != null)
                    throw new IllegalStateException("Root pool generated twice for " + request.power());
                return candidates;
            };
            ActionDistribution distribution;
            Optional<SearchResult> searchResult;

            if (root instanceof GameState_Adjustments adjustments && adjustmentPolicy.isPresent()) {
                ActionCandidate action = adjustmentPolicy.orElseThrow().sample(adjustments, power, new Random(selectionSeed));
                pools.put(power, List.of(action));
                distribution = ActionDistribution.fromPriors(List.of(action));
                searchResult = Optional.empty();
            } else if (priorPhase(root)) {
                try (var generation = performance.timings().measure("candidate generation")) {
                    LegalOrderCatalog catalog = new LegalOrderGenerator().generate(root, power);
                    distribution = ActionDistribution.fromPriors(recording.generate(
                            new ActionGenerationRequest(root, power, this.candidateLimit, searchSeed), catalog));
                }
                searchResult = Optional.empty();
            } else {
                Evaluator evaluator = createEvaluator(options, rolloutSeed, performance);
                var trials = JointActionEvaluator.uncached(game, evaluator, performance.timings());
                try (var searching = performance.timings().measure("search")) {
                    SearchResult result = switch (this.method) {
                        case BEST_RESPONSE -> new BestResponseSearch(
                                evaluator, recording, this.candidateLimit, this.iterations, searchSeed)
                                .search(game, power, trials);
                        case DIL_PIKL -> PaperSearchProfile.forState(root).solver(
                                        evaluator, recording, this.candidateLimit, this.iterations, searchSeed, this.output)
                                .search(game, power, trials);
                        case PRIOR -> throw new IllegalStateException("Prior sampling does not run a policy search");
                    };
                    distribution = result.distribution();
                    searchResult = Optional.of(result);
                } finally {
                    if (performance.timings().isEnabled())
                        performance.record(trials.counts());
                }
            }

            ActionCandidate selected;
            try (var selection = performance.timings().measure("action sampling")) {
                selected = distribution.sample(new Random(selectionSeed));
            }
            return new AgentDecision(root, this, searchSeed, rolloutSeed, selectionSeed,
                    System.nanoTime() - started, pools, distribution, searchResult,
                    distribution.candidates().indexOf(selected));
        }

    }

}