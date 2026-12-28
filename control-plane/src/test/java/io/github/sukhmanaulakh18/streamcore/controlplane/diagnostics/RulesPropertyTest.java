package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.testing.Seeds;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class RulesPropertyTest {

    /**
     * No growth, full ISR, leaders present, zero lag, stable owned groups, an empty DLQ and evenly filled partitions
     * (uneven retained offsets are skew even without growth, and a DLQ that holds messages is an INFO finding).
     */
    @Test
    void aQuietClusterHasNoFindings() {
        Seeds.check(401, 1000, r -> assertNoFindings(
                quiet(Seeds.intIn(r, 1, 8), Seeds.longIn(r, 0, 1_000_000), Seeds.intIn(r, 0, 3))));
        for (int partitions : new int[] {1, 8}) {
            for (long end : new long[] {0, 1, 1_000_000}) {
                for (int members : new int[] {0, 1, 3}) assertNoFindings(quiet(partitions, end, members));
            }
        }
    }

    @Test
    void theSameSnapshotGivesTheSameFindings() {
        Seeds.check(402, 1000, r -> assertSameFindings(anything(r)));
        assertSameFindings(Snapshots.of(List.of(), List.of()));
    }

    /** A cause always comes before what it explains, so the links can never form a cycle. */
    @Test
    void everyExplanationPointsAtAnEarlierFinding() {
        int[] links = {0};
        Seeds.check(403, 1000, r -> {
            List<Finding> findings = Rules.evaluate(anything(r), Thresholds.DEFAULTS);
            for (int i = 0; i < findings.size(); i++) {
                Finding.ExplainedBy by = findings.get(i).explainedBy();
                if (by != null) {
                    links[0]++;
                    assertThat(findings.subList(0, i)).anySatisfy(f -> {
                        assertThat(f.ruleId()).isEqualTo(by.ruleId());
                        assertThat(f.title()).isEqualTo(by.title());
                    });
                }
            }
        });
        assertThat(links[0]).as("the generator reaches the ranking").isPositive();
    }

    private static void assertNoFindings(DiagnosticSnapshot s) {
        assertThat(Rules.evaluate(s, Thresholds.DEFAULTS)).isEmpty();
    }

    private static void assertSameFindings(DiagnosticSnapshot s) {
        List<Finding> once = Rules.evaluate(s, Thresholds.DEFAULTS);
        assertThat(Rules.evaluate(s, Thresholds.DEFAULTS)).isEqualTo(once);
    }

    private static DiagnosticSnapshot quiet(int partitions, long end, int members) {
        TopicPart orders = Snapshots.topic("orders", IntStream.range(0, partitions)
                .mapToObj(i -> Snapshots.partition(i, end, end)).toArray(PartitionPart[]::new));
        GroupPart group = Snapshots.group("g", members == 0 ? "EMPTY" : "STABLE", members,
                IntStream.range(0, partitions)
                        .mapToObj(i -> Snapshots.offsets(i, end, end, end, end, members == 0 ? null : "m"))
                        .toArray(GroupPartition[]::new));
        return Snapshots.of(List.of(orders, Snapshots.dlq("orders.dlq", Snapshots.partition(0, 0, 0))),
                List.of(group));
    }

    private static DiagnosticSnapshot anything(Random r) {
        List<TopicPart> topics = list(r, 3, () -> new TopicPart(Seeds.pick(r, List.of("a", "b.dlq")), false,
                r.nextBoolean(), list(r, 4, () -> partition(r))));
        List<String> states = List.of("STABLE", "EMPTY", "PREPARING_REBALANCE");
        List<GroupPart> groups = list(r, 3, () -> new GroupPart(Seeds.pick(r, List.of("g", "h")), Seeds.pick(r, states),
                Seeds.pick(r, states), Seeds.intIn(r, 0, 2), list(r, 4, () -> offsets(r))));
        return Snapshots.of(topics, groups);
    }

    private static PartitionPart partition(Random r) {
        int id = Seeds.intIn(r, 0, 5);
        Integer leader = r.nextInt(5) == 0 ? null : Seeds.intIn(r, 1, 3);
        int isr = Seeds.intIn(r, 1, 3);
        return new PartitionPart(id, leader, List.of(1, 2, 3), List.of(1, 2, 3).subList(0, isr), 0, offset(r), offset(r));
    }

    private static GroupPartition offsets(Random r) {
        return new GroupPartition("a", Seeds.intIn(r, 0, 5), offset(r), offset(r), offset(r), offset(r),
                r.nextInt(10) < 3 ? null : "m");
    }

    private static long offset(Random r) {
        return Seeds.longIn(r, 0, 5000);
    }

    private static <T> List<T> list(Random r, int maxSize, Supplier<T> element) {
        return Stream.generate(element).limit(Seeds.intIn(r, 0, maxSize)).toList();
    }
}
