package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import java.util.List;
import org.apache.kafka.common.TopicPartition;

/** Plain data returned by {@link KafkaSession}; only TopicPartition leaks past the gateway. */
public final class KafkaModels {

    private KafkaModels() {}

    public record ClusterInfo(String clusterId, int brokerCount, Integer controllerId) {}

    public record PartitionMetadata(
            int partition, Integer leader, List<Integer> replicas, List<Integer> inSyncReplicas,
            long startOffset, long endOffset) {}

    public record TopicMetadata(String name, boolean internal, List<PartitionMetadata> partitions) {
        public int replicationFactor() {
            return partitions.isEmpty() ? 0 : partitions.get(0).replicas().size();
        }

        public long messageCount() {
            return partitions.stream().mapToLong(p -> Math.max(0, p.endOffset() - p.startOffset())).sum();
        }

        public long endOffsetSum() {
            return partitions.stream().mapToLong(PartitionMetadata::endOffset).sum();
        }
    }

    public record GroupMember(String memberId, String clientId, String host, List<TopicPartition> assignments) {}

    public record GroupMetadata(String groupId, String state, List<GroupMember> members) {}

    public record RawHeader(String key, byte[] value) {}

    public record RawRecord(int partition, long offset, long timestampMs, byte[] key, byte[] value, List<RawHeader> headers) {}

    /** Receives scanned records in offset order; returns true when the caller has everything it wants. */
    @FunctionalInterface
    public interface RecordSink {
        boolean accept(RawRecord record);
    }

    /**
     * Outcome of a scan. {@code nextOffset} is null when the partition end (as of the scan start) was reached.
     * {@code limitReached} is true when scanning stopped at the record or time budget before the sink was satisfied.
     */
    public record ScanResult(Long nextOffset, int scanned, boolean limitReached) {}
}
