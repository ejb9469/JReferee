package jobs;

import java.util.Objects;

/** An assigned game in a shared, immutable learning campaign. */
public record LearningGameRequest(FileVerificationRequest request, String protocolSha256)
        implements JobRequest<FileVerificationResult> {

    public LearningGameRequest {
        Objects.requireNonNull(request, "request");
        if (protocolSha256 == null || !protocolSha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid learning protocol SHA-256");
    }

}