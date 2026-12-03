package top.niunaijun.blackboxa.bridge;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

final class AdbProtocol {
    static final int A_SYNC = 0x434e5953;
    static final int A_CNXN = 0x4e584e43;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;
    static final int A_AUTH = 0x48545541;

    static final int VERSION_SKIP_CHECKSUM = 0x01000001;
    static final int MAX_DATA = 256 * 1024;
    private static final byte[] EOF_SENTINEL = new byte[0];

    interface StreamContext {
        InputStream input();
        OutputStream output();
        boolean isClosed();
    }

    interface StreamHandler {
        void handle(String service, StreamContext stream);
    }

    static final class Packet {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] payload;

        Packet(int command, int arg0, int arg1, byte[] payload) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload == null ? new byte[0] : payload;
        }
    }

    static Packet readPacket(InputStream input, int maxPayload) throws IOException {
        byte[] header = readFully(input, 24);
        ByteBuffer buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buf.getInt();
        int arg0 = buf.getInt();
        int arg1 = buf.getInt();
        int length = buf.getInt();
        buf.getInt(); // checksum (ignored for v0x01000001+)
        int magic = buf.getInt();
        if (magic != (command ^ 0xffffffff)) {
            throw new IOException("ADB invalid magic");
        }
        if (length < 0 || length > maxPayload) {
            throw new IOException("ADB invalid payload length: " + length);
        }
        byte[] payload = length == 0 ? new byte[0] : readFully(input, length);
        return new Packet(command, arg0, arg1, payload);
    }

    static void writePacket(OutputStream output, int command, int arg0, int arg1, byte[] payload)
            throws IOException {
        byte[] data = payload == null ? new byte[0] : payload;
        int sum = 0;
        for (byte b : data) {
            sum += (b & 0xff);
        }
        ByteBuffer buf = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(command);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(data.length);
        buf.putInt(sum);
        buf.putInt(command ^ 0xffffffff);
        if (data.length > 0) buf.put(data);
        synchronized (output) {
            output.write(buf.array());
            output.flush();
        }
    }

    static byte[] readFully(InputStream input, int length) throws IOException {
        byte[] out = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = input.read(out, offset, length - offset);
            if (read < 0) throw new EOFException("Unexpected EOF");
            offset += read;
        }
        return out;
    }

    static final class Session implements Runnable {
        private final Socket socket;
        private final String banner;
        private final StreamHandler handler;
        private final ExecutorService workers;
        private final Runnable onClosed;
        private final AtomicInteger nextLocalId = new AtomicInteger(1);
        private final Map<Integer, AdbStream> streams = new ConcurrentHashMap<>();
        private OutputStream rawOut;
        private volatile int maxWriteData = MAX_DATA;
        private volatile boolean connected;
        private volatile boolean closed;

        Session(Socket socket, String banner, StreamHandler handler,
                ExecutorService workers, Runnable onClosed) {
            this.socket = socket;
            this.banner = banner;
            this.handler = handler;
            this.workers = workers;
            this.onClosed = onClosed;
        }

        @Override
        public void run() {
            try {
                InputStream in = socket.getInputStream();
                rawOut = socket.getOutputStream();
                while (!closed) {
                    Packet packet = readPacket(in, MAX_DATA);
                    if (!handlePacket(packet)) break;
                }
            } catch (Exception ignored) {
            } finally {
                close();
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            for (AdbStream stream : streams.values()) {
                stream.markRemoteClosed();
            }
            streams.clear();
            try { socket.close(); } catch (Exception ignored) {}
            if (onClosed != null) onClosed.run();
        }

        private boolean handlePacket(Packet packet) throws IOException {
            switch (packet.command) {
                case A_CNXN: {
                    int version = Math.min(packet.arg0, VERSION_SKIP_CHECKSUM);
                    if (version < 0x01000000) version = VERSION_SKIP_CHECKSUM;
                    int clientMax = packet.arg1 > 0 ? packet.arg1 : MAX_DATA;
                    maxWriteData = Math.max(4096, Math.min(MAX_DATA, clientMax));
                    connected = true;
                    byte[] payload = (banner + "\0").getBytes(StandardCharsets.UTF_8);
                    writePacket(rawOut, A_CNXN, version, maxWriteData, payload);
                    return true;
                }
                case A_SYNC:
                    return true;
                case A_OPEN: {
                    if (!connected) return false;
                    int remoteId = packet.arg0;
                    String service = decodeCString(packet.payload);
                    int localId = nextLocalId.getAndIncrement();
                    AdbStream stream = new AdbStream(localId, remoteId);
                    streams.put(localId, stream);
                    writePacket(rawOut, A_OKAY, localId, remoteId, null);
                    workers.execute(() -> {
                        try {
                            handler.handle(service, stream);
                        } catch (Exception ignored) {
                        } finally {
                            stream.closeFromServer();
                            streams.remove(localId);
                        }
                    });
                    return true;
                }
                case A_OKAY: {
                    AdbStream stream = streams.get(packet.arg1);
                    if (stream != null) stream.onRemoteOkay();
                    return true;
                }
                case A_WRTE: {
                    AdbStream stream = streams.get(packet.arg1);
                    if (stream != null) {
                        stream.enqueueInput(packet.payload);
                        writePacket(rawOut, A_OKAY, stream.localId, stream.remoteId, null);
                    }
                    return true;
                }
                case A_CLSE: {
                    AdbStream stream = streams.remove(packet.arg1);
                    if (stream != null) stream.markRemoteClosed();
                    return true;
                }
                default:
                    return false;
            }
        }

        private static String decodeCString(byte[] payload) {
            int len = payload.length;
            while (len > 0 && payload[len - 1] == 0) len--;
            return new String(payload, 0, len, StandardCharsets.UTF_8);
        }

        private final class AdbStream implements StreamContext {
            final int localId;
            final int remoteId;
            private final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
            private final Object writeLock = new Object();
            private boolean readyToWrite = true;
            private volatile boolean streamClosed;
            private volatile boolean sentClose;

            final InputStream input = new InputStream() {
                private byte[] current;
                private int pos;
                private boolean eof;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int r = read(one, 0, 1);
                    return r < 0 ? -1 : (one[0] & 0xff);
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (b == null) throw new NullPointerException();
                    if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
                    if (len == 0) return 0;
                    if (eof) return -1;
                    while (current == null || pos >= current.length) {
                        byte[] next;
                        try {
                            next = queue.take();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted");
                        }
                        if (next == EOF_SENTINEL) {
                            eof = true;
                            return -1;
                        }
                        current = next;
                        pos = 0;
                    }
                    int copy = Math.min(len, current.length - pos);
                    System.arraycopy(current, pos, b, off, copy);
                    pos += copy;
                    return copy;
                }

                @Override
                public void close() {
                    markRemoteClosed();
                }
            };

            final OutputStream output = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (b == null) throw new NullPointerException();
                    if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
                    int remaining = len;
                    int cursor = off;
                    while (remaining > 0) {
                        int chunk = Math.min(remaining, maxWriteData);
                        byte[] slice = new byte[chunk];
                        System.arraycopy(b, cursor, slice, 0, chunk);
                        sendChunk(slice);
                        cursor += chunk;
                        remaining -= chunk;
                    }
                }

                @Override
                public void close() {
                    closeFromServer();
                }
            };

            AdbStream(int localId, int remoteId) {
                this.localId = localId;
                this.remoteId = remoteId;
            }

            @Override
            public InputStream input() {
                return input;
            }

            @Override
            public OutputStream output() {
                return output;
            }

            @Override
            public boolean isClosed() {
                return streamClosed || closed;
            }

            void enqueueInput(byte[] data) {
                if (!streamClosed && data != null && data.length > 0) {
                    queue.offer(data);
                }
            }

            void onRemoteOkay() {
                synchronized (writeLock) {
                    readyToWrite = true;
                    writeLock.notifyAll();
                }
            }

            void markRemoteClosed() {
                if (streamClosed) return;
                streamClosed = true;
                queue.offer(EOF_SENTINEL);
                synchronized (writeLock) {
                    writeLock.notifyAll();
                }
            }

            void closeFromServer() {
                markRemoteClosed();
                boolean shouldSendClose = false;
                synchronized (writeLock) {
                    if (!sentClose) {
                        sentClose = true;
                        shouldSendClose = true;
                    }
                }
                if (shouldSendClose) {
                    try {
                        writePacket(rawOut, A_CLSE, localId, remoteId, null);
                    } catch (IOException ignored) {}
                }
            }

            private void sendChunk(byte[] slice) throws IOException {
                long deadline = System.currentTimeMillis() + 30_000L;
                synchronized (writeLock) {
                    while (!readyToWrite && !streamClosed && !closed) {
                        long waitMs = deadline - System.currentTimeMillis();
                        if (waitMs <= 0) throw new IOException("ADB write timeout");
                        try {
                            writeLock.wait(waitMs);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted");
                        }
                    }
                    if (streamClosed || closed) throw new IOException("ADB stream closed");
                    readyToWrite = false;
                }
                writePacket(rawOut, A_WRTE, localId, remoteId, slice);
            }
        }
    }
}
