package jobs;

import java.io.*;

/**
 * A versioned wire schema shared by both machines.
 * Implementations must be safe for concurrent calls.
 */
public interface RemoteCodec<I extends JobRequest<O>, O extends JobResult> {

    String type();

    void writeRequest(I request, DataOutputStream output) throws IOException;

    I readRequest(DataInputStream input) throws IOException;

    void writeResult(O result, DataOutputStream output) throws IOException;

    O readResult(DataInputStream input) throws IOException;

}