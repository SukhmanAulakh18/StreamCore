package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.ClusterPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.Limits;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.Recent;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.DlqRules;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ClusterInfo;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMember;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.GroupMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.kafka.common.TopicPartition;

/**
 * Takes two samples {@code window} apart through a read-only session (ADR-0014, ADR-0023). Which topics and groups are
 * read is decided in the first sample (sorted by name, the first N), so both samples cover the same set.
 */
final class SnapshotCollector {

    /** How far back a dead letter queue's recent records are counted. */
    static final Duration RECENT = Duration.ofMinutes(5);

    private final Duration window;
    private final int maxTopics;
    private final int maxGroups;
    private final int clusterTimeoutMs;
    private final Clock clock;
    private final Sleeper sleeper;

    SnapshotCollector(Duration window, int maxTopics, int maxGroups, int clusterTimeoutMs, Clock clock,
            Sleeper sleeper) {
        this.window = window;
        this.maxTopics = maxTopics;
        this.maxGroups = maxGroups;
        this.clusterTimeoutMs = clusterTimeoutMs;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    private record Sample(
            Instant at, Map<String, GroupMetadata> groups, Map<String, Map<TopicPartition, Long>> committed,
            Map<String, TopicMetadata> topics, Map<TopicPartition, Long> ends) {}

    /** {@code dlqMarks} are the workspace's explicit DLQ markings of this cluster (ADR-0019). */
    DiagnosticSnapshot collect(KafkaSession session, String clusterId, Map<String, Boolean> dlqMarks)
            throws InterruptedException {
        ClusterInfo info = session.describeCluster(clusterTimeoutMs);
        List<String> allTopics = session.listTopicNames().stream().filter(n -> !n.startsWith("__")).sorted().toList();
        List<String> allGroups = session.listConsumerGroupIds().stream().sorted().toList();
        List<String> topicNames = allTopics.stream().limit(maxTopics).toList();
        List<String> groupIds = allGroups.stream().limit(maxGroups).toList();

        Sample first = sample(session, topicNames, groupIds);
        sleeper.sleep(window);
        Sample second = sample(session, topicNames, groupIds);

        long elapsed = Duration.between(first.at(), second.at()).toMillis();
        return new DiagnosticSnapshot(
                clusterId, first.at(), second.at(), elapsed > 0 ? elapsed : window.toMillis(),
                new ClusterPart(info.brokerCount(), info.controllerId()),
                withRecent(session, topics(first, second, dlqMarks), second.at()), groups(groupIds, first, second),
                new Limits(maxTopics, maxGroups, allTopics.size() > maxTopics, allGroups.size() > maxGroups));
    }

    private Sample sample(KafkaSession session, List<String> topicNames, List<String> groupIds) {
        Instant at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, GroupMetadata> groups = session.describeGroups(groupIds);
        // Committed offsets before end offsets, as in the inspect API, so lag is not understated.
        Map<String, Map<TopicPartition, Long>> committed = session.committedOffsets(groupIds);
        Map<String, TopicMetadata> topics = session.describeTopics(topicNames).stream()
                .collect(Collectors.toMap(TopicMetadata::name, t -> t));
        Map<TopicPartition, Long> ends = new HashMap<>();
        topics.values().forEach(t -> t.partitions().forEach(p -> {
            if (p.leader() != null) {
                ends.put(new TopicPartition(t.name(), p.partition()), p.endOffset());
            }
        }));
        // Committed partitions of topics that were not described (over the cap, or internal).
        Set<TopicPartition> others = new HashSet<>();
        committed.values().forEach(m -> m.keySet().stream()
                .filter(tp -> !topics.containsKey(tp.topic())).forEach(others::add));
        if (!others.isEmpty()) {
            Set<String> existing = new HashSet<>(session.listTopicNames());
            others.removeIf(tp -> !existing.contains(tp.topic()));
            ends.putAll(session.endOffsets(others));
        }
        return new Sample(at, groups, committed, topics, ends);
    }

    private static List<TopicPart> topics(Sample first, Sample second, Map<String, Boolean> dlqMarks) {
        return second.topics().values().stream()
                .filter(t -> !t.internal())
                .sorted(Comparator.comparing(TopicMetadata::name))
                .map(t -> new TopicPart(t.name(), false, !DlqRules.NO.equals(DlqRules.status(t.name(), dlqMarks.get(t.name()))),
                        t.partitions().stream().map(p -> partition(t.name(), p, first)).toList()))
                .toList();
    }

    /**
     * How many records each dead letter queue received in the {@link #RECENT} before {@code at}. A queue that gains a
     * message every 20 seconds often shows no growth in a 15-second window; the time index shows it.
     */
    private static List<TopicPart> withRecent(KafkaSession session, List<TopicPart> topics, Instant at) {
        Set<TopicPartition> dlqs = new HashSet<>();
        topics.stream().filter(TopicPart::dlq).forEach(t -> t.partitions().stream()
                .filter(p -> p.endOffset2() >= 0).forEach(p -> dlqs.add(new TopicPartition(t.name(), p.partition()))));
        if (dlqs.isEmpty()) {
            return topics;
        }
        Map<TopicPartition, Long> since;
        try {
            since = session.offsetsForTime(dlqs, at.minus(RECENT));
        } catch (RuntimeException e) {
            return topics; // optional: the two samples still judge the queue
        }
        return topics.stream().map(t -> {
            if (!t.dlq()) {
                return t;
            }
            long records = 0;
            for (PartitionPart p : t.partitions()) {
                Long offset = since.get(new TopicPartition(t.name(), p.partition()));
                if (offset == null) {
                    if (p.endOffset2() >= 0) {
                        return t; // not answered for a readable partition: leave the count unknown
                    }
                    continue;
                }
                records += offset < 0 ? 0 : Math.max(0, p.endOffset2() - Math.max(offset, p.startOffset()));
            }
            return new TopicPart(t.name(), t.internal(), t.dlq(), t.partitions(),
                    new Recent(RECENT.toSeconds(), records));
        }).toList();
    }

    private static PartitionPart partition(String topic, PartitionMetadata p, Sample first) {
        return new PartitionPart(p.partition(), p.leader(), p.replicas(), p.inSyncReplicas(), p.startOffset(),
                first.ends().getOrDefault(new TopicPartition(topic, p.partition()), -1L),
                p.leader() == null ? -1L : p.endOffset());
    }

    private static List<GroupPart> groups(List<String> ids, Sample first, Sample second) {
        List<GroupPart> out = new ArrayList<>();
        for (String id : ids) {
            GroupMetadata g1 = first.groups().get(id);
            GroupMetadata g2 = second.groups().get(id);
            Map<TopicPartition, Long> c1 = first.committed().getOrDefault(id, Map.of());
            Map<TopicPartition, Long> c2 = second.committed().getOrDefault(id, Map.of());
            if (g2 == null && c2.isEmpty()) {
                continue; // deleted between the samples
            }
            Map<TopicPartition, String> owners = new HashMap<>();
            if (g2 != null) {
                for (GroupMember m : g2.members()) {
                    m.assignments().forEach(tp -> owners.put(tp, m.memberId()));
                }
            }
            Set<TopicPartition> all = new HashSet<>(c1.keySet());
            all.addAll(c2.keySet());
            List<GroupPartition> partitions = all.stream()
                    .sorted(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition))
                    .map(tp -> new GroupPartition(tp.topic(), tp.partition(), c1.get(tp), c2.get(tp),
                            first.ends().get(tp), second.ends().get(tp), owners.get(tp)))
                    .toList();
            out.add(new GroupPart(id, g1 == null ? "UNKNOWN" : g1.state(), g2 == null ? "UNKNOWN" : g2.state(),
                    g2 == null ? 0 : g2.members().size(), partitions));
        }
        return out;
    }
}
