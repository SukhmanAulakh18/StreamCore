package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;

/**
 * One {@code .log} file of records plus its sparse {@code .index} file.
 * Not thread-safe for writers: {@link Log} serialises appends. Reads may run concurrently with
 * one append, bounded by offsets the log has already published.
 */
final class Segment implements Closeable {

    /** Largest read-ahead window; a record bigger than this gets a window of its own size. */
    private static final int READ_CHUNK_CAP = 64 * 1024;
    private static final int INDEX_ENTRY_BYTES = 8; // int32 relative offset + int32 file position

    final long baseOffset;
    private final Path logPath;
    private final Path indexPath;
    private final LogConfig config;
    private final FileChannel log;
    private final FileChannel index;

    private int[] indexRelOffsets = new int[64];
    private int[] indexPositions = new int[64];
    private int indexCount;
    private int bytesSinceIndexEntry;

    /** Bytes of valid records; written by the appender, read by readers. */
    private volatile int size;
    private volatile long nextOffset;

    private Segment(Path dir, long baseOffset, LogConfig config) throws IOException {
        this.baseOffset = baseOffset;
        this.config = config;
        this.logPath = dir.resolve(fileName(baseOffset, ".log"));
        this.indexPath = dir.resolve(fileName(baseOffset, ".index"));
        this.log = FileChannel.open(logPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        this.index = FileChannel.open(indexPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        this.nextOffset = baseOffset;
    }

    static String fileName(long baseOffset, String suffix) {
        return String.format("%020d%s", baseOffset, suffix);
    }

    static Segment create(Path dir, long baseOffset, LogConfig config) throws IOException {
        return new Segment(dir, baseOffset, config);
    }

    /**
     * Opens the newest segment. Every record is re-validated; the first invalid or incomplete
     * record and everything after it are truncated, because a crash can leave a torn write there, unless a valid
     * record follows the bad one (mid-file damage), which throws {@link CorruptLogException}.
     * The sparse index is rebuilt from the records rather than trusted.
     */
    static Segment openActive(Path dir, long baseOffset, LogConfig config) throws IOException {
        Segment s = new Segment(dir, baseOffset, config);
        try {
            s.scanFrom(0, baseOffset, true, true);
            s.rewriteIndexFile();
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
        return s;
    }

    /**
     * Opens an older, sealed segment without reading all of it: loads and spot-checks the index,
     * then validates only the records after the last index entry to find the next offset.
     * Damage found here is reported, never repaired, since these records were already acknowledged.
     */
    static Segment openSealed(Path dir, long baseOffset, LogConfig config) throws IOException {
        Segment s = new Segment(dir, baseOffset, config);
        try {
            if (!s.loadIndexFile()) {
                s.resetIndex();
                s.scanFrom(0, baseOffset, false, true);
                s.rewriteIndexFile();
            } else {
                int last = s.indexCount - 1;
                int from = last < 0 ? 0 : s.indexPositions[last];
                long expected = last < 0 ? baseOffset : baseOffset + s.indexRelOffsets[last];
                s.scanFrom(from, expected, false, false);
            }
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
        return s;
    }

    int size() {
        return size;
    }

    long nextOffset() {
        return nextOffset;
    }

    Path logPath() {
        return logPath;
    }

    boolean hasRoomFor(int recordBytes) {
        return size == 0 || (long) size + recordBytes <= config.segmentBytes();
    }

    /**
     * Writes already-encoded records. {@code recordSizes} gives each record's size in order,
     * so index entries land on record boundaries.
     */
    void append(ByteBuffer records, long firstOffset, List<Integer> recordSizes) throws IOException {
        if (firstOffset != nextOffset) {
            throw new IllegalStateException("expected offset " + nextOffset + " but got " + firstOffset);
        }
        int position = size;
        int indexBefore = indexCount;
        int recordPosition = position;
        long offset = firstOffset;
        for (int recordSize : recordSizes) {
            maybeAddIndexEntry(offset, recordPosition, recordSize);
            recordPosition += recordSize;
            offset++;
        }
        int written = 0;
        while (records.hasRemaining()) {
            written += log.write(records, position + written);
        }
        if (indexCount > indexBefore) {
            ByteBuffer entries = ByteBuffer.allocate((indexCount - indexBefore) * INDEX_ENTRY_BYTES);
            for (int i = indexBefore; i < indexCount; i++) {
                entries.putInt(indexRelOffsets[i]).putInt(indexPositions[i]);
            }
            entries.flip();
            long at = (long) indexBefore * INDEX_ENTRY_BYTES;
            while (entries.hasRemaining()) at += index.write(entries, at);
        }
        if (config.flushPolicy() == FlushPolicy.EVERY_APPEND) {
            log.force(false);
        }
        nextOffset = offset;
        size = position + written;
    }

    /**
     * Adds records with offsets in {@code [fromOffset, endOffset)} to {@code out} until adding
     * another would pass {@code maxBytes}. If {@code out} is empty one record is always added,
     * so a record larger than {@code maxBytes} cannot stall a reader.
     *
     * @return bytes added
     */
    int read(long fromOffset, long endOffset, int maxBytes, List<Record> out) throws IOException {
        int limit = size;
        int position = lookup(fromOffset);
        int added = 0;
        if (position >= limit) return 0;
        // The chunk covers what the caller asked for plus the records skipped between the index entry and
        // fromOffset (at most one index interval), so a single-record read is normally one pread of a few KiB.
        long want = (long) maxBytes + config.indexIntervalBytes();
        int capacity = (int) Math.min(Math.min(want, READ_CHUNK_CAP), limit - position);
        Chunk chunk = new Chunk(Math.max(capacity, RecordFormat.MIN_RECORD_SIZE), limit);
        chunk.filePos = position;
        while (position < limit) {
            if (limit - position < RecordFormat.LENGTH_FIELD) {
                throw new CorruptRecordException("unreadable record at position " + position + " in " + logPath);
            }
            chunk.ensure(RecordFormat.LENGTH_FIELD);
            int bodyLength = chunk.buf.getInt(chunk.p);
            long recordSize = (long) RecordFormat.LENGTH_FIELD + bodyLength;
            if (bodyLength < RecordFormat.FIXED_BODY || recordSize > RecordFormat.MAX_RECORD_SIZE
                    || position + recordSize > limit) {
                throw new CorruptRecordException("unreadable record at position " + position + " in " + logPath);
            }
            chunk.ensure((int) recordSize);
            Record r = RecordFormat.read(chunk.buf, chunk.p, (int) recordSize);
            if (r.offset() >= endOffset) break;
            if (r.offset() >= fromOffset) {
                if (!out.isEmpty() && added + recordSize > maxBytes) break;
                out.add(r);
                added += (int) recordSize;
            }
            position += (int) recordSize;
            chunk.p += (int) recordSize;
            chunk.filePos = position;
        }
        return added;
    }

    /**
     * Read-ahead window over the log file, local to one {@link #read} call (reads run concurrently, so it
     * must not be shared). {@code buf[p..end)} are the unread bytes and {@code filePos} is the file position of
     * {@code buf[p]}. It grows only for a record bigger than it.
     */
    private final class Chunk {
        ByteBuffer buf;
        int p;
        int end;
        int filePos;
        private final int limit;

        Chunk(int capacity, int limit) {
            this.buf = ByteBuffer.allocate(capacity);
            this.limit = limit;
        }

        /** Makes at least {@code need} bytes available at {@code p}; {@code need} must fit before the file limit. */
        void ensure(int need) throws IOException {
            int have = end - p;
            if (have >= need) return;
            if (buf.capacity() < need) {
                ByteBuffer bigger = ByteBuffer.allocate(need);
                System.arraycopy(buf.array(), p, bigger.array(), 0, have);
                buf = bigger;
            } else if (p > 0) {
                System.arraycopy(buf.array(), p, buf.array(), 0, have);
            }
            p = 0;
            int target = (int) Math.min(buf.capacity(), (long) limit - filePos);
            buf.clear().limit(target).position(have);
            while (buf.position() < target) {
                if (log.read(buf, (long) filePos + buf.position()) < 0) {
                    throw new CorruptRecordException("unexpected end of file in " + logPath);
                }
            }
            end = target;
        }
    }

    /** Fully re-validates every record; used by {@link Log#verify()}. */
    void verify() throws IOException {
        int savedCount = indexCount;
        scanFrom(0, baseOffset, false, false);
        if (indexCount != savedCount) throw new IllegalStateException("verify must not change the index");
    }

    void flush() throws IOException {
        log.force(false);
    }

    long lastModifiedMillis() throws IOException {
        return Files.getLastModifiedTime(logPath).toMillis();
    }

    void delete() throws IOException {
        close();
        // Index first: a crash between the two deletes must not leave an orphan index that a later
        // segment with the same base offset would pick up.
        Files.deleteIfExists(indexPath);
        Files.deleteIfExists(logPath);
    }

    /**
     * Cuts this segment so that {@code offset} becomes its next offset ({@code baseOffset <= offset <= nextOffset}).
     * The log file is truncated first, then the index; a crash in between is repaired by
     * {@link #openActive} (index rebuilt) because this segment is then the newest, or by the sealed-open
     * index check. Caller holds the log's append lock and segments write lock.
     */
    void truncateTo(long offset, Runnable afterLogTruncate) throws IOException {
        if (offset < baseOffset || offset > nextOffset) {
            throw new IllegalArgumentException("offset " + offset + " outside segment [" + baseOffset + ", " + nextOffset + "]");
        }
        if (offset == nextOffset) return;
        long rel = offset - baseOffset;
        int found = -1;
        int lo = 0;
        int hi = indexCount - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (indexRelOffsets[mid] <= rel) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        int position = found < 0 ? 0 : indexPositions[found];
        long current = found < 0 ? baseOffset : baseOffset + indexRelOffsets[found];
        ByteBuffer lengthBuf = ByteBuffer.allocate(RecordFormat.LENGTH_FIELD);
        while (current < offset) {
            int recordSize = readRecordSize(lengthBuf, position, size);
            if (recordSize < 0) throw new CorruptLogException(logPath + " at position " + position + ": unreadable record during truncate");
            position += recordSize;
            current++;
        }
        log.truncate(position);
        log.force(true);
        afterLogTruncate.run();
        int keep = 0;
        while (keep < indexCount && indexRelOffsets[keep] < rel) keep++;
        indexCount = keep;
        bytesSinceIndexEntry = config.indexIntervalBytes(); // next entry is due right away; harmless
        index.truncate((long) keep * INDEX_ENTRY_BYTES);
        index.force(true);
        nextOffset = offset;
        size = position;
    }

    @Override
    public void close() throws IOException {
        try (log; index) {
            // closes both channels
        }
    }

    // ---- internals ----

    private void maybeAddIndexEntry(long offset, int position, int recordSize) {
        if (bytesSinceIndexEntry >= config.indexIntervalBytes()) {
            if (indexCount == indexRelOffsets.length) {
                indexRelOffsets = Arrays.copyOf(indexRelOffsets, indexCount * 2);
                indexPositions = Arrays.copyOf(indexPositions, indexCount * 2);
            }
            indexRelOffsets[indexCount] = Math.toIntExact(offset - baseOffset);
            indexPositions[indexCount] = position;
            indexCount++;
            bytesSinceIndexEntry = 0;
        }
        bytesSinceIndexEntry += recordSize;
    }

    /** File position to start scanning from to find {@code offset}: the nearest index entry at or below it. */
    private int lookup(long offset) {
        long rel = offset - baseOffset;
        int lo = 0;
        int hi = indexCount - 1;
        int found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (indexRelOffsets[mid] <= rel) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return found < 0 ? 0 : indexPositions[found];
    }

    /** Record size from its length prefix, or -1 if the prefix is incomplete or out of bounds. */
    private int readRecordSize(ByteBuffer lengthBuf, int position, long fileEnd) throws IOException {
        if (position + RecordFormat.LENGTH_FIELD > fileEnd) return -1;
        lengthBuf.clear();
        while (lengthBuf.hasRemaining()) {
            if (log.read(lengthBuf, position + lengthBuf.position()) < 0) return -1;
        }
        int bodyLength = lengthBuf.getInt(0);
        long recordSize = (long) RecordFormat.LENGTH_FIELD + bodyLength;
        if (bodyLength < RecordFormat.FIXED_BODY || recordSize > RecordFormat.MAX_RECORD_SIZE
                || position + recordSize > fileEnd) {
            return -1;
        }
        return (int) recordSize;
    }

    private Record readRecordAt(int position, int recordSize) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(recordSize);
        while (buf.hasRemaining()) {
            if (log.read(buf, position + buf.position()) < 0) {
                throw new CorruptRecordException("unexpected end of file in " + logPath);
            }
        }
        buf.flip();
        return RecordFormat.read(buf);
    }

    /**
     * Walks records from {@code position}, checking each one and that offsets increase by one.
     *
     * @param truncateOnError cut the file at the first bad record instead of throwing
     * @param buildIndex      add sparse index entries while walking
     */
    private void scanFrom(int position, long expectedOffset, boolean truncateOnError, boolean buildIndex)
            throws IOException {
        long fileEnd = log.size();
        if (fileEnd > Integer.MAX_VALUE) throw new CorruptLogException(logPath + " is larger than 2 GiB");
        ByteBuffer lengthBuf = ByteBuffer.allocate(RecordFormat.LENGTH_FIELD);
        long offset = expectedOffset;
        String problem = null;
        while (position < fileEnd) {
            int recordSize = readRecordSize(lengthBuf, position, fileEnd);
            if (recordSize < 0) {
                problem = "incomplete or oversized record";
                break;
            }
            Record r;
            try {
                r = readRecordAt(position, recordSize);
            } catch (CorruptRecordException e) {
                problem = e.getMessage();
                break;
            }
            if (r.offset() != offset) {
                problem = "offset " + r.offset() + " where " + offset + " was expected";
                break;
            }
            if (buildIndex) maybeAddIndexEntry(offset, position, recordSize);
            position += recordSize;
            offset++;
        }
        if (problem != null) {
            if (!truncateOnError) {
                throw new CorruptLogException(logPath + " at position " + position + ": " + problem);
            }
            if (validRecordFollows(position, offset, fileEnd)) {
                throw new CorruptLogException(logPath + " at position " + position + ": " + problem
                        + ", but a valid record follows it; refusing to truncate acknowledged records");
            }
            log.truncate(position);
            log.force(true);
        }
        nextOffset = offset;
        size = position;
    }

    /**
     * Tells mid-file damage from a torn tail. A crash tears only the end of an append-only file, so after a torn
     * record nothing valid can follow. If the bad record's length prefix is sane and the very next position holds
     * a record with a good CRC32C and the next expected offset, the bad record was damaged after it was written.
     * Damage to the length prefix itself cannot be skipped over and is still treated as a torn tail.
     */
    private boolean validRecordFollows(int position, long badOffset, long fileEnd) throws IOException {
        ByteBuffer lengthBuf = ByteBuffer.allocate(RecordFormat.LENGTH_FIELD);
        int badSize = readRecordSize(lengthBuf, position, fileEnd);
        if (badSize < 0) return false;
        int next = position + badSize;
        int nextSize = readRecordSize(lengthBuf, next, fileEnd);
        if (nextSize < 0) return false;
        try {
            return readRecordAt(next, nextSize).offset() == badOffset + 1;
        } catch (CorruptRecordException e) {
            return false;
        }
    }

    private void resetIndex() {
        indexCount = 0;
        bytesSinceIndexEntry = 0;
    }

    /** Loads the index file; false if it is missing or fails the sanity checks. */
    private boolean loadIndexFile() throws IOException {
        long bytes = index.size();
        long logSize = log.size();
        if (bytes % INDEX_ENTRY_BYTES != 0) return false;
        // A missing or empty index for a segment big enough to need entries gets rebuilt.
        if (bytes == 0 && logSize > config.indexIntervalBytes()) return false;
        int count = (int) (bytes / INDEX_ENTRY_BYTES);
        ByteBuffer buf = ByteBuffer.allocate(count * INDEX_ENTRY_BYTES);
        while (buf.hasRemaining()) {
            if (index.read(buf, buf.position()) < 0) return false;
        }
        buf.flip();
        int[] rels = new int[Math.max(count, 1)];
        int[] positions = new int[Math.max(count, 1)];
        for (int i = 0; i < count; i++) {
            rels[i] = buf.getInt();
            positions[i] = buf.getInt();
            boolean increasing = i == 0 || (rels[i] > rels[i - 1] && positions[i] > positions[i - 1]);
            if (!increasing || rels[i] <= 0 || positions[i] <= 0 || positions[i] >= logSize) return false;
        }
        indexRelOffsets = rels;
        indexPositions = positions;
        indexCount = count;
        if (count > 0) {
            // The last entry must point at the record it names, or the index is stale.
            ByteBuffer lengthBuf = ByteBuffer.allocate(RecordFormat.LENGTH_FIELD);
            int recordSize = readRecordSize(lengthBuf, positions[count - 1], logSize);
            if (recordSize < 0) return false;
            try {
                if (readRecordAt(positions[count - 1], recordSize).offset() != baseOffset + rels[count - 1]) return false;
            } catch (CorruptRecordException e) {
                return false;
            }
        }
        // Bytes after the last entry are unknown, so the next entry is due right away; harmless.
        bytesSinceIndexEntry = config.indexIntervalBytes();
        return true;
    }

    private void rewriteIndexFile() throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(indexCount * INDEX_ENTRY_BYTES);
        for (int i = 0; i < indexCount; i++) buf.putInt(indexRelOffsets[i]).putInt(indexPositions[i]);
        buf.flip();
        index.truncate(0);
        long at = 0;
        while (buf.hasRemaining()) at += index.write(buf, at);
        index.force(true);
    }
}
