package io.github.sukhmanaulakh18.streamcore.engine.log;

import java.time.Duration;

/**
 * @param segmentBytes      roll to a new segment once the active one would exceed this size
 * @param indexIntervalBytes add a sparse index entry after at least this many bytes of records
 * @param maxRecordBytes    largest encoded record accepted for new appends, header included; existing records above it stay readable
 * @param flushPolicy       durability of an acknowledged append, see {@link FlushPolicy}
 * @param retentionBytes    delete oldest sealed segments while the log is larger than this; -1 disables
 * @param retentionTime     delete sealed segments whose newest record is older than this; null disables
 */
public record LogConfig(
        int segmentBytes,
        int indexIntervalBytes,
        int maxRecordBytes,
        FlushPolicy flushPolicy,
        long retentionBytes,
        Duration retentionTime) {

    public LogConfig {
        if (maxRecordBytes < RecordFormat.MIN_RECORD_SIZE) {
            throw new IllegalArgumentException("maxRecordBytes must be at least " + RecordFormat.MIN_RECORD_SIZE);
        }
        if (maxRecordBytes > RecordFormat.MAX_RECORD_SIZE) {
            throw new IllegalArgumentException("maxRecordBytes must be at most " + RecordFormat.MAX_RECORD_SIZE);
        }
        if (segmentBytes < maxRecordBytes) {
            throw new IllegalArgumentException("segmentBytes must be at least maxRecordBytes");
        }
        if (indexIntervalBytes <= 0) throw new IllegalArgumentException("indexIntervalBytes must be positive");
        if (flushPolicy == null) throw new IllegalArgumentException("flushPolicy is required");
        if (retentionBytes < -1) throw new IllegalArgumentException("retentionBytes must be -1 or >= 0");
    }

    /** 64 MiB segments, 4 KiB index interval, 1 MiB records, fsync on every append, no retention. */
    public static LogConfig defaults() {
        return new LogConfig(64 << 20, 4096, 1 << 20, FlushPolicy.EVERY_APPEND, -1, null);
    }

    public LogConfig withSegmentBytes(int v) {
        return new LogConfig(v, indexIntervalBytes, maxRecordBytes, flushPolicy, retentionBytes, retentionTime);
    }

    public LogConfig withIndexIntervalBytes(int v) {
        return new LogConfig(segmentBytes, v, maxRecordBytes, flushPolicy, retentionBytes, retentionTime);
    }

    public LogConfig withMaxRecordBytes(int v) {
        return new LogConfig(segmentBytes, indexIntervalBytes, v, flushPolicy, retentionBytes, retentionTime);
    }

    public LogConfig withFlushPolicy(FlushPolicy v) {
        return new LogConfig(segmentBytes, indexIntervalBytes, maxRecordBytes, v, retentionBytes, retentionTime);
    }

    public LogConfig withRetentionBytes(long v) {
        return new LogConfig(segmentBytes, indexIntervalBytes, maxRecordBytes, flushPolicy, v, retentionTime);
    }

    public LogConfig withRetentionTime(Duration v) {
        return new LogConfig(segmentBytes, indexIntervalBytes, maxRecordBytes, flushPolicy, retentionBytes, v);
    }
}
