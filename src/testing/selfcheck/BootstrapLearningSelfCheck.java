package testing.selfcheck;

import agents.encoding.*;
import agents.evaluation.*;
import agents.generation.*;
import agents.policy.LinearMovementPolicy;
import agents.search.TrainingSearchProfile;
import agents.simulation.Simulator;
import domain.*;
import game.*;
import io.training.BootstrapDataset;
import misc.scoring.ScoringSystem;
import phase.Order;
import phase.UnitId;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Movement bootstrap boundaries, auxiliary resolution, and fixed training populations. */
public final class BootstrapLearningSelfCheck {

    private BootstrapLearningSelfCheck() { }

    public static void main(String[] args) throws Exception {
        boundaries();
        retreats();
        types();
        if (args.length == 2 && args[0].equals("--fixtures")) {
            Path directory = Path.of(args[1]);
            Files.createDirectory(directory);
            Files.writeString(directory.resolve("movement-specification.json"), NeuralMovementSpec.toJson(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.writeString(directory.resolve("value-specification.json"), NeuralValueEncoding.specificationJson(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            new LinearMovementPolicy(1024).save(directory.resolve("anchor.bin"));
        } else if (args.length != 0) {
            throw new IllegalArgumentException("Usage: BootstrapLearningSelfCheck [--fixtures <new-directory>]");
        }
        System.out.println("BootstrapLearningSelfCheck passed");
    }

    private static void boundaries() {
        GameState start = StandardGameFactory.create1901().snapshot();
        Game game = BootstrapDataset.game(start);
        GameState fall = new Simulator().advance(game, holds(start));
        require(fall.moment().gamePhase() == GamePhase.FALL_MOVEMENT, "Fixture must skip Spring retreats");
        List<GameMoment> leaves = new ArrayList<>();
        Evaluator leaf = state -> {
            leaves.add(state.moment());
            return uniform();
        };
        var evaluator = new BootstrapEvaluator(leaf, BootstrapDataset::game, 1902, 2, 7);
        evaluator.observe(fall);
        require(leaves.equals(List.of(fall.moment())), "Successor must stop at the next movement");
        require(game.snapshot().equals(fall) && game.getSnapshot() == null, "Bootstrap changed caller game");
        GameState finalFall = new GameState_Movement(new GameMoment(1902, GamePhase.FALL_MOVEMENT), start.board());
        Game finalGame = BootstrapDataset.game(finalFall);
        GameState winter = new Simulator().advance(finalGame, holds(finalFall));
        var terminal = evaluator.observe(winter);
        require(terminal.termination().equals("HORIZON") && leaves.size() == 1,
                "Horizon called the neural leaf");
        require(terminal.values().equals(new ScoringEvaluator(ScoringSystem.SUM_OF_SQUARES).evaluate(winter)),
                "Horizon must use exact finite-game SoS");
        Map<Province, Nation> centers = new EnumMap<>(Province.class);
        for (Province province : Province.values())
            if (province.parent == null && province.supplyCenter && centers.size() < 18)
                centers.put(province, Nation.FRANCE);
        GameState solo = new GameState_Movement(new GameMoment(1902, GamePhase.FALL_MOVEMENT),
                new BoardState(Map.of(), centers));
        require(evaluator.observe(solo).values().get(Nation.FRANCE) == 1.0 && leaves.size() == 1,
                "Solo must override the value network");
        try {
            new BootstrapEvaluator(state -> Map.of(Nation.FRANCE, 1.0),
                    BootstrapDataset::game, 1902, 2, 7).observe(fall);
            throw new AssertionError("Incomplete model values were accepted");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("seven"), "Unexpected invalid-value failure");
        }
    }

    private static void retreats() {
        UnitId french = new UnitId(Nation.FRANCE, UnitType.ARMY, Province.Bur);
        UnitId german = new UnitId(Nation.GERMANY, UnitType.ARMY, Province.Mun);
        UnitId support = new UnitId(Nation.GERMANY, UnitType.ARMY, Province.Ruh);
        GameState root = new GameState_Movement(new GameMoment(1902, GamePhase.FALL_MOVEMENT),
                new BoardState(Map.of(french, Province.Bur, german, Province.Mun, support, Province.Ruh),
                        Map.of(Province.Par, Nation.FRANCE, Province.Mun, Nation.GERMANY)));
        Game game = BootstrapDataset.game(root);
        GameState retreat = new Simulator().advance(game, Map.of(
                Nation.FRANCE, new ActionCandidate(Nation.FRANCE, List.of(Order.hold(french)), 0,
                        ActionCandidate.Source.HEURISTIC),
                Nation.GERMANY, new ActionCandidate(Nation.GERMANY, List.of(
                        Order.move(german, Province.Bur), Order.supportMove(support, Province.Mun, Province.Bur)),
                        0, ActionCandidate.Source.HEURISTIC)));
        require(retreat instanceof GameState_Retreats, "Fixture requires a dislodged unit");
        var evaluator = new BootstrapEvaluator(state -> {
            require(state.moment().equals(new GameMoment(1903, GamePhase.SPRING_MOVEMENT)),
                    "Retreats and adjustments must finish before the value leaf");
            return uniform();
        }, BootstrapDataset::game, 1903, 2, 41);
        var next = evaluator.observe(retreat);
        require(next.equals(evaluator.observe(retreat)), "Seeded bootstrap continuation changed");
        require(next.values().get(Nation.ENGLAND) == 0
                        && Math.abs(next.values().get(Nation.FRANCE) - 0.5) < 1e-12,
                "Eliminated powers must have zero bootstrap mass");
        require(game.snapshot().equals(retreat), "Retreat input was changed");
    }

    private static void types() {
        for (TrainingSearchProfile profile : TrainingSearchProfile.values()) {
            Set<Double> seen = new HashSet<>();
            Random random = new Random(91);
            for (int index = 0; index < 100; index++) {
                double lambda = profile.population().sample(random);
                seen.add(lambda);
                NeuralSearchType type = profile.encoding(lambda);
                double[] features = type.features();
                require(type.playingLambda() == lambda && features[5] == 0.5 && features[6] == 0.5
                                && features[7] == 0 && features[8] == 0 && features[3] == 0 && features[4] == 0,
                        "Training population padding changed the type adapter");
            }
            require(seen.equals(Set.copyOf(profile.population().values())), "Training must sample both types");
        }
    }

    private static Map<Nation, Double> uniform() {
        Map<Nation, Double> values = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            values.put(nation, 1.0 / 7);
        return values;
    }

    private static Map<Nation, ActionCandidate> holds(GameState state) {
        Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
        for (Nation nation : state.aliveNations())
            actions.put(nation, new UniformActionGenerator().generate(
                    new ActionGenerationRequest(state, nation, 1, 7),
                    new LegalOrderGenerator().generate(state, nation)).getFirst());
        return actions;
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }

}