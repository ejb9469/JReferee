package jobs;

import io.json.JsonAccess;
import io.training.BootstrapDataset;
import io.training.SelfPlayFiles;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static io.training.SelfPlayFiles.object;

/** Runs one learning game in a pinned JVM and publishes a receipt after child cleanup. */
public final class LearningGameWorker implements Worker<LearningGameRequest, FileVerificationResult> {

    private static final JsonAccess JSON = new JsonAccess(
            (path, message) -> new IllegalArgumentException(path + ": " + message));
    private static final String RESULT_SCHEMA = "jreferee-remote-learning-result-v1";

    private final Path run;
    private final String workerId;
    private final FileVerificationRequest protocol;
    private final JavaProcessRuntime runtime;
    private final Worker<JavaProcessRequest, ProcessResult> process;

    public LearningGameWorker(Path run, Path java, int heapMiB, String workerId)
            throws IOException, InterruptedException {
        this(run, java, heapMiB, workerId, new JavaProcessWorker());
    }

    LearningGameWorker(
            Path run, Path java, int heapMiB, String workerId,
            Worker<JavaProcessRequest, ProcessResult> process
    ) throws IOException, InterruptedException {
        this.run = run.toAbsolutePath().normalize();
        within(this.run);
        if (workerId == null || !workerId.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("Invalid remote worker ID");
        this.workerId = workerId;
        this.process = Objects.requireNonNull(process, "process");
        Map<String, Object> identity = read(this.run.resolve("identity.json"), 65536).object();
        Map<String, Object> pin = JSON.object(identity.get("protocol"), "identity.protocol");
        protocol = new FileVerificationRequest(this.run.resolve("protocol.json"), text(pin, "sha256"));
        ReceiptDocument document = pinned(protocol, 16 * 1024 * 1024);
        require(Objects.equals(pin.get("bytes"), (long) document.bytes().length), "Protocol length differs");
        Map<String, Object> plan = document.object();
        require("jreferee-policy-value-learning-v2".equals(plan.get("schema"))
                        && Objects.equals(identity.get("schema"), plan.get("schema"))
                        && Objects.equals(identity.get("run_id"), plan.get("run_id"))
                        && "jreferee-movement-bootstrap-sos-v2".equals(plan.get("target_contract")),
                "Unsupported learning campaign");
        List<FileVerificationRequest> classpath = new ArrayList<>();
        Workplace context = new LocalWorkplace(UUID.randomUUID(), () -> false);
        for (Object entry : JSON.array(plan.get("classpath"), "classpath")) {
            Map<String, Object> file = JSON.object(entry, "classpath[]");
            Path path = within(this.run.resolve(text(file, "file")));
            require(path.startsWith(this.run.resolve("runtime")), "Classpath escapes frozen runtime");
            FileVerificationRequest jar = new FileVerificationRequest(path, text(file, "sha256"));
            FileVerificationResult verified = new FileVerificationWorker().execute(jar, context);
            require(Objects.equals(file.get("bytes"), verified.bytes()), "Classpath length differs");
            classpath.add(jar);
        }
        runtime = new JavaProcessRuntime(java, classpath, heapMiB);
    }

    @Override
    public FileVerificationResult execute(LearningGameRequest request, Workplace workplace) throws Exception {
        Path file = within(request.request().file());
        String relative = run.relativize(file).toString().replace(File.separatorChar, '/');
        require(relative.matches("rounds/[0-9]{4}/games/[0-9]+/attempt-[0-9]{4,}/request\\.json"),
                "Learning request must belong to an assigned campaign attempt");
        Path directory = file.getParent();
        Map<String, Object> record = object(
                "schema", RESULT_SCHEMA, "worker", workerId, "job", workplace.jobId().toString(),
                "protocol_sha256", request.protocolSha256(), "request_file", file.toString(),
                "request_sha256", request.request().expectedSha256(),
                "java", runtime.javaExecutable().toString(),
                "java_version", System.getProperty("java.runtime.version"), "heap_mib", runtime.heapMiB());
        Files.writeString(directory.resolve("remote-claimed.json"), SelfPlayFiles.json(record) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        try {
            workplace.checkCancelled();
            require(request.protocolSha256().equals(protocol.expectedSha256()), "Worker serves another campaign");
            pinned(protocol, 16 * 1024 * 1024);
            Map<String, Object> input = pinned(request.request(), 65536).object();
            require(request.protocolSha256().equals(input.get("protocol_sha256"))
                            && BootstrapDataset.REQUEST_SCHEMA.equals(input.get("schema")),
                    "Learning request protocol differs");
            process.execute(new JavaProcessRequest(runtime, "_app.LearningGameApp",
                    List.of(file.toString(), directory.resolve("cache").toString()), directory), workplace);
            workplace.checkCancelled();
            pinned(protocol, 16 * 1024 * 1024);
            pinned(request.request(), 65536);
            ReceiptDocument manifest = read(directory.resolve("cache/manifest.json"), 16 * 1024 * 1024);
            Map<String, Object> result = manifest.object();
            require(BootstrapDataset.SCHEMA.equals(result.get("schema"))
                    && Boolean.TRUE.equals(result.get("complete"))
                    && Boolean.TRUE.equals(result.get("replay_verified")), "Incomplete learning game");
            for (String key : List.of("protocol_sha256", "seed", "split", "round"))
                require(Objects.equals(result.get(key), input.get(key)), "Game identity differs: " + key);
            FileVerificationResult receipt = manifest.receipt();
            record.putAll(object("complete", true, "cleanup_complete", true,
                    "manifest", object("file", receipt.file().toString(),
                            "bytes", receipt.bytes(), "sha256", receipt.sha256())));
            workplace.checkCancelled();
            publish(directory.resolve("remote-complete.json"), record);
            return receipt;
        } catch (Exception exception) {
            record.putAll(object("complete", false, "cleanup_complete", true,
                    "error_type", exception.getClass().getName(),
                    "error", RemoteProtocol.text(Objects.toString(exception.getMessage(), ""))));
            try {
                publish(directory.resolve("remote-failure.json"), record);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
    }

    public FileVerificationResult probe(
            FileVerificationRequest request, Workplace workplace, int slots, long timeoutSeconds
    )
            throws IOException, InterruptedException {
        workplace.checkCancelled();
        Path file = within(request.file());
        String relative = run.relativize(file).toString().replace(File.separatorChar, '/');
        require(relative.matches("remote-probes/[0-9a-f]{32}/request\\.json"), "Invalid shared-storage probe");
        pinned(protocol, 16 * 1024 * 1024);
        Map<String, Object> challenge = pinned(request, 65536).object();
        require(challenge.keySet().equals(Set.of("schema", "worker", "protocol_sha256", "nonce",
                        "slots", "heap_mib", "job_timeout_seconds"))
                        && "jreferee-remote-probe-v1".equals(challenge.get("schema"))
                        && workerId.equals(challenge.get("worker"))
                        && protocol.expectedSha256().equals(challenge.get("protocol_sha256"))
                        && file.getParent().getFileName().toString().equals(challenge.get("nonce"))
                        && Objects.equals(challenge.get("slots"), (long) slots)
                        && Objects.equals(challenge.get("heap_mib"), (long) runtime.heapMiB())
                        && Objects.equals(challenge.get("job_timeout_seconds"), timeoutSeconds),
                "Probe worker, campaign or execution settings differ");
        challenge.put("complete", true);
        workplace.checkCancelled();
        Path verified = file.getParent().resolve("verified.json");
        publish(verified, challenge);
        return read(verified, 65536).receipt();
    }

    private Path within(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        require(path.startsWith(run), "Path escapes the served campaign: " + path);
        for (Path parent = path; parent != null; parent = parent.getParent())
            require(!Files.isSymbolicLink(parent), "Symlinked campaign path: " + parent);
        return path;
    }

    private ReceiptDocument pinned(FileVerificationRequest request, int limit) throws IOException {
        ReceiptDocument document = read(request.file(), limit);
        require(document.hash().equals(request.expectedSha256()), "Pinned input changed: " + request.file());
        return document;
    }

    private ReceiptDocument read(Path path, int limit) throws IOException {
        within(path);
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "Missing regular file: " + path);
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(limit + 1);
            require(bytes.length <= limit, "Metadata exceeds its bound: " + path);
            return new ReceiptDocument(path, bytes);
        }
    }

    private static void publish(Path file, Map<String, Object> value) throws IOException {
        Path pending = file.resolveSibling(file.getFileName() + ".pending");
        Files.writeString(pending, SelfPlayFiles.json(value) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String text(Map<String, Object> object, String key) {
        return JSON.string(JSON.required(object, key, "$"), "$." + key);
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition)
            throw new IOException(message);
    }

}