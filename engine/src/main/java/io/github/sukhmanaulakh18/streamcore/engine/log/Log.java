package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * A durable, append-only, segmented log for one partition.
 *
 * <p>Threading: appends are serialised by one lock; any number of readers run in parallel with
 * them. A reader only sees records whose append has fully finished (and, with
 * {@link FlushPolicy#EVERY_APPEND}, been fsynced), because {@link #endOffset()} is published last.
 * Segment rolls and retention briefly block readers so a file is never closed under one.
 */
public final class Log implements Closeable {

    /** One record to append. {@code key} may be null. */
    public record Entry(long timestamp, byte[] key, byte[] value) {
        public static Entry of(byte[] key, byte[] value) {
            return new Entry(System.currentTimeMillis(), key, value);
        }
    }

    private final Path dir;
    private final LogConfig config;
    private final ReentrantLock appendLock = new ReentrantLock();
    private final ReentrantReadWriteLock segmentsLock = new ReentrantReadWriteLock();
    private final List<Segment> segments; // guarded by segmentsLock

    private volatile long startOffset;
    private volatile long endOffset;
    private volatile boolean closed;
    /** Set when an append, flush or truncate failed: memory and disk may disagree, so the log refuses further use. */
    private volatile Throwable failure;
    /** Test seam: extra time every append takes while holding the append lock (a slow disk). Zero in production. */
    private volatile long appendDelayNanos;

    /** Test seam: the next append throws this after writing its records (a failed fsync). Null in production. */
    private volatile IOException appendFailure;

    private Log(Path dir, LogConfig config, List<Segment> segments) {
        this.dir = dir;
        this.config = config;
        this.segments = segments;
        this.startOffset = segments.getFirst().baseOffset;
        this.endOffset = segments.getLast().nextOffset();
    }

    /**
     * Opens or creates the log in {@code dir}, recovering from an unclean shutdown.
     * A torn or corrupt tail of the newest segment is truncated; damage anywhere else throws
     * {@link CorruptLogException} instead of silently dropping acknowledged records.
     */
    public static Log open(Path dir, LogConfig config) throws IOException {
        Files.createDirectories(dir);
        List<Long> bases;
        deleteOrphanIndexes(dir);
        try (Stream<Path> files = Files.list(dir)) {
            bases = files.map(p -> p.getFileName().toString())
                    .filter(n -> n.matches("\\d{20}\\.log"))
                    .map(n -> Long.parseLong(n.substring(0, 20)))
                    .sorted()
                    .toList();
        }
        List<Segment> segments = new ArrayList<>();
        try {
            if (bases.isEmpty()) {
                segments.add(Segment.create(dir, 0, config));
                fsyncDirectory(dir);
            }
            for (int i = 0; i < bases.size(); i++) {
                boolean newest = i == bases.size() - 1;
                Segment s = newest
                        ? Segment.openActive(dir, bases.get(i), config)
                        : Segment.openSealed(dir, bases.get(i), config);
                segments.add(s);
                if (i > 0 && segments.get(i - 1).nextOffset() != s.baseOffset) {
                    throw new CorruptLogException("gap in log: segment ending at offset "
                            + segments.get(i - 1).nextOffset() + " is followed by one starting at " + s.baseOffset);
                }
            }
        } catch (IOException | RuntimeException e) {
            for (Segment s : segments) {
                try {
                    s.close();
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            throw e;
        }
        return new Log(dir, config, segments);
    }

    /**
     * Test seam that models a slow disk: every append sleeps this long (inside the append lock, before writing).
     * Not used by the engine itself; fault tests turn it on and off at run time.
     */
    public void setAppendDelayForTesting(java.time.Duration delay) {
        this.appendDelayNanos = delay.isNegative() ? 0 : delay.toNanos();
    }

    /** Test seam that models a failing disk: the next append writes its records and then throws {@code failure}. */
    public void setAppendFailureForTesting(IOException failure) {
        this.appendFailure = failure;
    }

    private static void sleepForSlowDisk(long nanos) throws IOException {
        try {
            Thread.sleep(nanos / 1_000_000L, (int) (nanos % 1_000_000L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("interrupted during injected disk delay");
        }
    }

    /** Appends one record and returns its offset. Durable per {@link LogConfig#flushPolicy()} once this returns. */
    public long append(byte[] key, byte[] value) throws IOException {
        return append(List.of(Entry.of(key, value)));
    }

    /**
     * Appends records in order with one write and at most one fsync per segment touched.
     * Either every record is validated first or none is written.
     *
     * @return offset of the first record
     */
    public long append(List<Entry> entries) throws IOException {
        if (entries.isEmpty()) throw new IllegalArgumentException("nothing to append");
        int[] sizes = new int[entries.size()];
        for (int i = 0; i < sizes.length; i++) {
            Entry e = entries.get(i);
            if (e.value() == null) throw new IllegalArgumentException("value must not be null");
            long size = (long) RecordFormat.MIN_RECORD_SIZE + (e.key() == null ? 0 : e.key().length) + e.value().length;
            if (size > config.maxRecordBytes()) {
                throw new RecordTooLargeException("record of " + size + " bytes exceeds maxRecordBytes " + config.maxRecordBytes());
            }
            sizes[i] = (int) size;
        }
        appendLock.lock();
        try {
            ensureOpen();
            long delay = appendDelayNanos;
            if (delay > 0) sleepForSlowDisk(delay);
            long first = endOffset;
            long offset = first;
            boolean rolled = false;
            int i = 0;
            try {
                while (i < sizes.length) {
                    Segment active = activeSegment();
                    if (!active.hasRoomFor(sizes[i])) {
                        active = roll(offset);
                        rolled = true;
                    }
                    // Fill the active segment with as many records as fit.
                    int j = i;
                    long bytes = 0;
                    List<Integer> chunkSizes = new ArrayList<>();
                    while (j < sizes.length && (bytes == 0 ? active.hasRoomFor(sizes[j]) : active.size() + bytes + sizes[j] <= config.segmentBytes())) {
                        bytes += sizes[j];
                        chunkSizes.add(sizes[j]);
                        j++;
                    }
                    ByteBuffer buf = ByteBuffer.allocate((int) bytes);
                    for (int k = i; k < j; k++, offset++) {
                        Entry e = entries.get(k);
                        RecordFormat.write(buf, offset, e.timestamp(), e.key(), e.value());
                    }
                    buf.flip();
                    active.append(buf, offset - (j - i), chunkSizes);
                    i = j;
                }
                IOException injected = appendFailure;
                if (injected != null) {
                    appendFailure = null;
                    throw injected;
                }
            } catch (IOException | RuntimeException | Error e) {
                // Fail-stop: records may be on disk past endOffset, and a later append would overlap them or leave a
                // gap. A failed fsync also leaves the page cache unknown. Reopening recovers from what is on disk.
                failure = e;
                throw e;
            }
            endOffset = offset; // publish last: readers may now see these records
            if (rolled) applyRetentionAfterRoll();
            return first;
        } finally {
            appendLock.unlock();
        }
    }

    /**
     * Reads records starting at {@code offset}, up to about {@code maxBytes} of encoded records
     * (at least one record if any exists at that offset).
     *
     * @return empty when {@code offset == endOffset()}
     * @throws OffsetOutOfRangeException when the offset was deleted or is not yet written
     * @throws CorruptRecordException    when a stored record fails its checksum
     */
    public List<Record> read(long offset, int maxBytes) throws IOException {
        ensureOpen();
        long end = endOffset;
        if (offset < startOffset || offset > end) {
            throw new OffsetOutOfRangeException("offset " + offset + " is outside [" + startOffset + ", " + end + "]");
        }
        List<Record> out = new ArrayList<>();
        if (offset == end) return out;
        segmentsLock.readLock().lock();
        try {
            ensureOpen();
            end = endOffset; // a truncation may have run while we waited for the lock
            if (offset > end) {
                throw new OffsetOutOfRangeException("offset " + offset + " is outside [" + startOffset + ", " + end + "]");
            }
            if (offset == end) return out;
            if (offset < startOffset) {
                throw new OffsetOutOfRangeException("offset " + offset + " was deleted by retention");
            }
            int bytes = 0;
            for (int i = floorSegment(offset); i < segments.size() && bytes < maxBytes; i++) {
                Segment s = segments.get(i);
                if (s.baseOffset >= end) break;
                bytes += s.read(Math.max(offset, s.baseOffset), end, maxBytes - bytes, out);
                long next = out.isEmpty() ? offset : out.getLast().offset() + 1;
                // Stopped inside this segment because of maxBytes: going on would skip offsets.
                if (next < Math.min(s.nextOffset(), end)) break;
            }
            return out;
        } finally {
            segmentsLock.readLock().unlock();
        }
    }

    /** First offset still stored. */
    public long startOffset() {
        return startOffset;
    }

    /** Offset the next appended record will get; records below it are readable. */
    public long endOffset() {
        return endOffset;
    }

    public int segmentCount() {
        segmentsLock.readLock().lock();
        try {
            return segments.size();
        } finally {
            segmentsLock.readLock().unlock();
        }
    }

    /** Total bytes of records on disk. */
    public long sizeBytes() {
        segmentsLock.readLock().lock();
        try {
            return segments.stream().mapToLong(Segment::size).sum();
        } finally {
            segmentsLock.readLock().unlock();
        }
    }

    /**
     * Retention runs when a segment is sealed, the only moment the log grows by a whole segment. A failure here must
     * not fail an append that already succeeded, so it is logged and retried at the next roll.
     */
    private void applyRetentionAfterRoll() {
        if (config.retentionBytes() < 0 && config.retentionTime() == null) return;
        try {
            enforceRetention(Instant.now());
        } catch (IOException | RuntimeException e) {
            System.getLogger(Log.class.getName()).log(System.Logger.Level.WARNING, "retention failed for " + dir, e);
        }
    }

    /**
     * Deletes the oldest sealed segments that break the retention limits as of {@code now}.
     * The active segment is never deleted, so the newest records always stay readable.
     *
     * @return number of segments deleted
     */
    public int enforceRetention(Instant now) throws IOException {
        appendLock.lock();
        segmentsLock.writeLock().lock();
        try {
            ensureOpen();
            int deleted = 0;
            long total = segments.stream().mapToLong(Segment::size).sum();
            while (segments.size() > 1) {
                Segment oldest = segments.getFirst();
                boolean tooBig = config.retentionBytes() >= 0 && total > config.retentionBytes();
                boolean tooOld = config.retentionTime() != null
                        && oldest.lastModifiedMillis() < now.minus(config.retentionTime()).toEpochMilli();
                if (!tooBig && !tooOld) break;
                segments.removeFirst();
                total -= oldest.size();
                startOffset = segments.getFirst().baseOffset;
                oldest.delete();
                deleted++;
            }
            if (deleted > 0) fsyncDirectory(dir);
            return deleted;
        } finally {
            segmentsLock.writeLock().unlock();
            appendLock.unlock();
        }
    }

    /**
     * Removes every record at offset {@code >= offset}. No-op when {@code offset >= endOffset()}.
     *
     * <p>Whole later segments are deleted newest first, then the segment holding {@code offset} is cut
     * (log file, then sparse index, each fsynced) and the directory is fsynced. Runs under the append lock
     * and the segments write lock, so a reader sees either the old log or the new one; readers re-check
     * the end offset after taking the read lock.
     *
     * <p>Crash safety: at every step the files on disk form a contiguous log whose end is {@code >= offset}
     * and {@code <= } the old end. Later segments go newest first (no gap, the remaining tail is intact
     * and merely longer than the target); the final cut is a single file truncate to a record boundary, and
     * a stale index is rebuilt by recovery. The caller re-issues the truncate after a restart if needed.
     *
     * <p>Callers (replication) must never truncate below records they have acknowledged to producers as
     * committed; this method does not check that.
     *
     * @throws IllegalArgumentException if {@code offset < startOffset()}
     */
    public void truncateTo(long offset) throws IOException {
        appendLock.lock();
        segmentsLock.writeLock().lock();
        try {
            ensureOpen();
            if (offset < startOffset) {
                throw new IllegalArgumentException("offset " + offset + " is below startOffset " + startOffset);
            }
            if (offset >= endOffset) return;
            try {
                int target = floorSegment(offset);
                while (segments.size() - 1 > target) {
                    Segment last = segments.removeLast();
                    last.delete();
                    crashPoint(1);
                }
                segments.get(target).truncateTo(offset, () -> crashPoint(2));
                crashPoint(3);
                fsyncDirectory(dir);
                endOffset = offset;
            } catch (IOException | RuntimeException e) {
                // Fail-stop: in-memory segments, sizes and endOffset may no longer match the files. Reopen to recover.
                failure = e;
                throw e;
            }
        } finally {
            segmentsLock.writeLock().unlock();
            appendLock.unlock();
        }
    }

    /** Test seam: lets a test throw at a numbered step of {@link #truncateTo} to simulate a crash. */
    private volatile java.util.function.IntConsumer crashHook = step -> { };

    void setCrashHook(java.util.function.IntConsumer hook) {
        this.crashHook = hook;
    }

    private void crashPoint(int step) {
        crashHook.accept(step);
    }

    /** Forces every written byte to the storage device. */
    public void flush() throws IOException {
        appendLock.lock();
        try {
            ensureOpen();
            try {
                activeSegment().flush();
            } catch (IOException | RuntimeException e) {
                failure = e; // after a failed fsync the page cache state is unknown
                throw e;
            }
        } finally {
            appendLock.unlock();
        }
    }

    /**
     * Re-reads and validates every stored record. Expensive; for tests, tooling and operators.
     *
     * @throws CorruptLogException on the first damaged record
     */
    public void verify() throws IOException {
        appendLock.lock();
        segmentsLock.readLock().lock();
        try {
            ensureOpen();
            for (Segment s : segments) s.verify();
        } finally {
            segmentsLock.readLock().unlock();
            appendLock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        appendLock.lock();
        segmentsLock.writeLock().lock();
        try {
            if (closed) return;
            closed = true;
            IOException first = null;
            try {
                activeSegment().flush();
            } catch (IOException e) {
                first = e;
            }
            for (Segment s : segments) {
                try {
                    s.close();
                } catch (IOException e) {
                    if (first == null) first = e; else first.addSuppressed(e);
                }
            }
            if (first != null) throw first;
        } finally {
            segmentsLock.writeLock().unlock();
            appendLock.unlock();
        }
    }

    // ---- internals ----

    private Segment activeSegment() {
        return segments.getLast(); // only the append path changes the list, and it holds appendLock
    }

    /** Seals the active segment and starts a new one at {@code baseOffset}. Caller holds appendLock. */
    private Segment roll(long baseOffset) throws IOException {
        Segment sealed = activeSegment();
        sealed.flush(); // sealed segments are always fully on disk, whatever the flush policy
        Segment next = Segment.create(dir, baseOffset, config);
        fsyncDirectory(dir);
        segmentsLock.writeLock().lock();
        try {
            segments.add(next);
        } finally {
            segmentsLock.writeLock().unlock();
        }
        return next;
    }

    /** Index of the segment holding {@code offset}. Caller holds segmentsLock. */
    private int floorSegment(long offset) {
        int lo = 0;
        int hi = segments.size() - 1;
        int found = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (segments.get(mid).baseOffset <= offset) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return found;
    }

    /** An index without its log is left by a crash mid-delete; a new segment with that base must not inherit it. */
    private static void deleteOrphanIndexes(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.filter(f -> f.getFileName().toString().matches("\\d{20}\\.index")).toList()) {
                String n = p.getFileName().toString();
                if (!Files.exists(dir.resolve(n.substring(0, 20) + ".log"))) Files.delete(p);
            }
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("log is closed");
        Throwable f = failure;
        if (f != null) throw new IllegalStateException("log failed and must be reopened", f);
    }

    /** Makes a new or deleted file name durable. Directories cannot be opened this way on Windows. */
    private static void fsyncDirectory(Path dir) {
        if (System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return;
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException("could not fsync directory " + dir, e);
        }
    }
}
