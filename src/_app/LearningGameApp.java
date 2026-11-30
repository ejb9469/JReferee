package _app;

import io.training.BootstrapDataset;

import java.nio.file.Path;

/** Collects one assigned learning game using immutable policy/value snapshots. */
public final class LearningGameApp {

    private LearningGameApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2)
            throw new IllegalArgumentException("Usage: LearningGameApp <request.json> <new-output-directory>");
        BootstrapDataset.write(BootstrapDataset.read(Path.of(args[0])), Path.of(args[1]), System.out::println);
        System.out.println("Learning game completed with replay-verified bootstrap targets.");
    }

}
