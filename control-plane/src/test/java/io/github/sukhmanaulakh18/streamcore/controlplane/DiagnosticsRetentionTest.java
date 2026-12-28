package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticsRetention;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"streamcore.diagnostics.retention=10d", "streamcore.diagnostics.reports-per-cluster=3"})
@DirtiesContext
class DiagnosticsRetentionTest extends IntegrationTestBase {

    @Autowired
    private DiagnosticsRetention retention;

    @Autowired
    private MeterRegistry meters;

    private UUID report(UUID ws, UUID cluster, String status, int daysOld) {
        UUID id = UUID.randomUUID();
        Instant started = Instant.now().minus(Duration.ofDays(daysOld));
        ownerTx(ws, j -> j.sql("insert into diagnostic_reports (id, workspace_id, cluster_id, status, started_at,"
                        + " finished_at, started_by, findings, model)"
                        + " values (:id, :ws, :c, :s, :at, :done, 'test', '[]', '{}')")
                .param("id", id).param("ws", ws).param("c", cluster).param("s", status)
                .param("at", Timestamp.from(started))
                .param("done", "RUNNING".equals(status) ? null : Timestamp.from(started), java.sql.Types.TIMESTAMP)
                .update());
        return id;
    }

    private List<UUID> left(UUID ws) {
        return ownerTx(ws, j -> j.sql("select id from diagnostic_reports").query(UUID.class).list());
    }

    private double deleted() {
        var counter = meters.find(StreamcoreMetrics.REPORTS_DELETED).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void oldAndSurplusReportsAreDeletedButNeverARunningOne() {
        Tenant tenant = newTenant();
        UUID ws = workspaceId(tenant.slug());
        UUID aged = UUID.fromString(cluster(tenant, "aged"));
        UUID busy = UUID.fromString(cluster(tenant, "busy"));
        UUID fresh = report(ws, aged, "DONE", 9);
        report(ws, aged, "DONE", 11);
        report(ws, aged, "FAILED", 30);
        UUID running = report(ws, aged, "RUNNING", 40);
        UUID first = report(ws, busy, "DONE", 1);
        UUID second = report(ws, busy, "DONE", 2);
        UUID third = report(ws, busy, "DONE", 3);
        report(ws, busy, "DONE", 4);
        double before = deleted();

        retention.purge();

        assertThat(left(ws)).containsExactlyInAnyOrder(fresh, running, first, second, third);
        assertThat(deleted() - before).isEqualTo(3);
    }

    private String cluster(Tenant tenant, String name) {
        Response r = tenant.owner().post("/api/v1/workspaces/" + tenant.slug() + "/clusters",
                JSON.writeValueAsString(java.util.Map.of("name", name, "bootstrapServers", KAFKA.getBootstrapServers())));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }
}
