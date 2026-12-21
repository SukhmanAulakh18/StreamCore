package io.github.sukhmanaulakh18.streamcore.engine.broker;

import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;

/**
 * @param maxPartitionsPerTopic      upper bound for createTopic
 * @param maxQueuedBytesPerPartition encoded bytes a partition's write queue may hold (queued and being written); beyond it produce is rejected
 * @param maxBatchBytes              most encoded bytes the writer appends (one fsync) in a single group commit
 * @param maxTotalPartitions         upper bound on partitions summed over all topics; createTopic beyond it is rejected
 */
public record BrokerConfig(
        LogConfig logConfig,
        int maxPartitionsPerTopic,
        long maxQueuedBytesPerPartition,
        int maxBatchBytes,
        int maxTotalPartitions) {
    public BrokerConfig {
        if (logConfig == null) throw new IllegalArgumentException("logConfig is required");
        if (maxPartitionsPerTopic < 1 || maxPartitionsPerTopic > 10_000) {
            throw new IllegalArgumentException("maxPartitionsPerTopic must be in [1, 10000]");
        }
        if (maxBatchBytes < logConfig.maxRecordBytes()) {
            throw new IllegalArgumentException("maxBatchBytes must be at least logConfig.maxRecordBytes()");
        }
        if (maxQueuedBytesPerPartition < maxBatchBytes) {
            throw new IllegalArgumentException("maxQueuedBytesPerPartition must be at least maxBatchBytes");
        }
        if (maxTotalPartitions < 1) throw new IllegalArgumentException("maxTotalPartitions must be >= 1");
        if (maxQueuedBytesPerPartition > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("maxQueuedBytesPerPartition must be at most " + Integer.MAX_VALUE);
        }
    }

    /** Default log config, 1024 partitions per topic and 4096 in total, 8 MiB queue per partition, 1 MiB group commits. */
    public static BrokerConfig defaults() {
        return new BrokerConfig(LogConfig.defaults(), 1024, 8L << 20, 1 << 20, 4096);
    }

    public BrokerConfig withLogConfig(LogConfig v) {
        return new BrokerConfig(v, maxPartitionsPerTopic, maxQueuedBytesPerPartition, maxBatchBytes, maxTotalPartitions);
    }

    public BrokerConfig withMaxPartitionsPerTopic(int v) {
        return new BrokerConfig(logConfig, v, maxQueuedBytesPerPartition, maxBatchBytes, maxTotalPartitions);
    }

    public BrokerConfig withMaxQueuedBytesPerPartition(long v) {
        return new BrokerConfig(logConfig, maxPartitionsPerTopic, v, maxBatchBytes, maxTotalPartitions);
    }

    public BrokerConfig withMaxBatchBytes(int v) {
        return new BrokerConfig(logConfig, maxPartitionsPerTopic, maxQueuedBytesPerPartition, v, maxTotalPartitions);
    }

    public BrokerConfig withMaxTotalPartitions(int v) {
        return new BrokerConfig(logConfig, maxPartitionsPerTopic, maxQueuedBytesPerPartition, maxBatchBytes, v);
    }
}
