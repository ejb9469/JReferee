package jobs;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded receiving service for explicitly registered, trusted task types. */
public final class RemoteWorkerServer implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(RemoteWorkerServer.class.getName());

    private final SSLServerSocket listener;
    private final LocalWorkforce workforce;
    private final ExecutorService connections = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private final Set<SSLSocket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<String, Submission> registrations = new HashMap<>();
    private final ThreadLocal<Boolean> executing = new ThreadLocal<>();
    private final Semaphore capacity;
    private final long timeoutNanos;
    private final CountDownLatch terminated = new CountDownLatch(1);
    private volatile boolean closed;
    private boolean started;

    private record WireResult(byte[] body) implements JobResult { }

    @FunctionalInterface
    private interface Submission {
        Job<WireResult> submit(UUID id, byte[] body);
    }

    public RemoteWorkerServer(
            SSLContext tls, InetSocketAddress address, int parallelism, int queueCapacity, Duration timeout
    ) throws IOException {
        if (parallelism < 1 || queueCapacity < 1)
            throw new IllegalArgumentException("Parallelism and queue capacity must be positive");
        timeoutNanos = RemoteProtocol.timeout(timeout);
        capacity = new Semaphore(Math.addExact(parallelism, queueCapacity));
        listener = (SSLServerSocket) Objects.requireNonNull(tls, "tls")
                .getServerSocketFactory().createServerSocket();
        try {
            listener.setNeedClientAuth(true);
            listener.bind(Objects.requireNonNull(address, "address"));
        } catch (IOException | RuntimeException exception) {
            try {
                listener.close();
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
        workforce = new LocalWorkforce(parallelism, queueCapacity);
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public synchronized <I extends JobRequest<O>, O extends JobResult> RemoteWorkerServer register(
            RemoteCodec<I, O> codec, Worker<I, O> worker
    ) {
        if (started || closed)
            throw new IllegalStateException("Register workers before serving");
        Objects.requireNonNull(worker, "worker");
        String type = RemoteProtocol.type(Objects.requireNonNull(codec, "codec").type());
        Submission submission = (id, body) -> workforce.submit(
                (JobRequest<WireResult> ignored, Workplace local) -> {
                    executing.set(Boolean.TRUE);
                    try {
                        I request = RemoteProtocol.decode(body, codec::readRequest);
                        Workplace remote = new Workplace() {
                            public UUID jobId() { return id; }
                            public void reportProgress(String message) { local.reportProgress(message); }
                            public void checkCancelled() throws InterruptedException { local.checkCancelled(); }
                        };
                        O result = worker.execute(request, remote);
                        return new WireResult(RemoteProtocol.encode(output -> codec.writeResult(result, output)));
                    } finally {
                        executing.remove();
                    }
                }, null);
        if (registrations.putIfAbsent(type, submission) != null)
            throw new IllegalArgumentException("Duplicate remote task type: " + type);
        return this;
    }

    public int port() {
        return listener.getLocalPort();
    }

    public void serve() throws IOException {
        Map<String, Submission> handlers;
        synchronized (this) {
            if (started || closed || registrations.isEmpty())
                throw new IllegalStateException("Server is closed, already started, or has no workers");
            started = true;
            handlers = Map.copyOf(registrations);
        }
        while (!closed) {
            try {
                dispatch((SSLSocket) listener.accept(), handlers);
            } catch (IOException exception) {
                if (!closed)
                    throw exception;
            }
        }
    }

    private synchronized void dispatch(SSLSocket socket, Map<String, Submission> handlers) {
        if (closed || !capacity.tryAcquire()) {
            closeSocket(socket);
            if (!closed)
                LOG.log(System.Logger.Level.WARNING, "Remote connection capacity exhausted");
            return;
        }
        sockets.add(socket);
        connections.execute(() -> handle(socket, handlers));
    }

    private void handle(SSLSocket socket, Map<String, Submission> handlers) {
        AtomicReference<Job<WireResult>> active = new AtomicReference<>();
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            Job<?> job = active.get();
            if (job != null)
                job.cancel(true);
            closeSocket(socket);
        }, timeoutNanos, TimeUnit.NANOSECONDS);
        Job<WireResult> job = null;
        try (socket) {
            socket.setSoTimeout(RemoteProtocol.IO_TIMEOUT_MILLIS);
            socket.startHandshake();
            DataInputStream input = new DataInputStream(socket.getInputStream());
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            RemoteProtocol.Request request = RemoteProtocol.request(RemoteProtocol.read(input));
            Submission submission = handlers.get(request.type());
            if (submission == null) {
                failure(output, new IllegalArgumentException("Unsupported task type: " + request.type()));
                return;
            }
            try {
                job = submission.submit(request.id(), request.body());
                active.set(job);
                if (socket.isClosed())
                    job.cancel(true);
                socket.setSoTimeout(RemoteProtocol.POLL_MILLIS);
                for (;;) {
                    try {
                        WireResult result = job.get(RemoteProtocol.POLL_MILLIS, TimeUnit.MILLISECONDS);
                        progress(output, job);
                        RemoteProtocol.write(output, RemoteProtocol.RESULT, result.body());
                        return;
                    } catch (TimeoutException exception) {
                        progress(output, job);
                        try {
                            if (input.read() == -1)
                                return;
                            throw new IOException("Unexpected data after request");
                        } catch (SocketTimeoutException waiting) {
                            continue;
                        }
                    }
                }
            } catch (ExecutionException exception) {
                progress(output, job);
                failure(output, exception.getCause());
            } catch (RejectedExecutionException | CancellationException exception) {
                failure(output, exception);
            }
        } catch (IOException exception) {
            if (!closed)
                LOG.log(System.Logger.Level.WARNING, "Remote connection failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            if (job != null)
                job.cancel(closed || Thread.currentThread().isInterrupted());
            deadline.cancel(false);
            sockets.remove(socket);
            capacity.release();
        }
    }

    private static void progress(DataOutputStream output, Job<?> job) throws IOException {
        Optional<String> message = job.progress();
        if (message.isPresent())
            RemoteProtocol.write(output, RemoteProtocol.PROGRESS,
                    RemoteProtocol.encode(data -> data.writeUTF(RemoteProtocol.text(message.orElseThrow()))));
        else
            RemoteProtocol.write(output, RemoteProtocol.HEARTBEAT, new byte[0]);
    }

    private static void failure(DataOutputStream output, Throwable failure) throws IOException {
        LOG.log(System.Logger.Level.WARNING, "Remote task failed", failure);
        RemoteProtocol.write(output, RemoteProtocol.FAILURE, RemoteProtocol.encode(data -> {
            data.writeUTF(failure.getClass().getName());
            data.writeUTF(RemoteProtocol.text(Objects.toString(failure.getMessage(), "")));
        }));
    }

    private static void closeSocket(Closeable socket) {
        try {
            socket.close();
        } catch (IOException exception) {
            LOG.log(System.Logger.Level.WARNING, "Could not close remote socket", exception);
        }
    }

    @Override
    public void close() {
        if (Boolean.TRUE.equals(executing.get()))
            throw new IllegalStateException("A worker cannot close its own server");
        boolean owner;
        synchronized (this) {
            owner = !closed;
            if (owner) {
                closed = true;
                closeSocket(listener);
                sockets.forEach(RemoteWorkerServer::closeSocket);
                connections.shutdown();
            }
        }
        if (owner) {
            try {
                connections.close();
                deadlines.shutdownNow();
                deadlines.close();
                workforce.close();
            } finally {
                terminated.countDown();
            }
        } else {
            boolean interrupted = false;
            for (;;) {
                try {
                    terminated.await();
                    break;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

}