package io.github.sukhmanaulakh18.streamcore.engine.server;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * Socket input that enforces a total deadline per frame. Between frames the socket's read timeout is the idle
 * timeout. Once the first bytes of a frame arrive ({@link #arm()} is implicit on the first successful read after
 * {@link #awaitFrame()}), every later read is bounded by what remains of {@code frameTimeoutNanos}, so a client that
 * trickles one byte at a time is cut off after the total deadline instead of holding a connection forever.
 * Used by one connection thread only.
 */
final class DeadlineInputStream extends InputStream {
    private final Socket socket;
    private final InputStream in;
    private final int idleMillis;
    private final long frameTimeoutNanos;
    private boolean armed;
    private long deadline;

    DeadlineInputStream(Socket socket, int idleMillis, long frameTimeoutNanos) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.idleMillis = idleMillis;
        this.frameTimeoutNanos = frameTimeoutNanos;
    }

    /** The next frame has not started: wait up to the idle timeout for its first byte. */
    void awaitFrame() {
        armed = false;
    }

    /** Starts the frame clock now (the first bytes of the frame are already buffered). */
    void arm() {
        if (!armed) {
            armed = true;
            deadline = System.nanoTime() + frameTimeoutNanos;
        }
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int timeout = idleMillis;
        if (armed) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("frame not completed within the frame timeout");
            timeout = (int) Math.max(1, Math.min(idleMillis, remaining / 1_000_000 + 1));
        }
        socket.setSoTimeout(timeout);
        int n = in.read(b, off, len);
        if (n > 0) arm();
        return n;
    }
}
