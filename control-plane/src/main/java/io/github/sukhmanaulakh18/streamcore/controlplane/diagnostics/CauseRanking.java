package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Evidence;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Severity;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.DlqRules;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Links a finding to the upstream one that explains it and puts causes first (ADR-0030). Links follow only the table of
 * the ADR and only between findings that share an object; a link always goes down the chain {@code offline,
 * under-replicated} or {@code no members / rebalancing / skew, stalled, lag / dead letters}, so there are no cycles.
 */
final class CauseRanking {

    private CauseRanking() {}

    /** {@code findings} must be in severity order; unrelated findings keep that order. */
    static List<Finding> rank(DiagnosticSnapshot s, Thresholds t, List<Finding> findings) {
        int n = findings.size();
        int[] parent = IntStream.range(0, n).map(i -> parentOf(s, t, findings, i)).toArray();
        // A tree of cause and effects is as severe as its worst member, and takes its place by that and its root.
        Severity[] worst = findings.stream().map(Finding::severity).toArray(Severity[]::new);
        for (int i = 0; i < n; i++) {
            int root = i;
            while (parent[root] >= 0) {
                root = parent[root];
            }
            if (findings.get(i).severity().compareTo(worst[root]) < 0) {
                worst[root] = findings.get(i).severity();
            }
        }
        List<Finding> out = new ArrayList<>(n);
        IntStream.range(0, n).filter(i -> parent[i] < 0).boxed()
                .sorted(Comparator.<Integer, Severity>comparing(i -> worst[i]))
                .forEach(root -> add(findings, parent, root, out));
        return List.copyOf(out);
    }

    private static void add(List<Finding> findings, int[] parent, int i, List<Finding> out) {
        Finding f = findings.get(i);
        out.add(parent[i] < 0 ? f : f.withExplainedBy(findings.get(parent[i])));
        for (int child = 0; child < parent.length; child++) {
            if (parent[child] == i) {
                add(findings, parent, child, out);
            }
        }
    }

    /** The index of the finding that explains finding {@code i}, or -1. */
    private static int parentOf(DiagnosticSnapshot s, Thresholds t, List<Finding> findings, int i) {
        Finding effect = findings.get(i);
        return switch (effect.ruleId()) {
            case "under-replicated-partitions" -> first(findings, effect,
                    "offline-partitions", (cause, e) -> sameLostBrokers(s, cause, e));
            case "stuck-consumer" -> first(findings, effect, "rebalancing", CauseRanking::sameGroup);
            case "consumer-lag-growing" -> {
                int p = first(findings, effect, "lag-without-members", CauseRanking::sameGroup);
                p = p >= 0 ? p : first(findings, effect, "rebalancing", CauseRanking::sameGroup);
                p = p >= 0 ? p : first(findings, effect, "stuck-consumer",
                        (cause, e) -> sameGroup(cause, e) && lagNeeds(s, t, group(e), cause));
                yield p >= 0 ? p : first(findings, effect, "partition-skew",
                        (cause, e) -> lagNeeds(s, t, group(e), cause));
            }
            case "dlq-inflow" -> effect.severity() == Severity.INFO ? -1
                    : first(findings, effect, "stuck-consumer", CauseRanking::stalledOnOrigin);
            default -> -1;
        };
    }

    private static int first(List<Finding> findings, Finding effect, String causeRule,
            BiPredicate<Finding, Finding> explains) {
        for (int i = 0; i < findings.size(); i++) {
            if (findings.get(i).ruleId().equals(causeRule) && explains.test(findings.get(i), effect)) {
                return i;
            }
        }
        return -1;
    }

    private static String group(Finding f) {
        return f.evidence().get(0).group();
    }

    private static boolean sameGroup(Finding cause, Finding effect) {
        return group(cause).equals(group(effect));
    }

    /**
     * Whether the group's lag needs the partitions of {@code cause}: without them the lag rule would not fire. False if
     * the group reads none of them.
     */
    private static boolean lagNeeds(DiagnosticSnapshot s, Thresholds t, String groupId, Finding cause) {
        Set<String> blamed = cause.evidence().stream().map(e -> e.topic() + "/" + e.partition())
                .collect(Collectors.toSet());
        for (GroupPart g : s.groups()) {
            if (g.id().equals(groupId)) {
                var rest = g.partitions().stream()
                        .filter(p -> !blamed.contains(p.topic() + "/" + p.partition())).toList();
                if (rest.size() == g.partitions().size()) {
                    return false;
                }
                var without = new GroupPart(g.id(), g.state1(), g.state2(), g.members(), rest);
                return Rules.lagGrowing(new DiagnosticSnapshot(s.clusterId(), s.firstAt(), s.secondAt(),
                        s.windowMillis(), s.cluster(), s.topics(), List.of(without), s.limits()), t).isEmpty();
            }
        }
        return false;
    }

    /** Whether the queue is named after a topic on which the stalled group is stuck. */
    private static boolean stalledOnOrigin(Finding stuck, Finding dlq) {
        String origin = DlqRules.origin(dlq.evidence().get(0).topic()).orElse(null);
        return stuck.evidence().stream().map(Evidence::topic).anyMatch(topic -> topic.equals(origin));
    }

    /**
     * Whether every replica missing from the topic's ISRs sits on a broker that holds an offline partition of the
     * cause's topic and leads no partition anywhere (a broker that leads one is up).
     */
    private static boolean sameLostBrokers(DiagnosticSnapshot s, Finding offline, Finding underReplicated) {
        Set<Integer> lost = partitions(s, offline).filter(Rules::offline)
                .flatMap(p -> p.replicas().stream()).collect(Collectors.toSet());
        s.topics().stream().flatMap(x -> x.partitions().stream()).filter(p -> !Rules.offline(p))
                .forEach(p -> lost.remove(p.leader()));
        return partitions(s, underReplicated).filter(p -> !Rules.offline(p))
                .flatMap(p -> missing(p).stream()).allMatch(lost::contains);
    }

    private static Stream<PartitionPart> partitions(DiagnosticSnapshot s, Finding topicFinding) {
        String name = topicFinding.evidence().get(0).topic();
        return s.topics().stream().filter(x -> x.name().equals(name)).flatMap(x -> x.partitions().stream());
    }

    private static List<Integer> missing(PartitionPart p) {
        return p.replicas().stream().filter(r -> !p.isr().contains(r)).toList();
    }
}
