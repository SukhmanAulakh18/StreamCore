package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RecordSink;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.TopicPartition;

/**
 * Operations against one cluster: reads, and the one write of an approved offset reset (ADR-0038). Failures surface as unchecked
 * {@link org.apache.kafka.common.KafkaException}s (timeouts, unreachable brokers, and so on).
 */
public interface KafkaSession extends AutoCloseable {

    ClusterInfo describeCluster(int timeoutMs);

    /** All topic names, internal ones included, sorted. */
    List<String> listTopicNames();

    /** Metadata with start and end offsets per partition. Topics that do not exist are left out. */
    List<TopicMetadata> describeTopics(Collection<String> names);

    /** Only entries set on the topic itself (dynamic topic config) and not sensitive. Sorted by name. */
    Map<String, String> topicConfigs(String topic);

    /** Consumer group ids, sorted. */
    List<String> listConsumerGroupIds();

    /** Groups that do not exist are left out. */
    Map<String, GroupMetadata> describeGroups(Collection<String> groupIds);

    /** Committed offsets per group; groups without commits map to an empty map. */
    Map<String, Map<TopicPartition, Long>> committedOffsets(Collection<String> groupIds);

    /**
     * Sets the committed offsets of a group. The broker refuses a group with active members. Only the offset reset
     * flow (ADR-0038) calls this.
     */
    void alterCommittedOffsets(String groupId, Map<TopicPartition, Long> offsets);

    /** Latest offsets; partitions of topics that no longer exist are left out. */
    Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions);

    /**
     * The first offset whose record timestamp is at or after {@code since}, from the broker's time index (no record is
     * read); -1 when no record is that recent. Partitions of topics that no longer exist are left out.
     */
    Map<TopicPartition, Long> offsetsForTime(Collection<TopicPartition> partitions, Instant since);

    /**
     * Reads records of one partition from {@code fromOffset} (already clamped by the caller) up to {@code endOffset}
     * with an assigned consumer that has no group and never commits.
     */
    ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, RecordSink sink);

    /** As {@link #scan(String, int, long, long, int, RecordSink)} with an explicit time budget instead of the events one. */
    ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, long deadlineMs,
            RecordSink sink);

    @Override
    void close();
}
