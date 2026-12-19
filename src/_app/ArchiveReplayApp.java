package _app;

import ui.ArchiveReplayServer;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** Opens completed training, self-play and match archives without models or a database. */
public final class ArchiveReplayApp {

    private ArchiveReplayApp() { }

    public static void main(String[] args) throws Exception {

        if (args.length < 1) throw usage();
        int index = 1;
        int port = index < args.length && !args[index].startsWith("--") ? Integer.parseInt(args[index++]) : 0;
        Path assets = index < args.length && !args[index].startsWith("--") ? Path.of(args[index++]) : Path.of("src/resources/ui");
        Integer round = null;
        Long seed = null;
        while (index < args.length) {
            if (index + 1 >= args.length) throw usage();
            switch (args[index++]) {
                case "--round" -> {
                    if (round != null) throw usage();
                    round = Integer.valueOf(args[index++]);
                }
                case "--seed" -> {
                    if (seed != null) throw usage();
                    seed = Long.valueOf(args[index++]);
                }
                default -> throw usage();
            }
        }
        try (ArchiveReplayServer server = new ArchiveReplayServer(
                Path.of(args[0]), port, assets, System.out::println, round, seed)) {
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));
            server.start();
            System.out.println("Read-only replay: http://127.0.0.1:" + server.address().getPort() + "/");
            System.out.println("No models, searches, training or archive writes. Stop this application to close the viewer.");
            new CountDownLatch(1).await();
        }

    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Usage: ArchiveReplayApp <campaign-or-game-or-match-directory> "
                + "[port] [ui-directory] [--round number] [--seed number]");
    }

}