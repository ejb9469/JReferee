package game;

import phase.adjustments.AdjustmentProcessor;
import phase.movement.MovementProcessor;
import phase.retreats.RetreatProcessor;

/** Creates independent games with fresh processors for a supplied position. */
public final class GameFactory {

    private GameFactory() { }

    public static Game judge(GameState state) {
        return create(state, MovementProcessor.Policy.JUDGE, 1, 0, null);
    }

    public static Game create(GameState state, MovementProcessor.Policy policy, int trials, long seed,
                              MovementProcessor.Diagnostics diagnostics) {
        return Game.fromState(state, new MovementProcessor(policy, trials, seed, diagnostics),
                new RetreatProcessor(), new AdjustmentProcessor());
    }
}
