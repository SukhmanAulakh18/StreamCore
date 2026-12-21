package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Version-1 binary record layout (big-endian). See docs/engine/storage-format.md.
 *
 * <pre>
 * length    int32   bytes that follow this field
 * crc       int32   CRC32C of every byte after this field
 * magic     int8    format version, currently 1
 * attrs     int8    reserved, must be 0
 * offset    int64
 * timestamp int64   epoch millis
 * keyLen    int32   -1 means null key
 * valueLen  int32
 * key       bytes
 * value     bytes
 * </pre>
 */
public final class RecordFormat {

    public static final byte MAGIC_V1 = 1;
    /** Size of the length prefix. */
    public static final int LENGTH_FIELD = 4;
    /** Bytes after the length prefix that every record has, before key and value. */
    public static final int FIXED_BODY = 4 + 1 + 1 + 8 + 8 + 4 + 4;
    /** Smallest complete record on disk. */
    public static final int MIN_RECORD_SIZE = LENGTH_FIELD + FIXED_BODY;

    /**
     * Hard upper bound on one encoded record that recovery and reads will accept (64 MiB). It only guards against
     * allocating from a corrupt length prefix; the configured {@code maxRecordBytes} limits new appends only, so
     * lowering it never makes already-acknowledged records unreadable.
     */
    public static final int MAX_RECORD_SIZE = 64 << 20;

    private static final int CRC_START = LENGTH_FIELD + 4;

    private RecordFormat() {}

    /** Total bytes the record occupies on disk. */
    public static int sizeOf(byte[] key, byte[] value) {
        return MIN_RECORD_SIZE + (key == null ? 0 : key.length) + value.length;
    }

    /** Writes one record at the buffer's position and advances it. */
    public static void write(ByteBuffer buf, long offset, long timestamp, byte[] key, byte[] value) {
        int start = buf.position();
        int size = sizeOf(key, value);
        buf.putInt(size - LENGTH_FIELD);
        buf.putInt(0); // crc placeholder
        buf.put(MAGIC_V1);
        buf.put((byte) 0);
        buf.putLong(offset);
        buf.putLong(timestamp);
        buf.putInt(key == null ? -1 : key.length);
        buf.putInt(value.length);
        if (key != null) buf.put(key);
        buf.put(value);
        buf.putInt(start + LENGTH_FIELD, crc(buf, start + CRC_START, start + size));
    }

    /**
     * Decodes the record that starts at {@code buf.position()} and spans to {@code buf.limit()}.
     * The buffer must hold exactly one whole record; the length prefix was already checked by the caller.
     *
     * @throws CorruptRecordException when the checksum, version or internal lengths are wrong
     */
    public static Record read(ByteBuffer buf) {
        int start = buf.position();
        int end = buf.limit();
        int bodyLength = buf.getInt(start);
        if (bodyLength < FIXED_BODY || start + LENGTH_FIELD + bodyLength != end) {
            throw new CorruptRecordException("bad record length " + bodyLength);
        }
        int storedCrc = buf.getInt(start + LENGTH_FIELD);
        if (storedCrc != crc(buf, start + CRC_START, end)) {
            throw new CorruptRecordException("CRC32C mismatch");
        }
        buf.position(start + CRC_START);
        byte magic = buf.get();
        if (magic != MAGIC_V1) throw new CorruptRecordException("unsupported record version " + magic);
        if (buf.get() != 0) throw new CorruptRecordException("unknown attribute bits");
        long offset = buf.getLong();
        long timestamp = buf.getLong();
        int keyLen = buf.getInt();
        int valueLen = buf.getInt();
        int keyBytes = keyLen == -1 ? 0 : keyLen;
        if (keyLen < -1 || valueLen < 0 || (long) keyBytes + valueLen != end - buf.position()) {
            throw new CorruptRecordException("key/value lengths do not match record length");
        }
        byte[] key = null;
        if (keyLen >= 0) {
            key = new byte[keyLen];
            buf.get(key);
        }
        byte[] value = new byte[valueLen];
        buf.get(value);
        return new Record(offset, timestamp, key, value);
    }

    /**
     * Decodes the record in {@code buf[start, start + size)}. The buffer's limit is restored; its position is not
     * meaningful afterwards.
     */
    public static Record read(ByteBuffer buf, int start, int size) {
        int savedLimit = buf.limit();
        buf.limit(start + size).position(start);
        try {
            return read(buf);
        } finally {
            buf.limit(savedLimit);
        }
    }

    private static int crc(ByteBuffer buf, int from, int to) {
        CRC32C crc = new CRC32C();
        crc.update(buf.duplicate().position(from).limit(to));
        return (int) crc.getValue();
    }
}
