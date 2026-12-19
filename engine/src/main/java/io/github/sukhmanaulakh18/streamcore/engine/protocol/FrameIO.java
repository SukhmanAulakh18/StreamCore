package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Length-prefixed frame reading and writing on plain streams. */
public final class FrameIO {
    /** Smallest valid request frame: apiKey + apiVersion + correlationId. */
    public static final int MIN_REQUEST_FRAME_BYTES = 8;

    private FrameIO() {}

    public static ByteBuffer readFrame(InputStream in, int maxFrameBytes) throws IOException {
        return readFrame(in, maxFrameBytes, MIN_REQUEST_FRAME_BYTES);
    }

    /**
     * Reads one frame body (without the size prefix). Returns null on clean EOF before a frame begins.
     * The size is validated before the body is read or allocated.
     */
    public static ByteBuffer readFrame(InputStream in, int maxFrameBytes, int minFrameBytes) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        byte[] hdr = new byte[4];
        hdr[0] = (byte) first;
        readFully(in, hdr, 1, 3);
        int size = ((hdr[0] & 0xFF) << 24) | ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        if (size < minFrameBytes) {
            throw new MalformedFrameException("frame size " + size + " below minimum " + minFrameBytes);
        }
        if (size > maxFrameBytes) {
            throw new FrameTooLargeException("frame size " + size + " exceeds maximum " + maxFrameBytes);
        }
        byte[] body = new byte[size];
        readFully(in, body, 0, size);
        return ByteBuffer.wrap(body);
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int n = in.read(b, off + done, len - done);
            if (n < 0) {
                throw new EOFException("EOF after " + done + " of " + len + " bytes");
            }
            done += n;
        }
    }

    /** Writes a complete frame (as produced by Codec, size prefix included) and flushes. */
    public static void writeFrame(OutputStream out, ByteBuffer frame) throws IOException {
        ByteBuffer d = frame.duplicate();
        if (d.hasArray()) {
            out.write(d.array(), d.arrayOffset() + d.position(), d.remaining());
        } else {
            byte[] b = new byte[d.remaining()];
            d.get(b);
            out.write(b);
        }
        out.flush();
    }
}
