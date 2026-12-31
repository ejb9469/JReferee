package _app;

import jobs.*;

import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * Runs on the machine executing delegated jobs.
 * Configure its key store and dedicated peer trust store through JSSE.
 */
public final class RemoteWorkerApp {

    private RemoteWorkerApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 6)
            throw usage();
        InetSocketAddress address = new InetSocketAddress(args[0], Integer.parseInt(args[1]));
        int parallelism = Integer.parseInt(args[2]), queueCapacity = Integer.parseInt(args[3]);
        Duration timeout = Duration.ofSeconds(Long.parseLong(args[4]));
        try (RemoteWorkerServer server = new RemoteWorkerServer(
                SSLContext.getDefault(), address, parallelism, queueCapacity, timeout)) {
            switch (args[5]) {
                case "verify" -> {
                    if (args.length != 6)
                        throw usage();
                    server.register(RemoteJobCodecs.FILE_VERIFICATION, new FileVerificationWorker());
                }
                case "self-play" -> {
                    if (args.length < 10 || (args.length - 8) % 2 != 0)
                        throw usage();
                    List<FileVerificationRequest> jars = new ArrayList<>();
                    for (int index = 8; index < args.length; index += 2)
                        jars.add(new FileVerificationRequest(Path.of(args[index]), args[index + 1]));
                    JavaProcessRuntime runtime = new JavaProcessRuntime(
                            Path.of(args[6]), jars, Integer.parseInt(args[7]));
                    server.register(RemoteJobCodecs.SELF_PLAY, new SelfPlayWorker(runtime));
                }
                case "policy-training" -> {
                    if (args.length != 9)
                        throw usage();
                    PythonProcessRuntime runtime = new PythonProcessRuntime(Path.of(args[6]),
                            new FileVerificationRequest(Path.of(args[7]), args[8]));
                    server.register(RemoteJobCodecs.POLICY_TRAINING, new PolicyTrainingWorker(runtime));
                }
                default -> throw usage();
            }
            Thread shutdown = new Thread(server::close, "remote-worker-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                System.out.println("Remote worker listening on " + address.getHostString() + ":" + server.port());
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

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException(
                "Usage: RemoteWorkerApp <bind-host> <port> <parallelism> <queue-capacity> <max-seconds>"
                        + " verify\n"
                        + "   or: <same five options> self-play <java> <heap-MiB> <jar> <sha256> [<jar> <sha256> ...]\n"
                        + "   or: <same five options> policy-training <python> <sources.zip> <sha256>");
    }

}