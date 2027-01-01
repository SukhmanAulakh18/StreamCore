package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes finished diagnostic reports that are past retention. Safe on every instance at once: a report another instance
 * holds is skipped, and deleting is idempotent. A report a replay was planned from is kept, so the replay's link to it
 * keeps working.
 */
@Component
public class DiagnosticsRetention {

    private static final Logger log = LoggerFactory.getLogger(DiagnosticsRetention.class);

    private final JdbcClient jdbc;
    private final WorkspaceTx tx;
    private final WorkspaceRepository workspaces;
    private final StreamcoreProperties properties;
    private final StreamcoreMetrics metrics;
    private final Clock clock;

    public DiagnosticsRetention(JdbcClient jdbc, WorkspaceTx tx, WorkspaceRepository workspaces,
            StreamcoreProperties properties, StreamcoreMetrics metrics, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.workspaces = workspaces;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1H")
    public void scheduled() {
        try {
            purge();
        } catch (RuntimeException e) {
            log.warn("Could not delete old diagnostic reports: {}", e.getClass().getSimpleName());
        }
    }

    /** One pass over every workspace; returns how many reports were deleted. */
    public int purge() {
        Instant cutoff = clock.instant().minus(properties.diagnostics().retention());
        int total = 0;
        for (UUID ws : tx.inTransaction(workspaces::allIds)) {
            int deleted = tx.inWorkspace(ws, () -> purge(ws, cutoff));
            metrics.diagnosticReportsDeleted(deleted);
            total += deleted;
        }
        if (total > 0) {
            log.info("Deleted {} diagnostic reports past retention", total);
        }
        return total;
    }

    private int purge(UUID ws, Instant cutoff) {
        // Lock first, then look for replays in a second statement: planning from a report updates that report, so it
        // waits for this transaction, and one that committed before the lock is visible to the delete.
        List<UUID> old = jdbc.sql("""
                        select id from diagnostic_reports
                        where workspace_id = :ws and status <> 'RUNNING' and id in (
                            select id from (
                                select id, started_at,
                                       row_number() over (partition by cluster_id order by started_at desc, id desc) as n
                                from diagnostic_reports where workspace_id = :ws) ranked
                            where n > :keep or started_at < :cutoff)
                        for update skip locked
                        """)
                .param("ws", ws).param("keep", properties.diagnostics().reportsPerCluster())
                .param("cutoff", Timestamp.from(cutoff))
                .query((rs, i) -> rs.getObject("id", UUID.class)).list();
        if (old.isEmpty()) {
            return 0;
        }
        return jdbc.sql("delete from diagnostic_reports d where d.workspace_id = :ws and d.id in (:ids)"
                        + " and not exists (select 1 from replay_jobs j where j.proposal_report_id = d.id)"
                        + " and not exists (select 1 from offset_resets o where o.proposal_report_id = d.id)")
                .param("ws", ws).param("ids", old).update();
    }
}
