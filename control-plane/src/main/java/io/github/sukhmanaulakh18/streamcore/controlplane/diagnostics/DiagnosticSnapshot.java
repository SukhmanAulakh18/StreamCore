package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import java.time.Instant;
import java.util.List;

/**
 * Two bounded samples of a cluster's metadata (ADR-0023). No record payloads, keys, headers, configs or credentials:
 * topic, group and member names are the only free text, and they are untrusted. Index 1 is the first sample, index 2 the
 * second; rules judge the state in the second one and use the first only to see what changed.
 */
public record DiagnosticSnapshot(
        String clusterId, Instant firstAt, Instant secondAt, long windowMillis, ClusterPart cluster,
        List<TopicPart> topics, List<GroupPart> groups, Limits limits) {

    public record ClusterPart(int brokerCount, Integer controllerId) {}

    /**
     * {@code recent} is read only for dead letter queues, and is null for other topics, when the broker did not answer,
     * and in snapshots taken before it existed.
     */
    public record TopicPart(String name, boolean internal, boolean dlq, List<PartitionPart> partitions, Recent recent) {

        public TopicPart(String name, boolean internal, boolean dlq, List<PartitionPart> partitions) {
            this(name, internal, dlq, partitions, null);
        }
    }

    /**
     * Records written in the {@code seconds} before the second sample, counted from the broker's time index (record
     * timestamps, which producers may set): catches a queue that grows more slowly than the sample window shows.
     */
    public record Recent(long seconds, long records) {}

    /**
     * {@code leader} is null when the partition has none. An end offset is -1 when it could not be read (no leader, or
     * the partition did not exist in that sample). {@code startOffset} is that of the second sample.
     */
    public record PartitionPart(
            int partition, Integer leader, List<Integer> replicas, List<Integer> isr, long startOffset, long endOffset1,
            long endOffset2) {}

    /** {@code members} is the member count in the second sample. */
    public record GroupPart(String id, String state1, String state2, int members, List<GroupPartition> partitions) {}

    /** Offsets are null when the group had no commit, or the end offset could not be read, in that sample. */
    public record GroupPartition(
            String topic, int partition, Long committed1, Long committed2, Long endOffset1, Long endOffset2,
            String ownerMemberId) {}

    /** What the collector was allowed to read, and whether it had to leave something out. */
    public record Limits(int maxTopics, int maxGroups, boolean topicsCapped, boolean groupsCapped) {}
}
