package _app;

import jobs.*;

import javax.net.ssl.SSLContext;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Submits one verification request from the coordinating machine.
 */
public final class RemoteFileVerificationApp {

    private RemoteFileVerificationApp() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 5)
            throw new IllegalArgumentException(
                    "Usage: RemoteFileVerificationApp <host> <port> <timeout-seconds> <remote-absolute-file> <sha256>");
        Path file = Path.of(args[3]);
        if (!file.isAbsolute())
            throw new IllegalArgumentException("Supply an absolute path on the remote machine");
        RemoteWorker<FileVerificationRequest, FileVerificationResult> worker = new RemoteWorker<>(
                SSLContext.getDefault(), args[0], Integer.parseInt(args[1]),
                RemoteJobCodecs.FILE_VERIFICATION, Duration.ofSeconds(Long.parseLong(args[2])));
        try (Workforce workforce = new LocalWorkforce(1, 1)) {
            Job<FileVerificationResult> job = workforce.submit(worker, new FileVerificationRequest(file, args[4]));
            System.out.println(job.get());
        }
    }

}