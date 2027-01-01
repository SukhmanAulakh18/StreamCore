package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMember;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawRecord;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RecordSink;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsSpec;
import org.apache.kafka.clients.admin.ListGroupsOptions;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.MemberDescription;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicCollection;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/**
 * Read-only Kafka access (ADR-0014). Only {@code list*} and {@code describe*} Admin calls are used, and events are
 * read by an assigned consumer with no {@code group.id} that never commits.
 */
final class AdminKafkaSession implements KafkaSession {

    private static final String CLIENT_ID = "streamcore-control-plane";
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);
    private static final int OUT_OF_RANGE_RETRIES = 3;

    private final ClusterConnection connection;
    private final StreamcoreProperties properties;
    private final Admin admin;

    AdminKafkaSession(ClusterConnection connection, StreamcoreProperties properties) {
        this.connection = connection;
        this.properties = properties;
        this.admin = Admin.create(commonConfig());
    }

    private Properties commonConfig() {
        return config(connection, properties);
    }

    static Properties config(ClusterConnection connection, StreamcoreProperties properties) {
        Properties p = new Properties();
        p.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, connection.bootstrapServers());
        p.put(CommonClientConfigs.CLIENT_ID_CONFIG, CLIENT_ID);
        p.put(CommonClientConfigs.REQUEST_TIMEOUT_MS_CONFIG, properties.kafka().requestTimeoutMs());
        p.put(CommonClientConfigs.DEFAULT_API_TIMEOUT_MS_CONFIG, properties.kafka().defaultApiTimeoutMs());
        p.putAll(SecurityConfigs.build(connection));
        p.put("enable.metrics.push", false);
        return p;
    }

    @Override
    public ClusterInfo describeCluster(int timeoutMs) {
        DescribeClusterResult result = admin.describeCluster(new DescribeClusterOptions().timeoutMs(timeoutMs));
        String id = await(result.clusterId());
        Collection<Node> nodes = await(result.nodes());
        Node controller = await(result.controller());
        return new ClusterInfo(id, nodes.size(), controller == null || controller.isEmpty() ? null : controller.id());
    }

    @Override
    public List<String> listTopicNames() {
        return new ArrayList<>(new TreeSet<>(await(admin.listTopics(new ListTopicsOptions().listInternal(true)).names())));
    }

    @Override
    public List<TopicMetadata> describeTopics(Collection<String> names) {
        if (names.isEmpty()) {
            return List.of();
        }
        Map<String, KafkaFuture<TopicDescription>> futures =
                admin.describeTopics(TopicCollection.ofTopicNames(names)).topicNameValues();
        Map<String, TopicDescription> descriptions = new TreeMap<>();
        for (Map.Entry<String, KafkaFuture<TopicDescription>> e : futures.entrySet()) {
            try {
                descriptions.put(e.getKey(), await(e.getValue()));
            } catch (UnknownTopicOrPartitionException missing) {
                // not found: left out
            }
        }
        Map<TopicPartition, OffsetSpec> earliest = new LinkedHashMap<>();
        Map<TopicPartition, OffsetSpec> latest = new LinkedHashMap<>();
        descriptions.forEach((name, d) -> d.partitions().forEach(p -> {
            TopicPartition tp = new TopicPartition(name, p.partition());
            // A leaderless partition has no offsets to ask for: the request would only time out. It reports 0.
            if (p.leader() != null && !p.leader().isEmpty()) {
                earliest.put(tp, OffsetSpec.earliest());
                latest.put(tp, OffsetSpec.latest());
            }
        }));
        Map<TopicPartition, Long> startOffsets = offsets(admin.listOffsets(earliest), earliest.keySet());
        Map<TopicPartition, Long> endOffsets = offsets(admin.listOffsets(latest), latest.keySet());

        List<TopicMetadata> result = new ArrayList<>();
        descriptions.forEach((name, d) -> {
            List<PartitionMetadata> partitions = d.partitions().stream().map(p -> {
                TopicPartition tp = new TopicPartition(name, p.partition());
                return new PartitionMetadata(
                        p.partition(),
                        p.leader() == null || p.leader().isEmpty() ? null : p.leader().id(),
                        p.replicas().stream().map(Node::id).toList(),
                        p.isr().stream().map(Node::id).toList(),
                        startOffsets.getOrDefault(tp, 0L),
                        endOffsets.getOrDefault(tp, 0L));
            }).sorted(Comparator.comparingInt(PartitionMetadata::partition)).toList();
            result.add(new TopicMetadata(name, d.isInternal() || name.startsWith("__"), partitions));
        });
        return result;
    }

    private static Map<TopicPartition, Long> offsets(ListOffsetsResult result, Set<TopicPartition> partitions) {
        Map<TopicPartition, Long> out = new HashMap<>();
        for (TopicPartition tp : partitions) {
            try {
                out.put(tp, await(result.partitionResult(tp)).offset());
            } catch (UnknownTopicOrPartitionException gone) {
                // topic deleted meanwhile: left out
            }
        }
        return out;
    }

    @Override
    public Map<String, String> topicConfigs(String topic) {
        ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
        Config config = await(admin.describeConfigs(List.of(resource)).values().get(resource));
        Map<String, String> out = new TreeMap<>();
        for (ConfigEntry entry : config.entries()) {
            if (entry.source() == ConfigEntry.ConfigSource.DYNAMIC_TOPIC_CONFIG && !entry.isSensitive()
                    && entry.value() != null) {
                out.put(entry.name(), entry.value());
            }
        }
        return out;
    }

    @Override
    public List<String> listConsumerGroupIds() {
        return await(admin.listGroups(ListGroupsOptions.forConsumerGroups()).all()).stream()
                .map(g -> g.groupId()).sorted().toList();
    }

    @Override
    public Map<String, GroupMetadata> describeGroups(Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return Map.of();
        }
        var futures = admin.describeConsumerGroups(groupIds).describedGroups();
        Map<String, GroupMetadata> out = new TreeMap<>();
        for (var e : futures.entrySet()) {
            try {
                var d = await(e.getValue());
                List<GroupMember> members = new ArrayList<>();
                for (MemberDescription m : d.members()) {
                    members.add(new GroupMember(m.consumerId(), m.clientId(), m.host(),
                            new ArrayList<>(m.assignment().topicPartitions())));
                }
                out.put(e.getKey(), new GroupMetadata(e.getKey(), d.groupState().name(), members));
            } catch (GroupIdNotFoundException missing) {
                // not found: left out
            }
        }
        return out;
    }

    @Override
    public Map<String, Map<TopicPartition, Long>> committedOffsets(Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return Map.of();
        }
        Map<String, ListConsumerGroupOffsetsSpec> specs = new LinkedHashMap<>();
        groupIds.forEach(id -> specs.put(id, new ListConsumerGroupOffsetsSpec()));
        Map<String, Map<TopicPartition, OffsetAndMetadata>> raw = await(admin.listConsumerGroupOffsets(specs).all());
        Map<String, Map<TopicPartition, Long>> out = new HashMap<>();
        raw.forEach((group, offsets) -> {
            Map<TopicPartition, Long> m = new HashMap<>();
            offsets.forEach((tp, oam) -> {
                if (oam != null) {
                    m.put(tp, oam.offset());
                }
            });
            out.put(group, m);
        });
        groupIds.forEach(id -> out.putIfAbsent(id, Map.of()));
        return out;
    }

    @Override
    public void alterCommittedOffsets(String groupId, Map<TopicPartition, Long> offsets) {
        Map<TopicPartition, OffsetAndMetadata> values = new LinkedHashMap<>();
        offsets.forEach((tp, offset) -> values.put(tp, new OffsetAndMetadata(offset)));
        await(admin.alterConsumerGroupOffsets(groupId, values).all());
    }

    @Override
    public Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions) {
        if (partitions.isEmpty()) {
            return Map.of();
        }
        Map<TopicPartition, OffsetSpec> spec = new LinkedHashMap<>();
        partitions.forEach(tp -> spec.put(tp, OffsetSpec.latest()));
        return offsets(admin.listOffsets(spec), spec.keySet());
    }

    @Override
    public Map<TopicPartition, Long> offsetsForTime(Collection<TopicPartition> partitions, Instant since) {
        if (partitions.isEmpty()) {
            return Map.of();
        }
        Map<TopicPartition, OffsetSpec> spec = new LinkedHashMap<>();
        partitions.forEach(tp -> spec.put(tp, OffsetSpec.forTimestamp(since.toEpochMilli())));
        return offsets(admin.listOffsets(spec), spec.keySet());
    }

    @Override
    public ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, RecordSink sink) {
        return scan(topic, partition, fromOffset, endOffset, maxScanned, properties.events().scanDeadlineMs(), sink);
    }

    @Override
    public ScanResult scan(String topic, int partition, long fromOffset, long endOffset, int maxScanned, long deadlineMs,
            RecordSink sink) {
        Properties config = commonConfig();
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        // No group.id and no commits: reading leaves no trace on the cluster.
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500);
        config.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, 4 * 1024 * 1024);
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");

        TopicPartition tp = new TopicPartition(topic, partition);
        long deadline = System.nanoTime() + Duration.ofMillis(deadlineMs).toNanos();
        try (KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(config)) {
            consumer.assign(List.of(tp));
            consumer.seek(tp, fromOffset);
            long next = fromOffset;
            int scanned = 0;
            int outOfRange = 0;
            while (next < endOffset) {
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000;
                if (remainingMs <= 0) {
                    return new ScanResult(next, scanned, true);
                }
                ConsumerRecords<byte[], byte[]> records;
                try {
                    records = consumer.poll(Duration.ofMillis(Math.min(500, remainingMs)));
                } catch (OffsetOutOfRangeException e) {
                    // Retention removed the data under us: restart from the new beginning.
                    if (++outOfRange > OUT_OF_RANGE_RETRIES) {
                        throw e;
                    }
                    consumer.seekToBeginning(List.of(tp));
                    next = consumer.position(tp);
                    continue;
                }
                for (ConsumerRecord<byte[], byte[]> r : records.records(tp)) {
                    if (r.offset() >= endOffset) {
                        return new ScanResult(null, scanned, false);
                    }
                    scanned++;
                    next = r.offset() + 1;
                    if (sink.accept(toRaw(r))) {
                        return new ScanResult(next >= endOffset ? null : next, scanned, false);
                    }
                    if (scanned >= maxScanned) {
                        return new ScanResult(next >= endOffset ? null : next, scanned, next < endOffset);
                    }
                }
                // The position also moves past transaction markers and aborted records.
                next = Math.max(next, consumer.position(tp));
            }
            return new ScanResult(null, scanned, false);
        }
    }

    private static RawRecord toRaw(ConsumerRecord<byte[], byte[]> r) {
        List<RawHeader> headers = new ArrayList<>();
        r.headers().forEach(h -> headers.add(new RawHeader(h.key(), h.value())));
        return new RawRecord(r.partition(), r.offset(), r.timestamp(), r.key(), r.value(), headers);
    }

    @Override
    public void close() {
        admin.close(CLOSE_TIMEOUT);
    }

    /** Waits for a Kafka future and rethrows the real cause (timeouts, unknown topic, ...) unwrapped. */
    static <T> T await(KafkaFuture<T> future) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new KafkaException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptException(e);
        }
    }
}
