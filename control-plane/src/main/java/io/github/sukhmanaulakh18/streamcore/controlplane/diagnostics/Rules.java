package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Evidence;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Severity;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.CauseCategory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;

/** The built-in rules (ADR-0023). Conditions and defaults are documented in docs/diagnostics/README.md. */
public final class Rules {

    private static final Set<String> REBALANCING =
            Set.of("PREPARING_REBALANCE", "COMPLETING_REBALANCE", "ASSIGNING", "RECONCILING");

    private record Named(String id, BiFunction<DiagnosticSnapshot, Thresholds, List<Finding>> body) implements Rule {
        @Override
        public List<Finding> evaluate(DiagnosticSnapshot s, Thresholds t) {
            return body.apply(s, t);
        }
    }

    public static final Rule OFFLINE_PARTITIONS = new Named("offline-partitions", (s, t) -> offline(s));
    public static final Rule UNDER_REPLICATED = new Named("under-replicated-partitions", (s, t) -> underReplicated(s));
    public static final Rule PARTITION_SKEW = new Named("partition-skew", Rules::skew);
    public static final Rule CONSUMER_LAG_GROWING = new Named("consumer-lag-growing", Rules::lagGrowing);
    public static final Rule STUCK_CONSUMER = new Named("stuck-consumer", (s, t) -> stuck(s));
    public static final Rule LAG_WITHOUT_MEMBERS = new Named("lag-without-members", (s, t) -> lagWithoutMembers(s));
    public static final Rule REBALANCING_GROUP = new Named("rebalancing", (s, t) -> rebalancing(s));
    public static final Rule UNASSIGNED_PARTITIONS = new Named("unassigned-partitions", (s, t) -> unassigned(s));
    public static final Rule DLQ_INFLOW = new Named("dlq-inflow", (s, t) -> dlqInflow(s));

    public static final List<Rule> ALL = List.of(
            OFFLINE_PARTITIONS, UNDER_REPLICATED, PARTITION_SKEW, CONSUMER_LAG_GROWING, STUCK_CONSUMER,
            LAG_WITHOUT_MEMBERS, REBALANCING_GROUP, UNASSIGNED_PARTITIONS, DLQ_INFLOW);

    private static final Comparator<String> TEXT = Comparator.nullsFirst(Comparator.naturalOrder());
    private static final Comparator<Evidence> EVIDENCE_ORDER = Comparator
            .comparing(Evidence::topic, TEXT)
            .thenComparing(Evidence::partition, Comparator.nullsFirst(Comparator.<Integer>naturalOrder()))
            .thenComparing(Evidence::group, TEXT)
            .thenComparing(Evidence::metric, TEXT);

    private Rules() {}

    /**
     * Runs every rule, then ranks causes ({@link CauseRanking}): a finding comes before the ones it explains, and
     * unrelated findings are ordered by severity, rule id, then the references of their evidence.
     */
    public static List<Finding> evaluate(DiagnosticSnapshot s, Thresholds t) {
        List<Finding> out = new ArrayList<>();
        ALL.forEach(rule -> out.addAll(rule.evaluate(s, t)));
        out.sort(Comparator.comparing(Finding::severity).thenComparing(Finding::ruleId)
                .thenComparing(f -> f.evidence().get(0), EVIDENCE_ORDER)
                .thenComparing(Finding::title));
        return CauseRanking.rank(s, t, out);
    }

    // ---- topics -----------------------------------------------------------------------------------------------

    static boolean offline(PartitionPart p) {
        return p.leader() == null || p.leader() < 0;
    }

    private static List<Finding> offline(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (TopicPart topic : s.topics()) {
            List<Evidence> evidence = topic.partitions().stream().filter(Rules::offline)
                    .map(p -> partition(topic.name(), p.partition(), "leader", "none", "a leader is required"))
                    .toList();
            if (!evidence.isEmpty()) {
                out.add(finding("offline-partitions", Severity.CRITICAL,
                        "Topic " + topic.name() + " has offline partitions",
                        evidence.size() + " partition(s) have no leader, so they cannot be read from or written to.",
                        evidence,
                        "Check that the brokers holding these replicas are running.",
                        "Read the controller and broker logs for leader election errors."));
            }
        }
        return out;
    }

    private static List<Finding> underReplicated(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (TopicPart topic : s.topics()) {
            List<Evidence> evidence = topic.partitions().stream()
                    .filter(p -> !offline(p) && p.isr().size() < p.replicas().size())
                    .map(p -> partition(topic.name(), p.partition(), "isr-size", Integer.toString(p.isr().size()),
                            "replicas = " + p.replicas().size()))
                    .toList();
            if (!evidence.isEmpty()) {
                out.add(finding("under-replicated-partitions", Severity.WARNING,
                        "Topic " + topic.name() + " is under-replicated",
                        evidence.size() + " partition(s) have fewer in-sync replicas than assigned replicas, which lowers"
                                + " how many broker failures the data survives.",
                        evidence,
                        "Check the health, disk and network of the brokers that are missing from the ISR."));
            }
        }
        return out;
    }

    private static List<Finding> skew(DiagnosticSnapshot s, Thresholds t) {
        List<Finding> out = new ArrayList<>();
        for (TopicPart topic : s.topics()) {
            List<PartitionPart> partitions = topic.partitions().stream().filter(p -> p.endOffset2() >= 0).toList();
            long messages = partitions.stream().mapToLong(p -> Math.max(0, p.endOffset2() - p.startOffset())).sum();
            if (partitions.size() < 2 || messages < t.skewMinMessages()) {
                continue;
            }
            boolean byGrowth = partitions.stream().mapToLong(Rules::growth).sum() >= t.skewMinGrowth();
            double total = partitions.stream().mapToLong(p -> byGrowth ? growth(p) : p.endOffset2()).sum();
            double mean = total / partitions.size();
            if (mean <= 0) {
                continue;
            }
            String metric = byGrowth ? "growth-over-mean" : "end-offset-over-mean";
            List<Evidence> evidence = new ArrayList<>();
            for (PartitionPart p : partitions) {
                long value = byGrowth ? growth(p) : p.endOffset2();
                double ratio = value / mean;
                if (ratio >= t.skewRatio()) {
                    evidence.add(partition(topic.name(), p.partition(), metric,
                            decimal(ratio) + " (" + value + " vs mean " + decimal(mean) + ")", ">= " + t.skewRatio()));
                }
            }
            if (!evidence.isEmpty()) {
                out.add(finding("partition-skew", Severity.WARNING,
                        "Topic " + topic.name() + " is skewed",
                        (byGrowth ? "New messages are concentrated in " : "Messages are concentrated in ")
                                + evidence.size() + " partition(s), so their consumers do far more work than the others.",
                        evidence,
                        "Check how the producers choose record keys; a few very frequent keys cause hot partitions."));
            }
        }
        return out;
    }

    private static long growth(PartitionPart p) {
        return p.endOffset1() < 0 || p.endOffset2() < 0 ? 0 : Math.max(0, p.endOffset2() - p.endOffset1());
    }

    private static List<Finding> dlqInflow(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (TopicPart topic : s.topics()) {
            if (!topic.dlq()) {
                continue;
            }
            long grown = topic.partitions().stream().mapToLong(Rules::growth).sum();
            long size = topic.partitions().stream().filter(p -> p.endOffset2() >= 0)
                    .mapToLong(p -> Math.max(0, p.endOffset2() - p.startOffset())).sum();
            if (grown > 0) {
                double rate = grown * 1000.0 / Math.max(1, s.windowMillis());
                out.add(finding("dlq-inflow", Severity.WARNING,
                        "Dead letter queue " + topic.name() + " is receiving messages",
                        "Messages arrived in this dead letter queue during the window, so some processing is failing now.",
                        List.of(topic(topic.name(), "end-offset-growth", Long.toString(grown), "> 0"),
                                topic(topic.name(), "messages-per-second", decimal(rate), "> 0")),
                        "Browse the newest events of the queue and their failure headers.",
                        "Check the logs of the consumer that writes to this queue."));
            } else if (topic.recent() != null && topic.recent().records() > 0) {
                long minutes = Math.max(1, topic.recent().seconds() / 60);
                out.add(finding("dlq-inflow", Severity.WARNING,
                        "Dead letter queue " + topic.name() + " is receiving messages",
                        topic.recent().records() + (topic.recent().records() == 1 ? " message" : " messages")
                                + " arrived in this dead letter queue in the last " + minutes
                                + " minutes, by their record timestamps, though none arrived during the window. Some "
                                + "processing is still failing.",
                        List.of(topic(topic.name(), "records-last-" + minutes + "-minutes",
                                Long.toString(topic.recent().records()), "> 0")),
                        "Browse the newest events of the queue and their failure headers.",
                        "Check the logs of the consumer that writes to this queue."));
            } else if (size > 0) {
                out.add(finding("dlq-inflow", Severity.INFO,
                        "Dead letter queue " + topic.name() + " holds messages",
                        "The queue is not growing in this window, but it holds messages that may still need attention.",
                        List.of(topic(topic.name(), "messages", Long.toString(size), "> 0")),
                        "Browse the events of the queue and decide whether they should be replayed."));
            }
        }
        return out;
    }

    // ---- consumer groups --------------------------------------------------------------------------------------

    private static boolean hasLag2(GroupPartition p) {
        return p.committed2() != null && p.endOffset2() != null;
    }

    private static long lag(long end, long committed) {
        return Math.max(0, end - committed);
    }

    static List<Finding> lagGrowing(DiagnosticSnapshot s, Thresholds t) {
        List<Finding> out = new ArrayList<>();
        for (GroupPart g : s.groups()) {
            // Only partitions known in both samples, so that the two totals are comparable.
            long first = 0;
            long second = 0;
            long produced = 0;
            for (GroupPartition p : g.partitions()) {
                if (hasLag2(p) && p.committed1() != null && p.endOffset1() != null) {
                    first += lag(p.endOffset1(), p.committed1());
                    second += lag(p.endOffset2(), p.committed2());
                    produced += Math.max(0, p.endOffset2() - p.endOffset1());
                }
            }
            long grown = second - first;
            // Relative to traffic: on a busy topic a small rise in lag is noise, not a group falling behind.
            double share = produced > 0 ? (double) grown / produced : 0;
            boolean fast = grown >= t.lagGrowthMin() && share >= t.lagGrowthShareMin();
            // A consumer only somewhat slower than a quiet topic adds few records in one window but piles up a
            // backlog: then a larger share of the traffic, and minutes of it already waiting, stand in for the size.
            double backlogSeconds = produced > 0 ? second * (s.windowMillis() / 1000.0) / produced : 0;
            boolean slow = grown >= t.lagSlowGrowthMin() && share >= t.lagSlowGrowthShareMin()
                    && backlogSeconds >= t.lagBacklogSecondsMin();
            if (grown > 0 && second >= t.lagMin() && (fast || slow)) {
                List<Evidence> evidence = new ArrayList<>(List.of(
                        group(g.id(), "total-lag-first", Long.toString(first), null),
                        group(g.id(), "total-lag-second", Long.toString(second), ">= " + t.lagMin()),
                        group(g.id(), "total-lag-growth", Long.toString(grown),
                                ">= " + (fast ? t.lagGrowthMin() : t.lagSlowGrowthMin())),
                        group(g.id(), "lag-growth-share-of-produced", decimal(share) + " (" + grown + " of "
                                + produced + " produced)",
                                ">= " + (fast ? t.lagGrowthShareMin() : t.lagSlowGrowthShareMin()))));
                if (!fast) {
                    evidence.add(group(g.id(), "lag-in-seconds-of-traffic", decimal(backlogSeconds),
                            ">= " + t.lagBacklogSecondsMin()));
                }
                out.add(finding("consumer-lag-growing", Severity.WARNING,
                        "Lag of group " + g.id() + " is growing",
                        "The group is falling behind: its total lag rose between the two samples.",
                        evidence,
                        "Compare the rate of incoming messages with the processing rate of the consumers.",
                        "Check whether more consumers (up to one per partition) are needed."));
            }
        }
        return out;
    }

    private static List<Finding> stuck(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (GroupPart g : s.groups()) {
            if (g.members() <= 0) {
                continue;
            }
            Set<String> saturated = saturatedMembers(g);
            List<Evidence> evidence = new ArrayList<>();
            for (GroupPartition p : g.partitions()) {
                if (hasLag2(p) && p.committed2().equals(p.committed1()) && p.endOffset1() != null
                        && p.endOffset2() > p.endOffset1() && lag(p.endOffset2(), p.committed2()) > 0
                        && (p.ownerMemberId() == null || !saturated.contains(p.ownerMemberId()))) {
                    evidence.add(groupPartition(g.id(), p, "lag", lag(p.endOffset2(), p.committed2())
                            + " (committed " + p.committed2() + " unchanged, end " + p.endOffset1() + " -> "
                            + p.endOffset2() + ")", "> 0 with no commit progress"));
                }
            }
            if (!evidence.isEmpty()) {
                // Critical only when the whole group made no commit progress; a group that still commits on other
                // partitions is slow or stalled on some, which is a warning (a slow consumer can look like this).
                boolean anyProgress = g.partitions().stream().anyMatch(p -> p.committed1() != null && p.committed2() != null
                        && p.committed2() > p.committed1());
                out.add(finding("stuck-consumer", anyProgress ? Severity.WARNING : Severity.CRITICAL,
                        anyProgress ? "Group " + g.id() + " is stalled on " + evidence.size() + " partition(s)"
                                : "Group " + g.id() + " is not making progress",
                        anyProgress
                                ? "The group committed on other partitions, but on " + evidence.size() + " partition(s)"
                                        + " its committed offset did not move while new messages arrived."
                                : "The group has members, but on " + evidence.size() + " partition(s) its committed offset"
                                        + " did not move while new messages arrived, and it committed nowhere else.",
                        evidence,
                        "Look for errors or retries on one record in the logs of the owning consumer.",
                        "Check whether the consumer commits less often than the sampling window."));
            }
        }
        return out;
    }

    /**
     * Members that are slow rather than stalled: on the partitions where their commits moved, more is still waiting than
     * one window brought in. Such a member works through a backlog in batches and may not reach every partition between
     * two samples, so a partition of theirs that did not move is not evidence of a stall.
     */
    private static Set<String> saturatedMembers(GroupPart g) {
        Map<String, long[]> byMember = new HashMap<>();
        for (GroupPartition p : g.partitions()) {
            if (p.ownerMemberId() != null && hasLag2(p) && p.committed1() != null && p.committed2() > p.committed1()
                    && p.endOffset1() != null) {
                long[] sums = byMember.computeIfAbsent(p.ownerMemberId(), m -> new long[2]);
                sums[0] += lag(p.endOffset2(), p.committed2());
                sums[1] += Math.max(0, p.endOffset2() - p.endOffset1());
            }
        }
        return byMember.entrySet().stream().filter(e -> e.getValue()[0] > e.getValue()[1]).map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    private static List<Finding> lagWithoutMembers(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (GroupPart g : s.groups()) {
            if (g.members() != 0) {
                continue;
            }
            long total = 0;
            List<Evidence> partitions = new ArrayList<>();
            for (GroupPartition p : g.partitions()) {
                if (hasLag2(p) && lag(p.endOffset2(), p.committed2()) > 0) {
                    long lag = lag(p.endOffset2(), p.committed2());
                    total += lag;
                    partitions.add(groupPartition(g.id(), p, "lag", Long.toString(lag), "> 0"));
                }
            }
            if (total > 0) {
                List<Evidence> evidence = new ArrayList<>();
                evidence.add(group(g.id(), "members", "0", "0"));
                evidence.add(group(g.id(), "total-lag", Long.toString(total), "> 0"));
                evidence.addAll(partitions);
                out.add(finding("lag-without-members", Severity.WARNING,
                        "Group " + g.id() + " has lag and no consumers",
                        "Messages are waiting for this group, but it has no members to read them.",
                        evidence,
                        "Check that the consumer application is running and can reach the cluster.",
                        "If the group is no longer used, its old offsets explain the lag."));
            }
        }
        return out;
    }

    private static List<Finding> rebalancing(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (GroupPart g : s.groups()) {
            if (REBALANCING.contains(String.valueOf(g.state1())) && REBALANCING.contains(String.valueOf(g.state2()))) {
                out.add(finding("rebalancing", Severity.WARNING,
                        "Group " + g.id() + " is rebalancing",
                        "The group was rebalancing in both samples, during which its consumers may not process messages.",
                        List.of(group(g.id(), "state-first", g.state1(), "rebalancing"),
                                group(g.id(), "state-second", g.state2(), "rebalancing")),
                        "Check for consumers that restart, miss heartbeats or exceed max.poll.interval.ms."));
            }
        }
        return out;
    }

    private static List<Finding> unassigned(DiagnosticSnapshot s) {
        List<Finding> out = new ArrayList<>();
        for (GroupPart g : s.groups()) {
            if (!"STABLE".equals(g.state2()) || g.members() <= 0) {
                continue;
            }
            List<Evidence> evidence = g.partitions().stream()
                    .filter(p -> p.committed2() != null && p.ownerMemberId() == null)
                    .map(p -> groupPartition(g.id(), p, "owner", "none", "an owning member is expected"))
                    .toList();
            if (!evidence.isEmpty()) {
                out.add(finding("unassigned-partitions", Severity.WARNING,
                        "Group " + g.id() + " has partitions without an owner",
                        "The group is stable, yet " + evidence.size() + " partition(s) it has committed offsets for are"
                                + " assigned to no member.",
                        evidence,
                        "Check which topics the running consumers subscribe to; old offsets of a dropped topic also"
                                + " look like this."));
            }
        }
        return out;
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static Finding finding(String ruleId, Severity severity, String title, String explanation,
            List<Evidence> evidence, String... nextChecks) {
        return new Finding(ruleId, severity, title, explanation,
                evidence.stream().sorted(EVIDENCE_ORDER).toList(), List.of(nextChecks), CauseCategory.runbook(ruleId));
    }

    private static Evidence topic(String topic, String metric, String value, String threshold) {
        return new Evidence("topic", topic, null, null, metric, value, threshold);
    }

    private static Evidence partition(String topic, int partition, String metric, String value, String threshold) {
        return new Evidence("partition", topic, partition, null, metric, value, threshold);
    }

    private static Evidence group(String group, String metric, String value, String threshold) {
        return new Evidence("group", null, null, group, metric, value, threshold);
    }

    private static Evidence groupPartition(String group, GroupPartition p, String metric, String value, String threshold) {
        return new Evidence("group-partition", p.topic(), p.partition(), group, metric, value, threshold);
    }

    private static String decimal(double d) {
        return String.format(Locale.ROOT, "%.2f", d);
    }
}
