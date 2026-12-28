package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The taxonomy a hypothesis is labelled with: the rule ids, {@code none} (healthy) and {@code other} (a real cause no
 * rule encodes). The evaluation set (docs/diagnostics/evaluation.md) uses the same names.
 */
public final class CauseCategory {

    public static final String NONE = "none";
    public static final String OTHER = "other";

    private static final Map<String, String> DESCRIPTIONS = descriptions();

    /** Every category, in the order the model is shown them. */
    public static final List<String> ALL = List.copyOf(DESCRIPTIONS.keySet());

    /** The categories with a section in docs/runbooks/kafka-incidents.md; each is also the section's anchor. */
    public static final List<String> RUNBOOKS =
            ALL.stream().filter(c -> !c.equals(NONE) && !c.equals(OTHER)).toList();

    private CauseCategory() {}

    /** The runbook anchor for a category, or null if it has no runbook. */
    public static String runbook(String category) {
        return category != null && RUNBOOKS.contains(category) ? category : null;
    }

    /** One line per category, for the system prompt. */
    static String promptList() {
        return DESCRIPTIONS.entrySet().stream().map(e -> "- " + e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("\n"));
    }

    private static Map<String, String> descriptions() {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("offline-partitions", "partitions have no leader.");
        d.put("under-replicated-partitions", "partitions have fewer in-sync replicas than assigned replicas.");
        d.put("partition-skew", "a few partitions of a topic receive far more messages than the others.");
        d.put("consumer-lag-growing", "a consumer group is falling behind its producers.");
        d.put("stuck-consumer", "a group with members stops committing on partitions that receive messages.");
        d.put("lag-without-members", "messages wait for a group that has no members.");
        d.put("rebalancing", "a group keeps rebalancing instead of processing.");
        d.put("unassigned-partitions", "a stable group has partitions that no member owns.");
        d.put("dlq-inflow", "messages are arriving in, or waiting in, a dead letter queue.");
        d.put(NONE, "nothing is wrong.");
        d.put(OTHER, "a real cause that none of the above describes.");
        return d;
    }
}
