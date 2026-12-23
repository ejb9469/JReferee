package _app;

import agents.encoding.NeuralSearchType;
import agents.search.*;
import domain.GamePhase;
import game.*;
import io.training.SelfPlayFiles;

import java.util.*;

/** Exports the frozen engine's collection and deployment conditioning inputs. */
public final class LearningTransferTypesApp {

    private LearningTransferTypesApp() { }

    public static void main(String[] args) {
        if (args.length != 0)
            throw new IllegalArgumentException("Usage: LearningTransferTypesApp");
        BoardState board = StandardGameFactory.create1901().snapshot().board();
        for (int year = 1901; year <= 2000; year++) {
            for (GamePhase phase : List.of(GamePhase.SPRING_MOVEMENT, GamePhase.FALL_MOVEMENT)) {
                PaperSearchProfile expected = year == 1901 && phase == GamePhase.SPRING_MOVEMENT
                        ? PaperSearchProfile.OPENING : PaperSearchProfile.STANDARD;
                if (PaperSearchProfile.forState(new GameState_Movement(new GameMoment(year, phase), board)) != expected)
                    throw new IllegalStateException("Deployment profile selection changed");
            }
        }
        Map<String, Object> training = new LinkedHashMap<>();
        for (TrainingSearchProfile profile : TrainingSearchProfile.values())
            training.put(profile.name(), profile.population().values().stream()
                    .map(lambda -> describe(profile.encoding(lambda))).toList());
        Map<String, Object> deployment = new LinkedHashMap<>();
        for (PaperSearchProfile profile : PaperSearchProfile.values()) {
            NeuralSearchType type = new NeuralSearchType(
                    profile == PaperSearchProfile.OPENING ? 1 : 2, 2, profile.agentLambda(),
                    profile.population().values(), profile.population().probabilities());
            deployment.put(profile.name(), describe(type));
        }
        System.out.println(SelfPlayFiles.json(SelfPlayFiles.object(
                "schema", "jreferee-transfer-types-v1", "type_specification", NeuralSearchType.specification(),
                "deployment_output", PolicyOutput.AVERAGE.name(),
                "deployment_selector", "OPENING_AT_1901_SPRING_MOVEMENT_ELSE_STANDARD",
                "training", training, "deployment", deployment)));
    }

    private static Map<String, Object> describe(NeuralSearchType type) {
        List<Double> values = new ArrayList<>();
        values.add(type.playingLambda());
        values.addAll(type.populationLambdas());
        values.addAll(type.populationProbabilities());
        return SelfPlayFiles.object("type_ids", List.of(type.profileId(), type.outputId()),
                "types", values, "features", Arrays.stream(type.features()).boxed().toList());
    }
}