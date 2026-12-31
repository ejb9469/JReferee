package _app;

import jobs.*;

import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;

/** TLS bridge used by training.remote on the coordinator and receiving machines. */
public final class RemoteLearningApp {

    private RemoteLearningApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0)
            throw usage();
        SSLContext tls = RemoteTls.fromEnvironment();
        switch (args[0]) {
            case "serve" -> {
                if (args.length != 8)
                    throw usage();
                int slots = Integer.parseInt(args[3]);
                long timeoutSeconds = Long.parseLong(args[4]);
                Path java = Path.of(System.getProperty("java.home"), "bin",
                        System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
                LearningGameWorker worker = new LearningGameWorker(
                        Path.of(args[5]), java, Integer.parseInt(args[7]), args[6]);
                try (RemoteWorkerServer server = new RemoteWorkerServer(
                        tls, new InetSocketAddress(args[1], Integer.parseInt(args[2])), slots, slots,
                        Duration.ofSeconds(timeoutSeconds))) {
                    server.register(LearningGameCodec.GAME, worker);
                    server.register(LearningGameCodec.PROBE,
                            (request, workplace) -> worker.probe(request, workplace, slots, timeoutSeconds));
                    Thread shutdown = new Thread(server::close, "remote-learning-shutdown");
                    Runtime.getRuntime().addShutdownHook(shutdown);
                    try {
                        System.out.println("Remote learning worker " + args[6] + " listening on "
                                + args[1] + ":" + server.port());
                        server.serve();
                    } finally {
                        try {
                            Runtime.getRuntime().removeShutdownHook(shutdown);
                        } catch (IllegalStateException shuttingDown) {
                            shutdown.join();
                        }
                    }
                }
            }
            case "submit" -> {
                if (args.length != 7)
                    throw usage();
                var worker = new RemoteWorker<>(tls, args[1], Integer.parseInt(args[2]),
                        LearningGameCodec.GAME, Duration.ofSeconds(Long.parseLong(args[3])));
                var request = new LearningGameRequest(
                        new FileVerificationRequest(Path.of(args[5]), args[6]), args[4]);
                System.out.println(WorkerAppSupport.run(
                        "remote-learning-submit-shutdown", worker, request, System.out));
            }
            case "probe" -> {
                if (args.length != 6)
                    throw usage();
                var worker = new RemoteWorker<>(tls, args[1], Integer.parseInt(args[2]),
                        LearningGameCodec.PROBE, Duration.ofSeconds(Long.parseLong(args[3])));
                System.out.println(WorkerAppSupport.run("remote-learning-probe-shutdown", worker,
                        new FileVerificationRequest(Path.of(args[4]), args[5]), System.out));
            }
            default -> throw usage();
        }
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException(
                "Usage: RemoteLearningApp serve <ip> <port> <slots> <max-seconds> <run> <worker-id> <heap-MiB>\n"
                        + "   or: submit <ip> <port> <max-seconds> <protocol-sha256> <request.json> <sha256>\n"
                        + "   or: probe <ip> <port> <max-seconds> <request.json> <sha256>");
    }

}