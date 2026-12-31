package jobs;

import java.io.*;
import java.nio.file.*;

/** Shared-path request and manifest receipts for the maintained policy/value learner. */
public final class LearningGameCodec
        implements RemoteCodec<LearningGameRequest, FileVerificationResult> {

    public static final LearningGameCodec GAME = new LearningGameCodec();

    public static final RemoteCodec<FileVerificationRequest, FileVerificationResult> PROBE =
            new RemoteCodec<>() {
                public String type() { return "learning-probe.v1"; }
                public void writeRequest(FileVerificationRequest request, DataOutputStream output) throws IOException {
                    pin(request, output);
                }
                public FileVerificationRequest readRequest(DataInputStream input) throws IOException {
                    return pin(input);
                }
                public void writeResult(FileVerificationResult result, DataOutputStream output) throws IOException {
                    receipt(result, output);
                }
                public FileVerificationResult readResult(DataInputStream input) throws IOException {
                    return receipt(input);
                }
            };

    private LearningGameCodec() { }

    @Override
    public String type() {
        return "learning-game.v1";
    }

    @Override
    public void writeRequest(LearningGameRequest request, DataOutputStream output) throws IOException {
        pin(request.request(), output);
        output.writeUTF(request.protocolSha256());
    }

    @Override
    public LearningGameRequest readRequest(DataInputStream input) throws IOException {
        return new LearningGameRequest(pin(input), input.readUTF());
    }

    @Override
    public void writeResult(FileVerificationResult result, DataOutputStream output) throws IOException {
        receipt(result, output);
    }

    @Override
    public FileVerificationResult readResult(DataInputStream input) throws IOException {
        return receipt(input);
    }

    private static void pin(FileVerificationRequest request, DataOutputStream output) throws IOException {
        output.writeUTF(request.file().toString());
        output.writeUTF(request.expectedSha256());
    }

    private static FileVerificationRequest pin(DataInputStream input) throws IOException {
        return new FileVerificationRequest(path(input), input.readUTF());
    }

    private static Path path(DataInputStream input) throws IOException {
        try {
            Path path = Path.of(input.readUTF());
            if (!path.isAbsolute())
                throw new IOException("Remote paths must be absolute");
            return path;
        } catch (InvalidPathException exception) {
            throw new IOException("Invalid remote path", exception);
        }
    }

    private static void receipt(FileVerificationResult result, DataOutputStream output) throws IOException {
        output.writeUTF(result.file().toString());
        output.writeLong(result.bytes());
        output.writeUTF(result.sha256());
    }

    private static FileVerificationResult receipt(DataInputStream input) throws IOException {
        Path file = path(input);
        long bytes = input.readLong();
        String hash = input.readUTF();
        if (bytes < 0 || !hash.matches("[0-9a-f]{64}"))
            throw new IOException("Invalid remote file receipt");
        return new FileVerificationResult(file, bytes, hash);
    }

}