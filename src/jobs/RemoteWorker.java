package jobs;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.*;

/**
 * Executes a registered task over mutually authenticated TLS.
 * Disconnects request cooperative cancellation remotely. No automatic retries.
 */
public final class RemoteWorker<I extends JobRequest<O>, O extends JobResult>
        implements Worker<I, O> {

    private final SSLContext tls;
    private final String host, type;
    private final int port;
    private final RemoteCodec<I, O> codec;
    private final long timeoutNanos;

    public RemoteWorker(
            SSLContext tls, String host, int port, RemoteCodec<I, O> codec, Duration timeout
    ) {
        this.tls = Objects.requireNonNull(tls, "tls");
        this.host = Objects.requireNonNull(host, "host");
        if (host.isBlank() || port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid remote address");
        this.port = port;
        this.codec = Objects.requireNonNull(codec, "codec");
        this.type = RemoteProtocol.type(codec.type());
        this.timeoutNanos = RemoteProtocol.timeout(timeout);
    }

    @Override
    public O execute(I request, Workplace workplace) throws Exception {
        Objects.requireNonNull(workplace, "workplace").checkCancelled();
        Socket connection = new Socket();
        FutureTask<O> exchange = new FutureTask<>(() -> exchange(connection, request, workplace));
        Thread thread = Thread.ofVirtual().name("remote-job-" + workplace.jobId()).unstarted(exchange);
        long started = System.nanoTime();
        try {
            try (connection) {
                thread.start();
                try {
                    for (;;) {
                        workplace.checkCancelled();
                        long remaining = timeoutNanos - (System.nanoTime() - started);
                        if (remaining <= 0)
                            throw new SocketTimeoutException("Remote job deadline exceeded; outcome may be unknown");
                        try {
                            return exchange.get(Math.min(remaining,
                                            TimeUnit.MILLISECONDS.toNanos(RemoteProtocol.POLL_MILLIS)),
                                    TimeUnit.NANOSECONDS);
                        } catch (TimeoutException exception) {
                            continue;
                        } catch (ExecutionException exception) {
                            if (exception.getCause() instanceof Exception cause)
                                throw cause;
                            if (exception.getCause() instanceof Error cause)
                                throw cause;
                            throw new IllegalStateException(exception.getCause());
                        }
                    }
                } finally {
                    exchange.cancel(true);
                }
            }
        } finally {
            RemoteProtocol.join(thread);
        }
    }

    private O exchange(Socket connection, I request, Workplace workplace) throws Exception {
        byte[] body = RemoteProtocol.encode(output -> {
            output.writeInt(RemoteProtocol.MAGIC);
            output.writeLong(workplace.jobId().getMostSignificantBits());
            output.writeLong(workplace.jobId().getLeastSignificantBits());
            output.writeUTF(type);
            codec.writeRequest(request, output);
        });
        workplace.checkCancelled();
        connection.connect(new InetSocketAddress(host, port), RemoteProtocol.IO_TIMEOUT_MILLIS);
        try (SSLSocket socket = (SSLSocket) tls.getSocketFactory()
                .createSocket(connection, host, port, true)) {
            socket.setSoTimeout(RemoteProtocol.IO_TIMEOUT_MILLIS);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            RemoteProtocol.write(output, RemoteProtocol.REQUEST, body);
            for (;;) {
                workplace.checkCancelled();
                RemoteProtocol.Frame frame = RemoteProtocol.read(input);
                switch (frame.kind()) {
                    case RemoteProtocol.HEARTBEAT -> {
                        if (frame.body().length != 0)
                            throw new IOException("Invalid heartbeat");
                    }
                    case RemoteProtocol.PROGRESS ->
                            workplace.reportProgress(RemoteProtocol.decode(frame.body(), data -> data.readUTF()));
                    case RemoteProtocol.RESULT -> {
                        return RemoteProtocol.decode(frame.body(), codec::readResult);
                    }
                    case RemoteProtocol.FAILURE -> throw RemoteProtocol.decode(frame.body(),
                            data -> new RemoteExecutionException(data.readUTF(), data.readUTF()));
                    default -> throw new IOException("Unexpected remote response: " + frame.kind());
                }
            }
        }
    }

    public static final class RemoteExecutionException extends IOException {
        private static final long serialVersionUID = 1L;
        private final String remoteType;

        private RemoteExecutionException(String remoteType, String message) {
            super(remoteType + ": " + message);
            this.remoteType = remoteType;
        }

        public String remoteType() {
            return remoteType;
        }
    }

}