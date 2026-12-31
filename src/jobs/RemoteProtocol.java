package jobs;

import java.io.*;
import java.time.Duration;
import java.util.UUID;

final class RemoteProtocol {

    static final int MAGIC = 0x4a524a31;
    static final int REQUEST = 1, HEARTBEAT = 2, PROGRESS = 3, RESULT = 4, FAILURE = 5;
    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int IO_TIMEOUT_MILLIS = 10_000, POLL_MILLIS = 200;

    private RemoteProtocol() { }

    record Frame(int kind, byte[] body) { }
    record Request(UUID id, String type, byte[] body) { }

    @FunctionalInterface
    interface Writer {
        void write(DataOutputStream output) throws IOException;
    }

    @FunctionalInterface
    interface Reader<T> {
        T read(DataInputStream input) throws IOException;
    }

    static byte[] encode(Writer writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                checkLength(1);
                bytes.write(value);
            }

            @Override
            public void write(byte[] buffer, int offset, int length) throws IOException {
                checkLength(length);
                bytes.write(buffer, offset, length);
            }

            private void checkLength(int length) throws IOException {
                if (length < 0 || length > MAX_BYTES - bytes.size())
                    throw new IOException("Remote message exceeds " + MAX_BYTES + " bytes");
            }
        })) {
            writer.write(output);
        }
        return bytes.toByteArray();
    }

    static <T> T decode(byte[] bytes, Reader<T> reader) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            T value = reader.read(input);
            if (input.available() != 0)
                throw new IOException("Trailing data in remote message");
            return value;
        }
    }

    static void write(DataOutputStream output, int kind, byte[] body) throws IOException {
        if (body.length > MAX_BYTES)
            throw new IOException("Remote message exceeds " + MAX_BYTES + " bytes");
        output.writeByte(kind);
        output.writeInt(body.length);
        output.write(body);
        output.flush();
    }

    static Frame read(DataInputStream input) throws IOException {
        int kind = input.readUnsignedByte();
        int length = input.readInt();
        if (length < 0 || length > MAX_BYTES)
            throw new IOException("Invalid remote message length: " + length);
        byte[] body = new byte[length];
        input.readFully(body);
        return new Frame(kind, body);
    }

    static Request request(Frame frame) throws IOException {
        if (frame.kind() != REQUEST)
            throw new IOException("Expected a request");
        return decode(frame.body(), input -> {
            if (input.readInt() != MAGIC)
                throw new IOException("Unsupported remote protocol");
            UUID id = new UUID(input.readLong(), input.readLong());
            return new Request(id, input.readUTF(), input.readAllBytes());
        });
    }

    static String type(String type) {
        if (type == null || !type.matches("[a-z][a-z0-9.-]{0,63}"))
            throw new IllegalArgumentException("Invalid remote task type");
        return type;
    }

    static long timeout(Duration duration) {
        long nanos = duration.toNanos();
        if (nanos <= 0)
            throw new IllegalArgumentException("Timeout must be positive");
        return nanos;
    }

    static String text(String text) {
        return text.length() > 8000 ? text.substring(0, 8000) : text;
    }

    static void join(Thread thread) {
        boolean interrupted = false;
        for (;;) {
            try {
                thread.join();
                break;
            } catch (InterruptedException exception) {
                interrupted = true;
            }
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }

}