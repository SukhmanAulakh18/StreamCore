package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import java.util.List;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class RulesPropertyTest {

    /**
     * No growth, full ISR, leaders present, zero lag, stable owned groups, an empty DLQ and evenly filled partitions
     * (uneven retained offsets are skew even without growth, and a DLQ that holds messages is an INFO finding).
     */
    @Property
    void aQuietClusterHasNoFindings(@ForAll("quiet") DiagnosticSnapshot s) {
        assertThat(Rules.evaluate(s, Thresholds.DEFAULTS)).isEmpty();
    }

    @Property
    void theSameSnapshotGivesTheSameFindings(@ForAll("anything") DiagnosticSnapshot s) {
        List<Finding> once = Rules.evaluate(s, Thresholds.DEFAULTS);
        assertThat(Rules.evaluate(s, Thresholds.DEFAULTS)).isEqualTo(once);
    }

    @Provide
    Arbitrary<DiagnosticSnapshot> quiet() {
        return Combinators.combine(Arbitraries.integers().between(1, 8), Arbitraries.longs().between(0, 1_000_000),
                Arbitraries.integers().between(0, 3)).as((partitions, end, members) -> {
                    TopicPart orders = Snapshots.topic("orders", IntStream.range(0, partitions)
                            .mapToObj(i -> Snapshots.partition(i, end, end)).toArray(PartitionPart[]::new));
                    GroupPart group = Snapshots.group("g", members == 0 ? "EMPTY" : "STABLE", members,
                            IntStream.range(0, partitions)
                                    .mapToObj(i -> Snapshots.offsets(i, end, end, end, end, members == 0 ? null : "m"))
                                    .toArray(GroupPartition[]::new));
                    return Snapshots.of(List.of(orders, Snapshots.dlq("orders.dlq", Snapshots.partition(0, 0, 0))),
                            List.of(group));
                });
    }

    @Provide
    Arbitrary<DiagnosticSnapshot> anything() {
        Arbitrary<Long> offset = Arbitraries.longs().between(0, 5000);
        Arbitrary<PartitionPart> partition = Combinators.combine(Arbitraries.integers().between(0, 5),
                Arbitraries.integers().between(1, 3).injectNull(0.2), Arbitraries.integers().between(1, 3), offset, offset)
                .as((id, leader, isr, a, b) -> new PartitionPart(id, leader, List.of(1, 2, 3),
                        List.of(1, 2, 3).subList(0, isr), 0, a, b));
        Arbitrary<TopicPart> topic = Combinators.combine(Arbitraries.of("a", "b.dlq"), Arbitraries.of(true, false),
                partition.list().ofMaxSize(4)).as((name, dlq, ps) -> new TopicPart(name, false, dlq, ps));
        Arbitrary<GroupPartition> offsets = Combinators.combine(Arbitraries.integers().between(0, 5), offset, offset,
                offset, offset, Arbitraries.of("m").injectNull(0.3))
                .as((p, c1, c2, e1, e2, owner) -> new GroupPartition("a", p, c1, c2, e1, e2, owner));
        Arbitrary<String> state = Arbitraries.of("STABLE", "EMPTY", "PREPARING_REBALANCE");
        Arbitrary<GroupPart> group = Combinators.combine(Arbitraries.of("g", "h"), state, state,
                Arbitraries.integers().between(0, 2), offsets.list().ofMaxSize(4)).as(GroupPart::new);
        return Combinators.combine(topic.list().ofMaxSize(3), group.list().ofMaxSize(3)).as(Snapshots::of);
    }
}
