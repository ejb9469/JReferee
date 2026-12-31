package jobs;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Paths identify files on the receiving machine. Both machines must use compatible path syntax.
 * Model files, archives and process logs are provisioned or transferred separately.
 */
public final class RemoteJobCodecs {

    private RemoteJobCodecs() { }

    public static final RemoteCodec<FileVerificationRequest, FileVerificationResult> FILE_VERIFICATION =
            new RemoteCodec<>() {
                public String type() { return "file-verification.v1"; }

                public void writeRequest(FileVerificationRequest request, DataOutputStream output) throws IOException {
                    path(output, request.file());
                    output.writeUTF(request.expectedSha256());
                }

                public FileVerificationRequest readRequest(DataInputStream input) throws IOException {
                    return new FileVerificationRequest(path(input), input.readUTF());
                }

                public void writeResult(FileVerificationResult result, DataOutputStream output) throws IOException {
                    receipt(output, result);
                }

                public FileVerificationResult readResult(DataInputStream input) throws IOException {
                    return receipt(input);
                }
            };

    public static final RemoteCodec<SelfPlayRequest, SelfPlayResult> SELF_PLAY = new RemoteCodec<>() {
        public String type() { return "self-play.v1"; }

        public void writeRequest(SelfPlayRequest request, DataOutputStream output) throws IOException {
            output.writeBoolean(request.value().isPresent());
            if (request.value().isPresent())
                FILE_VERIFICATION.writeRequest(request.value().orElseThrow(), output);
            FILE_VERIFICATION.writeRequest(request.anchor(), output);
            FILE_VERIFICATION.writeRequest(request.policy(), output);
            output.writeInt(request.lastYear());
            output.writeInt(request.candidates());
            output.writeInt(request.iterations());
            output.writeLong(request.firstSeed());
            output.writeInt(request.games());
            output.writeLong(request.splitSeed());
            path(output, request.directory());
        }

        public SelfPlayRequest readRequest(DataInputStream input) throws IOException {
            Optional<FileVerificationRequest> value = input.readBoolean()
                    ? Optional.of(FILE_VERIFICATION.readRequest(input)) : Optional.empty();
            return new SelfPlayRequest(value,
                    FILE_VERIFICATION.readRequest(input), FILE_VERIFICATION.readRequest(input),
                    input.readInt(), input.readInt(), input.readInt(), input.readLong(),
                    input.readInt(), input.readLong(), path(input));
        }

        public void writeResult(SelfPlayResult result, DataOutputStream output) throws IOException {
            path(output, result.directory());
            path(output, result.log());
            output.writeUTF(result.datasetFingerprint());
            receipt(output, result.batchManifest());
            receipt(output, result.cacheManifest());
        }

        public SelfPlayResult readResult(DataInputStream input) throws IOException {
            return new SelfPlayResult(path(input), path(input), input.readUTF(), receipt(input), receipt(input));
        }
    };

    public static final RemoteCodec<PolicyTrainingRequest, PolicyTrainingResult> POLICY_TRAINING =
            new RemoteCodec<>() {
                public String type() { return "policy-training.v1"; }

                public void writeRequest(PolicyTrainingRequest request, DataOutputStream output) throws IOException {
                    output.writeInt(request.cacheManifests().size());
                    for (FileVerificationRequest file : request.cacheManifests())
                        FILE_VERIFICATION.writeRequest(file, output);
                    FILE_VERIFICATION.writeRequest(request.initialPolicy(), output);
                    FILE_VERIFICATION.writeRequest(request.anchor(), output);
                    output.writeLong(request.splitSeed());
                    PolicyTrainingSettings settings = request.settings();
                    output.writeInt(settings.epochs());
                    output.writeInt(settings.batchSize());
                    output.writeInt(settings.candidateBatchSize());
                    output.writeInt(settings.maxOptions());
                    output.writeDouble(settings.learningRate());
                    output.writeDouble(settings.weightDecay());
                    output.writeDouble(settings.gradientClip());
                    output.writeLong(settings.seed());
                    output.writeInt(settings.threads());
                    path(output, request.directory());
                }

                public PolicyTrainingRequest readRequest(DataInputStream input) throws IOException {
                    int count = input.readInt();
                    if (count < 1 || count > 1024)
                        throw new IOException("Invalid cache manifest count: " + count);
                    List<FileVerificationRequest> caches = new ArrayList<>(count);
                    for (int index = 0; index < count; index++)
                        caches.add(FILE_VERIFICATION.readRequest(input));
                    FileVerificationRequest initial = FILE_VERIFICATION.readRequest(input);
                    FileVerificationRequest anchor = FILE_VERIFICATION.readRequest(input);
                    long splitSeed = input.readLong();
                    PolicyTrainingSettings settings = new PolicyTrainingSettings(
                            input.readInt(), input.readInt(), input.readInt(), input.readInt(),
                            input.readDouble(), input.readDouble(), input.readDouble(),
                            input.readLong(), input.readInt());
                    return new PolicyTrainingRequest(caches, initial, anchor, splitSeed, settings, path(input));
                }

                public void writeResult(PolicyTrainingResult result, DataOutputStream output) throws IOException {
                    path(output, result.directory());
                    path(output, result.verificationLog());
                    path(output, result.trainingLog());
                    receipt(output, result.checkpoint());
                    receipt(output, result.trainingReport());
                    output.writeInt(result.selectedEpoch());
                    output.writeDouble(result.validationCrossEntropy());
                }

                public PolicyTrainingResult readResult(DataInputStream input) throws IOException {
                    return new PolicyTrainingResult(path(input), path(input), path(input),
                            receipt(input), receipt(input), input.readInt(), input.readDouble());
                }
            };

    private static void path(DataOutputStream output, Path path) throws IOException {
        if (!path.isAbsolute())
            throw new IOException("Remote paths must be absolute: " + path);
        output.writeUTF(path.toString());
    }

    private static Path path(DataInputStream input) throws IOException {
        try {
            Path path = Path.of(input.readUTF());
            if (!path.isAbsolute())
                throw new IOException("Remote paths must be absolute: " + path);
            return path;
        } catch (InvalidPathException exception) {
            throw new IOException("Invalid remote path", exception);
        }
    }

    private static void receipt(DataOutputStream output, FileVerificationResult result) throws IOException {
        path(output, result.file());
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