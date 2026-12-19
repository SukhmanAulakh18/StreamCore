package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Growable big-endian writer for frame bodies. */
public final class ProtocolWriter {
    private byte[] data = new byte[64];
    private int size;

    private void ensure(int extra) {
        long need = (long) size + extra;
        if (need > Integer.MAX_VALUE - 8) {
            throw new IllegalStateException("frame too large");
        }
        if (need > data.length) {
            data = Arrays.copyOf(data, (int) Math.max(need, Math.min((long) data.length * 2, Integer.MAX_VALUE - 8)));
        }
    }

    public int size() {
        return size;
    }

    public ProtocolWriter writeInt8(int v) {
        ensure(1);
        data[size++] = (byte) v;
        return this;
    }

    public ProtocolWriter writeInt16(int v) {
        ensure(2);
        data[size++] = (byte) (v >>> 8);
        data[size++] = (byte) v;
        return this;
    }

    public ProtocolWriter writeInt32(int v) {
        ensure(4);
        for (int s = 24; s >= 0; s -= 8) {
            data[size++] = (byte) (v >>> s);
        }
        return this;
    }

    public ProtocolWriter writeInt64(long v) {
        ensure(8);
        for (int s = 56; s >= 0; s -= 8) {
            data[size++] = (byte) (v >>> s);
        }
        return this;
    }

    public ProtocolWriter writeString(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length > Short.MAX_VALUE) {
            throw new IllegalArgumentException("string longer than 32767 bytes");
        }
        return writeStringBytes(b);
    }

    ProtocolWriter writeStringBytes(byte[] b) {
        writeInt16(b.length);
        return raw(b);
    }

    public ProtocolWriter writeBytes(byte[] b) {
        if (b == null) {
            throw new IllegalArgumentException("BYTES must not be null");
        }
        writeInt32(b.length);
        return raw(b);
    }

    public ProtocolWriter writeNullableBytes(byte[] b) {
        if (b == null) {
            return writeInt32(-1);
        }
        return writeBytes(b);
    }

    private ProtocolWriter raw(byte[] b) {
        ensure(b.length);
        System.arraycopy(b, 0, data, size, b.length);
        size += b.length;
        return this;
    }

    /** Returns a read-only-position-0 buffer over a copy of the written bytes. */
    public ByteBuffer toByteBuffer() {
        return ByteBuffer.wrap(Arrays.copyOf(data, size)).order(ByteOrder.BIG_ENDIAN);
    }
}
