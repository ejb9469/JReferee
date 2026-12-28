import agents.evaluation.BootstrapEvaluator;
import agents.generation.ActionCandidate;
import agents.generation.ActionGenerationRequest;
import agents.generation.LegalOrderGenerator;
import agents.generation.UniformActionGenerator;
import agents.simulation.Simulator;
import domain.Nation;
import domain.Province;
import game.BoardState;
import game.GameEnder;
import game.GameMoment;
import game.GamePhase;
import game.GameState;
import game.GameState_Movement;
import game.StandardGameFactory;
import io.training.BootstrapDataset;
import java.util.EnumMap;
import java.util.Map;

public final class PromotionRuntimeCheck {
    public static void main(String[] args) {
        GameEnder stochastic = GameEnder.diplodocus();
        GameEnder fixed = GameEnder.fixed(1908);
        Map<Province, Nation> centers = new EnumMap<>(Province.class);
        for (Province province : Province.values())
            if (province.parent == null && province.supplyCenter && centers.size() < 18)
                centers.put(province, Nation.FRANCE);
        BoardState soloBoard = new BoardState(Map.of(), centers);
        for (int year : new int[] {1908, 1909, 1913}) {
            for (GamePhase phase : new GamePhase[] {
                    GamePhase.SPRING_MOVEMENT, GamePhase.FALL_MOVEMENT}) {
                GameState solo = new GameState_Movement(new GameMoment(year, phase), soloBoard);
                for (long seed = 0; seed < 100; seed++)
                    check(stochastic.terminal(solo) && stochastic.ended(solo, seed),
                            "Solo must end independently of year-start draws");
                var observed = new BootstrapEvaluator(state -> {
                    throw new AssertionError("Solo requested a continuation prediction");
                }, BootstrapDataset::game, stochastic, 2, 7).observe(solo);
                check(observed.values().get(Nation.FRANCE) == 1.0, "Incorrect solo value");
            }
        }
        BoardState board = StandardGameFactory.create1901().snapshot().board();
        GameState fall = new GameState_Movement(new GameMoment(1908, GamePhase.FALL_MOVEMENT), board);
        Map<Nation, ActionCandidate> holds = new EnumMap<>(Nation.class);
        for (Nation nation : fall.aliveNations())
            holds.put(nation, new UniformActionGenerator().generate(
                    new ActionGenerationRequest(fall, nation, 1, 7),
                    new LegalOrderGenerator().generate(fall, nation)).getFirst());
        GameState winter = new Simulator().advance(BootstrapDataset.game(fall), holds);
        check(fixed.horizon(winter), "Fixture did not reach its fixed winter horizon");
        for (long seed = 0; seed < 100; seed++)
            check(fixed.ended(winter, seed), "Fixed horizon did not end");
        for (int year : new int[] {1908, 1909, 1912, 1913}) {
            double expected = year < 1909 ? 0 : year < 1913 ? 0.2 : 0.4;
            check(stochastic.stoppingWeight(year) == expected, "Annual probability changed");
            GameState spring = new GameState_Movement(new GameMoment(year, GamePhase.SPRING_MOVEMENT), board);
            GameState autumn = new GameState_Movement(new GameMoment(year, GamePhase.FALL_MOVEMENT), board);
            for (long seed = 0; seed < 100; seed++) {
                check(stochastic.ended(spring, seed) == (GameEnder.draw(seed, year) < expected),
                        "Year-start stopping differs from its draw");
                check(!stochastic.ended(autumn, seed), "Nonterminal fall received a stopping draw");
            }
        }
        System.out.println("PromotionRuntimeCheck passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
