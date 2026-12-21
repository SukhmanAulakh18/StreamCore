package io.github.sukhmanaulakh18.streamcore.engine.replication;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Per-partition map of leader epoch to the first offset written in that epoch, persisted to
 * {@code leader-epoch-checkpoint} (KIP-101 semantics). Epochs and start offsets are both strictly
 * non-decreasing across entries. It lives in {@code replication}, not {@code log}, because epochs
 * are a replication concept: the log stays ignorant of them and the partition replica keeps the two in step
 * ({@code Log.truncateTo} then {@link #truncateFromEnd}).
 *
 * <p>Format: see docs/engine/storage-format.md. A corrupt file raises {@link CorruptCheckpointException}.
 */
public final class LeaderEpochCache {
    public static final String FILE_NAME = "leader-epoch-checkpoint";
    static final int MAGIC = 0x53434543; // "SCEC"

    public record EpochEntry(int epoch, long startOffset) {}

    /** Answer to an end-offset query; {@link #UNDEFINED} when the cache has no answer. */
    public record EpochEnd(int epoch, long endOffset) {}

    public static final EpochEnd UNDEFINED = new EpochEnd(-1, -1);

    private final Path file;
    private final List<EpochEntry> entries = new ArrayList<>();

    private LeaderEpochCache(Path file) {
        this.file = file;
    }

    /** Opens the cache stored at {@code dir/leader-epoch-checkpoint}; empty if the file does not exist. */
    public static LeaderEpochCache open(Path dir) throws IOException {
        LeaderEpochCache c = new LeaderEpochCache(dir.resolve(FILE_NAME));
        ByteBuffer p = CheckpointFile.read(c.file, MAGIC);
        if (p != null) {
            if (p.remaining() < 4) throw new CorruptCheckpointException(c.file + ": truncated payload");
            int n = p.getInt();
            if (n < 0 || p.remaining() != n * 12L) throw new CorruptCheckpointException(c.file + ": entry count " + n + " does not match payload");
            for (int i = 0; i < n; i++) {
                EpochEntry e = new EpochEntry(p.getInt(), p.getLong());
                if (!c.entries.isEmpty()) {
                    EpochEntry last = c.entries.getLast();
                    if (e.epoch <= last.epoch || e.startOffset < last.startOffset) {
                        throw new CorruptCheckpointException(c.file + ": entries are not monotonic");
                    }
                }
                if (e.epoch < 0 || e.startOffset < 0) throw new CorruptCheckpointException(c.file + ": negative value");
                c.entries.add(e);
            }
        }
        return c;
    }

    /**
     * Records that {@code epoch} starts at {@code startOffset}. Ignored (false) if {@code epoch} is not
     * greater than the latest one.
     *
     * @throws IllegalArgumentException if {@code startOffset} is below the latest entry's start
     */
    public synchronized boolean assign(int epoch, long startOffset) throws IOException {
        if (epoch < 0 || startOffset < 0) throw new IllegalArgumentException("epoch and startOffset must be >= 0");
        if (!entries.isEmpty()) {
            EpochEntry last = entries.getLast();
            if (epoch <= last.epoch) return false;
            if (startOffset < last.startOffset) {
                throw new IllegalArgumentException("startOffset " + startOffset + " is below latest start " + last.startOffset);
            }
        }
        entries.add(new EpochEntry(epoch, startOffset));
        persist();
        return true;
    }

    /** Latest epoch, or -1 when empty. */
    public synchronized int latestEpoch() {
        return entries.isEmpty() ? -1 : entries.getLast().epoch;
    }

    /**
     * Largest epoch {@code <= requestedEpoch} and where it ended: the next entry's start, or
     * {@code logEndOffset} if it is the latest. {@link #UNDEFINED} if the requested epoch is below the first entry.
     */
    public synchronized EpochEnd endOffsetFor(int requestedEpoch, long logEndOffset) {
        int floor = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).epoch <= requestedEpoch) floor = i;
        }
        if (floor < 0) return UNDEFINED;
        long end = floor == entries.size() - 1 ? logEndOffset : entries.get(floor + 1).startOffset;
        return new EpochEnd(entries.get(floor).epoch, end);
    }

    /** Drops entries that start at or after {@code offset}; use together with {@code Log.truncateTo(offset)}. */
    public synchronized void truncateFromEnd(long offset) throws IOException {
        if (entries.removeIf(e -> e.startOffset >= offset)) persist();
    }

    /** Retention: drops entries wholly below {@code logStartOffset} and clamps the first remaining start to it. */
    public synchronized void truncateFromStart(long logStartOffset) throws IOException {
        boolean changed = false;
        while (entries.size() > 1 && entries.get(1).startOffset <= logStartOffset) {
            entries.removeFirst();
            changed = true;
        }
        if (!entries.isEmpty() && entries.getFirst().startOffset < logStartOffset) {
            entries.set(0, new EpochEntry(entries.getFirst().epoch, logStartOffset));
            changed = true;
        }
        if (changed) persist();
    }

    public synchronized List<EpochEntry> entries() {
        return List.copyOf(entries);
    }

    private void persist() throws IOException {
        ByteBuffer b = ByteBuffer.allocate(4 + entries.size() * 12);
        b.putInt(entries.size());
        for (EpochEntry e : entries) b.putInt(e.epoch).putLong(e.startOffset);
        CheckpointFile.write(file, MAGIC, b.array());
    }
}
