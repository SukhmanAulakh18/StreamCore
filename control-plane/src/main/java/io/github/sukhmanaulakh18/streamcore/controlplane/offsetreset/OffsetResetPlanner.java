package io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset;

import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.PartitionMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.TopicMetadata;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.PartitionPlan;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Target;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.apache.kafka.common.TopicPartition;

/** Computes what a reset would do, from metadata only: nothing is read from records and nothing is written. */
final class OffsetResetPlanner {

    private OffsetResetPlanner() {}

    /** {@code partitions} empty means all of the topic's, or for explicit offsets the ones given. */
    static Plan plan(KafkaSession session, String group, String topic, List<Integer> partitions, Target target,
            boolean production) {
        if (!session.describeGroups(List.of(group)).containsKey(group)) {
            throw ApiException.notFound("Consumer group");
        }
        TopicMetadata metadata = describe(session, topic);
        if (metadata.internal()) {
            throw ApiException.unprocessable("The offsets of an internal topic cannot be reset.");
        }
        TreeSet<Integer> selected = new TreeSet<>(partitions);
        if (selected.isEmpty()) {
            if (OffsetResetDtos.OFFSET.equals(target.kind())) {
                selected.addAll(target.offsets().keySet());
            } else {
                metadata.partitions().forEach(p -> selected.add(p.partition()));
            }
        }
        if (OffsetResetDtos.OFFSET.equals(target.kind()) && !selected.equals(target.offsets().keySet())) {
            throw ApiException.validation("target.offsets", "Give one offset for each selected partition.");
        }
        List<PartitionMetadata> bounds = new ArrayList<>();
        for (int partition : selected) {
            PartitionMetadata p = metadata.partitions().stream().filter(x -> x.partition() == partition).findFirst()
                    .orElseThrow(() -> ApiException.validation("partitions", "Partition " + partition
                            + " does not exist."));
            if (p.leader() == null) {
                throw ApiException.unprocessable("Partition " + partition + " has no leader, so its offsets cannot be "
                        + "read.");
            }
            bounds.add(p);
        }
        Map<TopicPartition, Long> committed = committed(session, group);
        Map<TopicPartition, Long> atTime = OffsetResetDtos.TIMESTAMP.equals(target.kind())
                ? session.offsetsForTime(bounds.stream().map(p -> new TopicPartition(topic, p.partition())).toList(),
                        Instant.parse(target.timestamp()))
                : Map.of();

        List<PartitionPlan> plans = new ArrayList<>();
        long skipped = 0;
        long reread = 0;
        for (PartitionMetadata p : bounds) {
            TopicPartition tp = new TopicPartition(topic, p.partition());
            Long current = committed.get(tp);
            long wanted = switch (target.kind()) {
                case OffsetResetDtos.EARLIEST -> p.startOffset();
                case OffsetResetDtos.LATEST -> p.endOffset();
                case OffsetResetDtos.TIMESTAMP -> {
                    long found = atTime.getOrDefault(tp, -1L);
                    yield found < 0 ? p.endOffset() : found;
                }
                case OffsetResetDtos.OFFSET -> target.offsets().get(p.partition());
                default -> shifted(p.partition(), current, target.shift());
            };
            long next = Math.clamp(wanted, p.startOffset(), p.endOffset());
            PartitionPlan plan = new PartitionPlan(p.partition(), current, next,
                    current == null ? 0 : Math.max(0, next - current), current == null ? 0 : Math.max(0, current - next));
            skipped += plan.skipped();
            reread += plan.reread();
            plans.add(plan);
        }
        return new Plan(production, plans, skipped, reread);
    }

    private static long shifted(int partition, Long current, long by) {
        if (current == null) {
            throw ApiException.unprocessable("Partition " + partition + " has no committed offset to shift from. "
                    + "Leave it out, or use another target.");
        }
        long sum = current + by;
        // Overflow only upwards: a committed offset is not negative.
        return by > 0 && sum < 0 ? Long.MAX_VALUE : sum;
    }

    static TopicMetadata describe(KafkaSession session, String topic) {
        List<TopicMetadata> found = session.describeTopics(List.of(topic));
        if (found.isEmpty()) {
            throw ApiException.notFound("Topic");
        }
        return found.get(0);
    }

    static Map<TopicPartition, Long> committed(KafkaSession session, String group) {
        return session.committedOffsets(List.of(group)).getOrDefault(group, Map.of());
    }
}
