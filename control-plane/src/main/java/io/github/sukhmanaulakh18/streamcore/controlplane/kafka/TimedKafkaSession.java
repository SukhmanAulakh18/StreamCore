package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RecordSink;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics.Operation;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics.Outcome;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

/** Times every operation of a session ({@code streamcore.kafka.admin}); tags are the operation and outcome only. */
final class TimedKafkaSession implements KafkaSession {

    private final KafkaSession delegate;
    private final StreamcoreMetrics metrics;

    TimedKafkaSession(KafkaSession delegate, StreamcoreMetrics metrics) {
        this.delegate = delegate;
        this.metrics = metrics;
    }

    static Outcome outcome(Throwable t) {
        return switch (t) {
            case TimeoutException e -> Outcome.TIMEOUT;
            case AuthenticationException e -> Outcome.AUTHENTICATION;
            case AuthorizationException e -> Outcome.AUTHORIZATION;
            case UnknownTopicOrPartitionException e -> Outcome.NOT_FOUND;
            case GroupIdNotFoundException e -> Outcome.NOT_FOUND;
            default -> Outcome.ERROR;
        };
    }

    static <T> T timed(StreamcoreMetrics metrics, Operation operation, Supplier<T> call) {
        long start = System.nanoTime();
        Outcome outcome = Outcome.ERROR;
        try {
            T result = call.get();
            outcome = Outcome.SUCCESS;
            return result;
        } catch (RuntimeException e) {
            outcome = outcome(e);
            throw e;
        } finally {
            metrics.kafkaAdmin(operation, outcome, System.nanoTime() - start);
        }
    }

    private <T> T timed(Operation operation, Supplier<T> call) {
        return timed(metrics, operation, call);
    }

    @Override
    public ClusterInfo describeCluster(int timeoutMs) {
        return timed(Operation.DESCRIBE_CLUSTER, () -> delegate.describeCluster(timeoutMs));
    }

    @Override
    public List<String> listTopicNames() {
        return timed(Operation.LIST_TOPICS, delegate::listTopicNames);
    }

    @Override
    public List<TopicMetadata> describeTopics(Collection<String> names) {
        return timed(Operation.DESCRIBE_TOPICS, () -> delegate.describeTopics(names));
    }

    @Override
    public Map<String, String> topicConfigs(String topic) {
        return timed(Operation.TOPIC_CONFIGS, () -> delegate.topicConfigs(topic));
    }

    @Override
    public List<String> listConsumerGroupIds() {
        return timed(Operation.LIST_GROUPS, delegate::listConsumerGroupIds);
    }

    @Override
    public Map<String, GroupMetadata> describeGroups(Collection<String> groupIds) {
        return timed(Operation.DESCRIBE_GROUPS, () -> delegate.describeGroups(groupIds));
    }

    @Override
    public Map<String, Map<TopicPartition, Long>> committedOffsets(Collection<String> groupIds) {
        return timed(Operation.COMMITTED_OFFSETS, () -> delegate.committedOffsets(groupIds));
    }

    @Override
    public void alterCommittedOffsets(String groupId, Map<TopicPartition, Long> offsets) {
        timed(Operation.ALTER_GROUP_OFFSETS, () -> {
            delegate.alterCommittedOffsets(groupId, offsets);
            return null;
        });
    }

    @Override
    public Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions) {
        return timed(Operation.END_OFFSETS, () -> delegate.endOffsets(partitions));
    }

    @Override
    public Map<TopicPartition, Long> offsetsForTime(Collection<TopicPartition> partitions, Instant since) {
        return timed(Operation.OFFSETS_FOR_TIME, () -> delegate.offsetsForTime(partitions, since));
    }

    @Override
    public ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, RecordSink sink) {
        return timedScan(sink, s -> delegate.scan(topic, partition, fromOffset, endOffset, maxScanned, s));
    }

    @Override
    public ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, long deadlineMs,
            RecordSink sink) {
        return timedScan(sink, s -> delegate.scan(topic, partition, fromOffset, endOffset, maxScanned, deadlineMs, s));
    }

    /** What the sink throws (a cancelled or failed replay) is the caller's failure, not the cluster read's. */
    private ScanResult timedScan(RecordSink sink, java.util.function.Function<RecordSink, ScanResult> scan) {
        boolean[] sinkFailed = new boolean[1];
        RecordSink watched = record -> {
            try {
                return sink.accept(record);
            } catch (RuntimeException e) {
                sinkFailed[0] = true;
                throw e;
            }
        };
        long start = System.nanoTime();
        Outcome outcome = Outcome.ERROR;
        try {
            ScanResult result = scan.apply(watched);
            outcome = Outcome.SUCCESS;
            return result;
        } catch (RuntimeException e) {
            outcome = sinkFailed[0] ? Outcome.SUCCESS : outcome(e);
            throw e;
        } finally {
            metrics.kafkaAdmin(Operation.SCAN, outcome, System.nanoTime() - start);
        }
    }

    @Override
    public void close() {
        delegate.close();
    }
}
