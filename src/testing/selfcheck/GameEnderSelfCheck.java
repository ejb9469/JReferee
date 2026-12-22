package testing.selfcheck;

import agents.evaluation.*;
import agents.execution.*;
import agents.generation.*;
import agents.search.PolicyOutput;
import agents.simulation.Simulator;
import domain.*;
import game.*;
import io.training.*;
import misc.scoring.ScoringSystem;
import phase.Order;
import phase.UnitId;
import phase.movement.MovementProcessor;

import java.nio.file.*;
import java.util.*;

/** Annual stopping, conditional continuation values, and recorded replay. */
public final class GameEnderSelfCheck {
    private GameEnderSelfCheck() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 0)
            throw new IllegalArgumentException("Usage: GameEnderSelfCheck");
        fixedHorizon();
        weights();
        customSchedule();
        retreat();
        streams();
        archives();
        System.out.println("GameEnderSelfCheck passed");
    }

    private static void fixedHorizon() {
        GameEnder ender = GameEnder.fixed(1902);
        BoardState board = StandardGameFactory.create1901().snapshot().board();
        for (int year : new int[]{1901, 1902}) {
            GameState fall = new GameState_Movement(new GameMoment(year, GamePhase.FALL_MOVEMENT), board);
            GameState winter = new Simulator().advance(BootstrapDataset.game(fall), holds(fall));
            require(winter instanceof GameState_Adjustments, "Fixture has no winter boundary");
            for (long seed : new long[]{0, 7, Long.MAX_VALUE}) {
                require(!ender.ended(fall, seed), "Fixed horizon ended before winter");
                require(ender.ended(winter, seed) == (year == 1902),
                        "Fixed horizon must end at its configured winter regardless of seed");
            }
        }
        rejects(() -> ender.ended(new GameState_Movement(
                new GameMoment(1903, GamePhase.SPRING_MOVEMENT), board), 7));
    }

    private static void customSchedule() {
        Map<Integer, Double> source = new TreeMap<>(Map.of(1903, 0.25, 1905, 1.0));
        GameEnder ender = GameEnder.stochastic(source);
        source.put(1903, 0.9);
        require(ender.stoppingWeight(1902) == 0 && ender.stoppingWeight(1903) == 0.25
                && ender.stoppingWeight(1904) == 0.25 && ender.stoppingWeight(1905) == 1
                && ender.continuationWeight(1905) == 0, "Custom schedule changed or lost its year boundaries");
        require(GameEnder.parse(ender.argument()).equals(ender)
                && GameEnder.from(ender.specification()).equals(ender)
                && GameEnder.fromFields(ender.fields()).equals(ender), "Custom ending did not round-trip");
        require(SelfPlayFiles.json(ender.specification()).equals(
                        "{\"rule\":\"YEAR_START_SCHEDULE_V1\",\"stopping_weights\":{\"1903\":0.25,\"1905\":1.0}}"),
                "Ending serialization changed paired-game identities");
        require(GameEnder.stochastic(Map.of(1909, 0.2, 1913, 0.4)).equals(GameEnder.diplodocus()),
                "The named preset differs from the general schedule");
        try {
            ender.stoppingWeights().put(1903, 0.9);
            throw new AssertionError("Stopping schedule is mutable");
        } catch (UnsupportedOperationException expected) { }
        for (double weight : new double[]{-0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY})
            rejects(() -> GameEnder.stochastic(Map.of(1903, weight)));
        rejects(() -> GameEnder.stochastic(Map.of()));
        rejects(() -> GameEnder.stochastic(Map.of(1900, 0.5)));
        rejects(() -> new GameEnder(1930, new TreeMap<>(Map.of(1903, 0.5))));
        rejects(() -> GameEnder.parse(GameEnder.SCHEDULE + ":1903=0.25,1903=0.5"));
        rejects(() -> GameEnder.fromFields(Map.of("last_year", 1905, "game_ender", ender.specification())));

        GameState fall = new GameState_Movement(new GameMoment(1902, GamePhase.FALL_MOVEMENT),
                StandardGameFactory.create1901().snapshot().board());
        GameState winter = new Simulator().advance(BootstrapDataset.game(fall), holds(fall));
        Map<Nation, Double> predicted = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            predicted.put(nation, 1.0 / 7);
        var observed = new BootstrapEvaluator(state -> predicted, BootstrapDataset::game, ender, 2, 17)
                .observe(winter);
        require(observed.stoppingWeight() == 0.25, "Search ignored the custom schedule");
        for (Nation nation : Nation.values())
            close(observed.values().get(nation),
                    0.25 * GameEnder.scores(observed.state()).get(nation) + 0.75 * predicted.get(nation));
    }

    private static void weights() {
        GameEnder ender = GameEnder.diplodocus();
        GameState opening = StandardGameFactory.create1901().snapshot();
        Map<Nation, Double> predicted = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            predicted.put(nation, 1.0 / 7);
        List<GameMoment> leaves = new ArrayList<>();
        var evaluator = new BootstrapEvaluator(state -> {
            leaves.add(state.moment());
            return predicted;
        }, BootstrapDataset::game, ender, 2, 17);
        for (int year : new int[]{1908, 1909, 1912, 1913, 1931}) {
            GameState fall = new GameState_Movement(new GameMoment(year - 1, GamePhase.FALL_MOVEMENT),
                    opening.board());
            Game game = BootstrapDataset.game(fall);
            GameState winter = new Simulator().advance(game, holds(fall));
            var observed = evaluator.observe(winter);
            double probability = year < 1909 ? 0 : year < 1913 ? 0.2 : 0.4;
            require(observed.state().moment().equals(new GameMoment(year, GamePhase.SPRING_MOVEMENT)),
                    "Year-start leaf is off by one");
            require(observed.stoppingWeight() == probability && leaves.getLast().equals(observed.state().moment()),
                    "Incorrect annual stopping weight");
            for (Nation nation : Nation.values())
                close(observed.values().get(nation), probability * GameEnder.scores(observed.state()).get(nation)
                        + (1 - probability) * predicted.get(nation));
            require(observed.equals(evaluator.observe(winter)), "Expected weights depend on mutable randomness");
            GameState nextFall = new Simulator().advance(BootstrapDataset.game(observed.state()),
                    holds(observed.state()));
            var survived = evaluator.observe(nextFall);
            require(survived.stoppingWeight() == 0 && survived.values().equals(predicted),
                    "Spring's stopping probability was applied again after survival");
        }
        Map<domain.Province, Nation> centers = new EnumMap<>(domain.Province.class);
        for (var province : domain.Province.values())
            if (province.parent == null && province.supplyCenter && centers.size() < 18)
                centers.put(province, Nation.FRANCE);
        for (int year : new int[]{1908, 1913}) {
            for (GamePhase phase : List.of(GamePhase.SPRING_MOVEMENT, GamePhase.FALL_MOVEMENT)) {
                var solo = new GameState_Movement(new GameMoment(year, phase), new BoardState(Map.of(), centers));
                for (long seed : new long[]{0, 7, Long.MAX_VALUE})
                    require(ender.ended(solo, seed) && GameEnder.fixed(1930).ended(solo, seed),
                            "A solo must end regardless of phase, seed, or stopping probability");
                int calls = leaves.size();
                require(evaluator.observe(solo).values().get(Nation.FRANCE) == 1
                        && leaves.size() == calls, "A solo called the continuation model");
            }
        }
        rejects(() -> ender.ended(new GameState_Movement(
                new GameMoment(GameEnder.EMERGENCY_YEAR + 1, GamePhase.SPRING_MOVEMENT),
                new BoardState(Map.of(), centers)), 7));
        try {
            ender.checkYear(GameEnder.EMERGENCY_YEAR + 1);
            throw new AssertionError("Emergency limit returned a completed score");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("no completed score"), "Wrong emergency failure");
        }
    }

    private static void streams() {
        GameEnder ender = GameEnder.diplodocus();
        require(GameEnder.draw(0, 1909) == 0x1.e086c25110a3ep-2
                        && GameEnder.draw(7, 1913) == 0x1.f8adace145d46p-1
                        && GameEnder.draw(Long.MAX_VALUE, 1912) == 0x1.ca377c4ef9616p-2,
                "Year-start draws differ from the Python verification vectors");
        GameState opening = StandardGameFactory.create1901().snapshot();
        for (int year : new int[]{1908, 1909, 1912, 1913}) {
            var spring = new GameState_Movement(new GameMoment(year, GamePhase.SPRING_MOVEMENT), opening.board());
            var fall = new GameState_Movement(new GameMoment(year, GamePhase.FALL_MOVEMENT), opening.board());
            int stops = 0;
            for (long seed = 0; seed < 10000; seed++) {
                boolean ended = ender.ended(spring, seed);
                for (int stream = 0; stream < 3; stream++)
                    GameRunner.decisionSeed(seed, fall.moment(), Nation.FRANCE, stream);
                require(ended == ender.ended(spring, seed) && !ender.ended(fall, seed),
                        "Decision draws or another phase changed stopping");
                stops += ended ? 1 : 0;
            }
            require(Math.abs(stops / 10000.0 - ender.stoppingWeight(year)) < 0.02,
                    "Annual ending frequency differs from its weight");
        }
    }

    private static void retreat() {
        UnitId french = new UnitId(Nation.FRANCE, UnitType.ARMY, Province.Bur);
        UnitId german = new UnitId(Nation.GERMANY, UnitType.ARMY, Province.Mun);
        UnitId support = new UnitId(Nation.GERMANY, UnitType.ARMY, Province.Ruh);
        var battle = new GameState_Movement(new GameMoment(1912, GamePhase.FALL_MOVEMENT),
                new BoardState(Map.of(french, Province.Bur, german, Province.Mun, support, Province.Ruh),
                        Map.of(Province.Par, Nation.FRANCE, Province.Mun, Nation.GERMANY)));
        GameState retreats = new Simulator().advance(BootstrapDataset.game(battle), Map.of(
                Nation.FRANCE, new ActionCandidate(Nation.FRANCE, List.of(Order.hold(french)),
                        0, ActionCandidate.Source.HEURISTIC),
                Nation.GERMANY, new ActionCandidate(Nation.GERMANY, List.of(
                        Order.move(german, Province.Bur), Order.supportMove(support, Province.Mun, Province.Bur)),
                        0, ActionCandidate.Source.HEURISTIC)));
        require(retreats instanceof GameState_Retreats, "Fixture has no pending retreats");
        require(!GameEnder.fixed(1912).ended(retreats, 7) && !GameEnder.diplodocus().ended(retreats, 7),
                "Pending fall retreats must finish before the ending boundary");
        Map<Nation, Double> predicted = new EnumMap<>(Nation.class);
        for (Nation nation : Nation.values())
            predicted.put(nation, nation == Nation.FRANCE ? 0.9 : nation == Nation.GERMANY ? 0.1 : 0.0);
        var observation = new BootstrapEvaluator(state -> predicted, BootstrapDataset::game,
                GameEnder.diplodocus(), 2, 17).observe(retreats);
        require(observation.state().moment().equals(new GameMoment(1913, GamePhase.SPRING_MOVEMENT))
                && observation.stoppingWeight() == 0.4, "Retreat/adjustment path skipped the year-start boundary");
        close(observation.values().get(Nation.FRANCE),
                0.4 * GameEnder.scores(observation.state()).get(Nation.FRANCE) + 0.6 * 0.9);
    }

    private static void archives() throws Exception {
        Path temporary = Files.createTempDirectory("jreferee-game-ender-");
        try {
            GameState initial = new GameState_Movement(new GameMoment(1908, GamePhase.SPRING_MOVEMENT),
                    StandardGameFactory.create1901().snapshot().board());
            Map<Nation, AgentSettings> seats = new EnumMap<>(Nation.class);
            for (Nation nation : Nation.values())
                seats.put(nation, new AgentSettings(AgentSettings.Method.PRIOR, 1, 1, 1, 1, PolicyOutput.AVERAGE));
            long seed = 0;
            while (GameEnder.draw(seed, 1909) >= 0.2)
                seed++;
            for (GameEnder ender : List.of(GameEnder.diplodocus(), GameEnder.stochastic(Map.of(1909, 1.0)))) {
                var options = new GameRunner.Options(ender, seed, ScoringSystem.SUM_OF_SQUARES,
                        MovementProcessor.Policy.JUDGE, 1, 0, seats);
                for (String side : List.of("trained", "initial")) {
                    Path archive = temporary.resolve(ender.specification().get("rule") + "-" + side);
                    var result = SelfPlayRecorder.run(archive, UUID.randomUUID(), initial, options, decision -> { });
                    require(result.reason() == GameRunner.EndReason.STOCHASTIC_END
                                    && result.state().moment().equals(new GameMoment(1909, GamePhase.SPRING_MOVEMENT)),
                            "Paired game played orders after its year-start draw");
                    var saved = SelfPlayDataset.open(archive);
                    require(saved.outcome().termination() == ValueOutcome.Termination.RULE_LIMIT
                                    && saved.configuration().gameEnder().equals(options.gameEnder())
                                    && saved.valueAssessment().rewards().isPresent(),
                            "Rule-ending archive failed replay or scoring");
                }
            }
            var fixed = new GameRunner.Options(1908, seed, ScoringSystem.SUM_OF_SQUARES,
                    MovementProcessor.Policy.JUDGE, 1, 0, seats);
            Path archive = temporary.resolve("fixed");
            var result = SelfPlayRecorder.run(archive, UUID.randomUUID(), initial, fixed, decision -> { });
            require(result.reason() == GameRunner.EndReason.YEAR_LIMIT
                    && result.state().moment().equals(new GameMoment(1908, GamePhase.WINTER_ADJUSTMENT))
                    && SelfPlayDataset.open(archive).outcome().termination()
                    == ValueOutcome.Termination.ARTIFICIAL_CUTOFF, "Fixed-year behavior changed");
        } finally {
            try (var paths = Files.walk(temporary)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(path);
            }
        }
    }

    private static Map<Nation, ActionCandidate> holds(GameState state) {
        Map<Nation, ActionCandidate> actions = new EnumMap<>(Nation.class);
        for (Nation nation : state.aliveNations())
            actions.put(nation, new UniformActionGenerator().generate(
                    new ActionGenerationRequest(state, nation, 1, 7),
                    new LegalOrderGenerator().generate(state, nation)).getFirst());
        return actions;
    }

    private static void close(double actual, double expected) {
        require(Math.abs(actual - expected) < 1e-12, "Stopping expectation differs: " + actual + " vs " + expected);
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Invalid ending rule was accepted");
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}