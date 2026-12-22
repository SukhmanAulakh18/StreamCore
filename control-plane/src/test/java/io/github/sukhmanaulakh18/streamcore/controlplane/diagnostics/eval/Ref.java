package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import java.util.List;

/** A normalised evidence reference: a topic, a partition of a topic, or a consumer group. */
record Ref(String kind, String topic, Integer partition, String group) {

    static Ref topic(String topic) {
        return new Ref("topic", topic, null, null);
    }

    static Ref partition(String topic, Integer partition) {
        return new Ref("partition", topic, partition, null);
    }

    static Ref group(String group) {
        return new Ref("group", null, null, group);
    }

    /**
     * A {@code group-partition} reference counts as both its group and its partition, so that a system that cites the
     * pair and one that cites the two separately score the same. Fields that do not belong to the kind are ignored; an
     * unknown kind gives nothing.
     */
    static List<Ref> normalise(String kind, String topic, Integer partition, String group) {
        return switch (kind) {
            case "topic" -> List.of(topic(topic));
            case "partition" -> List.of(partition(topic, partition));
            case "group" -> List.of(group(group));
            case "group-partition" -> List.of(group(group), partition(topic, partition));
            default -> List.of();
        };
    }

    boolean in(DiagnosticSnapshot s) {
        return switch (kind) {
            case "group" -> s.groups().stream().anyMatch(g -> g.id().equals(group));
            case "topic" -> s.topics().stream().anyMatch(t -> t.name().equals(topic));
            default -> s.topics().stream().anyMatch(t -> t.name().equals(topic)
                    && t.partitions().stream().anyMatch(p -> Integer.valueOf(p.partition()).equals(partition)));
        };
    }
}
