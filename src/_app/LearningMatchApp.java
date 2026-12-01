package _app;

import agents.evaluation.NeuralValueModel;
import agents.execution.*;
import domain.Nation;
import game.GameEnder;
import io.training.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Leaf JVM entry points for resumable joint policy/value evaluation.
 */
public final class LearningMatchApp {

    private LearningMatchApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--finish")) {
            finish(Path.of(args[1]));
            return;
        }
        boolean pair = args.length > 0 && args[0].equals("--pair");
        if (args.length != (pair ? 14 : 12) || !pair && !args[0].equals("--prepare"))
            throw new IllegalArgumentException("Usage: LearningMatchApp --prepare "
                    + "<reference-value> <candidate-value> <anchor> <reference-policy> <candidate-policy> "
                    + "<last-year|DIPLODOCUS_V1> <candidates> <iterations> <first-seed> <rotations> <directory>"
                    + "\n   or: --pair <index> <plan-sha256> <same arguments>"
                    + "\n   or: --finish <directory>");
        int index = pair ? Integer.parseInt(args[1]) : -1;
        String hash = pair ? args[2] : "";
        args = Arrays.copyOfRange(args, pair ? 3 : 1, args.length);
        GameRunner.Options reference = SelfPlayGameApp.options(
                args[0], Path.of(args[2]), Path.of(args[3]), GameEnder.parse(args[5]),
                Integer.parseInt(args[6]), Integer.parseInt(args[7]), Long.parseLong(args[8]));
        AgentSettings base = reference.agents().get(Nation.ENGLAND);
        AgentSettings candidate = new AgentSettings(
                base.method(), base.candidateLimit(), base.iterations(), base.rolloutCount(),
                base.rolloutLimit(), base.output(), base.rootGenerator(), base.rolloutGenerator(),
                Optional.of(AgentModels.load(Path.of(args[2]), Optional.of(Path.of(args[4])))),
                Optional.of(NeuralValueModel.load(Path.of(args[1]))));
        int rotations = Integer.parseInt(args[9]);
        Path directory = Path.of(args[10]);
        if (pair) {
            PolicyMatchApp.runPair(directory, reference, candidate, rotations, index, hash,
                    System.out::println, true);
        } else {
            PolicyMatchApp.prepareJoint(directory, reference, candidate, rotations);
        }
    }

    private static void finish(Path directory) throws Exception {
        if (Files.exists(directory.resolve("manifest.json"))) {
            PolicyMatchApp.print(PolicyMatchApp.verify(directory, System.out::println));
            return;
        }
        byte[] planBytes = PolicyMatchApp.bytes(directory.resolve("plan.json"));
        Map<String, Object> plan = ValueDatasetJson.parse(new String(planBytes, StandardCharsets.UTF_8));
        if (!"POLICY_VALUE".equals(plan.get("comparison")))
            throw new IllegalArgumentException("Expected a joint policy/value plan");
        String hash = ValueDatasetJson.hash(directory.resolve("plan.json"));
        int pairs = Math.toIntExact(ValueDatasetJson.count(plan, "rotations")) * 7;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int index = 0; index < pairs; index++)
            rows.addAll(PolicyMatchApp.pairRows(
                    PolicyMatchApp.bytes(PolicyMatchApp.pairDirectory(directory, index).resolve("pair.json")),
                    plan, index, hash));
        String journal = String.join("", rows.stream().map(row -> SelfPlayFiles.json(row) + "\n").toList());
        Path file = directory.resolve("games.jsonl");
        if (Files.exists(file)) {
            if (!Files.readString(file, StandardCharsets.UTF_8).equals(journal))
                throw new IllegalStateException("Existing match journal differs from completed pairs");
        } else {
            Files.writeString(file, journal, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }
        if (Files.exists(directory.resolve("manifest.pending")))
            throw new IllegalStateException("Preserve the incomplete finish attempt before retrying");
        var report = PolicyMatchApp.pending(directory, plan, rows,
                SelfPlayFiles.object("bytes", planBytes.length, "sha256", hash), System.out::println);
        PolicyMatchApp.print(PolicyMatchApp.publish(directory, report));
    }

}