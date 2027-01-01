package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics.Operation;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics.Outcome;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class StreamcoreMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final StreamcoreMetrics metrics = new StreamcoreMetrics(registry);

    private Set<String> tags(String name) {
        return registry.getMeters().stream().map(Meter::getId).filter(id -> id.getName().equals(name))
                .map(id -> id.getTags().stream().map(t -> t.getKey() + "=" + t.getValue()).collect(Collectors.joining(",")))
                .collect(Collectors.toSet());
    }

    @Test
    void everyCounterHasOneTagWithAFixedSetOfValues() {
        assertThat(tags("streamcore.offset.resets")).containsExactlyInAnyOrder("state=pending", "state=approved",
                "state=applied", "state=failed", "state=rejected", "state=cancelled", "state=expired");
        assertThat(tags("streamcore.replay.jobs")).containsExactlyInAnyOrder("state=planned", "state=approved",
                "state=running", "state=succeeded", "state=failed", "state=cancelled", "state=rejected", "state=expired");
        assertThat(tags("streamcore.lab.runs"))
                .containsExactlyInAnyOrder("result=passed", "result=failed", "result=error");
        assertThat(tags("streamcore.diagnostics.reports")).containsExactlyInAnyOrder("status=DONE", "status=FAILED");
        assertThat(tags("streamcore.diagnostics.model.calls"))
                .containsExactlyInAnyOrder("status=OK", "status=REFUSED", "status=FAILED", "status=SKIPPED",
                        "status=SKIPPED_BUDGET");
        assertThat(tags("streamcore.diagnostics.model.runs")).containsExactlyInAnyOrder("outcome=ok",
                "outcome=refusal", "outcome=schema_failed", "outcome=max_tokens", "outcome=timeout", "outcome=error",
                "outcome=skipped_budget");
        assertThat(tags("streamcore.audit.verify")).containsExactlyInAnyOrder("result=ok", "result=broken");
    }

    @Test
    void aValueOutsideItsSetIsNotRecorded() {
        int before = registry.getMeters().size();
        metrics.replayJob("orders-topic");
        metrics.labRun("cancelled");
        metrics.diagnosticReports("RUNNING", 1);
        assertThat(registry.getMeters()).hasSize(before);
    }

    @Test
    void theKafkaTimerIsTaggedByOperationAndOutcome() {
        for (Operation o : Operation.values()) {
            metrics.kafkaAdmin(o, Outcome.SUCCESS, 1);
        }
        metrics.kafkaAdmin(Operation.SCAN, Outcome.TIMEOUT, 1);
        assertThat(registry.find("streamcore.kafka.admin").meters()).allSatisfy(m -> assertThat(m.getId().getTags())
                .extracting(Tag::getKey).containsExactlyInAnyOrder("operation", "outcome"));
        assertThat(registry.find("streamcore.kafka.admin").meters().stream()
                .map(m -> m.getId().getTag("operation")).distinct())
                .containsExactlyInAnyOrderElementsOf(List.of("open", "describe_cluster", "list_topics", "describe_topics",
                        "topic_configs", "list_groups", "describe_groups", "committed_offsets", "end_offsets",
                        "offsets_for_time", "scan", "alter_group_offsets"));
        assertThat(registry.timer("streamcore.kafka.admin", "operation", "scan", "outcome", "timeout").count()).isOne();
    }

    @Test
    void countersAddUp() {
        metrics.auditVerified(false);
        metrics.modelCall(ModelResult.Status.REFUSED);
        metrics.diagnosticReports("FAILED", 3);
        assertThat(registry.counter("streamcore.audit.verify", "result", "broken").count()).isOne();
        assertThat(registry.counter("streamcore.diagnostics.model.calls", "status", "REFUSED").count()).isOne();
        assertThat(registry.counter("streamcore.diagnostics.reports", "status", "FAILED").count()).isEqualTo(3);
    }
}
