package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Bounds-checked reader over one frame body. Every length and count is validated against the bytes
 * remaining before anything is allocated. All violations throw {@link MalformedFrameException}.
 */
public final class ProtocolReader {
    private final ByteBuffer buf;

    public ProtocolReader(ByteBuffer buf) {
        this.buf = buf.duplicate().order(ByteOrder.BIG_ENDIAN);
    }

    public int remaining() {
        return buf.remaining();
    }

    private void need(int n) {
        if (buf.remaining() < n) {
            throw new MalformedFrameException("truncated frame: need " + n + " bytes, have " + buf.remaining());
        }
    }

    public byte readInt8() {
        need(1);
        return buf.get();
    }

    public short readInt16() {
        need(2);
        return buf.getShort();
    }

    public int readInt32() {
        need(4);
        return buf.getInt();
    }

    public long readInt64() {
        need(8);
        return buf.getLong();
    }

    public String readString() {
        int len = readInt16();
        if (len < 0) {
            throw new MalformedFrameException("negative string length");
        }
        need(len);
        ByteBuffer slice = buf.slice(buf.position(), len);
        buf.position(buf.position() + len);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(slice)
                    .toString();
        } catch (CharacterCodingException e) {
            throw new MalformedFrameException("invalid UTF-8 in string");
        }
    }

    public byte[] readBytes() {
        int len = readInt32();
        if (len < 0) {
            throw new MalformedFrameException("negative bytes length");
        }
        return take(len);
    }

    /** Returns null for length -1. */
    public byte[] readNullableBytes() {
        int len = readInt32();
        if (len == -1) {
            return null;
        }
        if (len < -1) {
            throw new MalformedFrameException("invalid nullable bytes length " + len);
        }
        return take(len);
    }

    private byte[] take(int len) {
        need(len);
        byte[] out = new byte[len];
        buf.get(out);
        return out;
    }

    /** Reads an array count and rejects counts that cannot fit in the remaining bytes. */
    public int readArrayCount(int minItemBytes) {
        if (minItemBytes < 1) {
            throw new IllegalArgumentException("minItemBytes must be >= 1");
        }
        int count = readInt32();
        if (count < 0) {
            throw new MalformedFrameException("negative array count");
        }
        if ((long) count * minItemBytes > buf.remaining()) {
            throw new MalformedFrameException("array count " + count + " exceeds remaining bytes");
        }
        return count;
    }

    /** Fails if unread bytes remain. */
    public void expectEnd() {
        if (buf.hasRemaining()) {
            throw new MalformedFrameException("trailing bytes: " + buf.remaining());
        }
    }
}
