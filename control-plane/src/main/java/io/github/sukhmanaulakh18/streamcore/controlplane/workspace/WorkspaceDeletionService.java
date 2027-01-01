package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Deletes a workspace and everything in it in one transaction, keeping its audit chain (ADR-0033). Kafka is not
 * touched.
 */
@Service
public class WorkspaceDeletionService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceDeletionService.class);

    private final WorkspaceTx tx;
    private final JdbcClient jdbc;
    private final AuditLog audit;

    public WorkspaceDeletionService(WorkspaceTx tx, JdbcClient jdbc, AuditLog audit) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    private record Head(long entries, byte[] hash) {}

    public void delete(WorkspaceContext ctx, String confirmName) {
        UUID ws = ctx.id();
        tx.inWorkspace(ws, () -> {
            // One deletion at a time, so two of them cannot each leave the other's workspace as the last one.
            jdbc.sql("select pg_advisory_xact_lock(hashtextextended('workspace-delete', 0))")
                    .query((rs, i) -> 1).single();
            // Locked first: nothing that references the workspace can be inserted until this commits.
            String name = jdbc.sql("select name from workspaces where id = :ws for update").param("ws", ws)
                    .query(String.class).optional().orElseThrow(() -> ApiException.notFound("Workspace"));
            if (!name.equals(confirmName)) {
                throw ApiException.validation("confirmName", "Type the workspace's name exactly to delete it.");
            }
            boolean another = jdbc.sql(
                            "select exists (select 1 from memberships where role = 'owner' and workspace_id <> :ws)")
                    .param("ws", ws).query(Boolean.class).single();
            if (!another) {
                throw ApiException.conflict("This is the installation's last workspace, so it cannot be deleted."
                        + " Create another one first.");
            }
            // Locked, so a worker cannot start a job between this check and the delete.
            List<String> replays = jdbc.sql("select status from replay_jobs where workspace_id = :ws for update")
                    .param("ws", ws).query(String.class).list();
            if (replays.contains("running")) {
                throw ApiException.conflict("A replay is running. Cancel it or wait for it to finish.");
            }
            if (jdbc.sql("select status from offset_resets where workspace_id = :ws for update")
                    .param("ws", ws).query(String.class).list().contains("approved")) {
                throw ApiException.conflict("An offset reset is being applied. Try again in a moment.");
            }
            List<String> runs = jdbc.sql("select status from lab_runs where workspace_id = :ws for update")
                    .param("ws", ws).query(String.class).list();
            if (runs.contains("running")) {
                throw ApiException.conflict("A lab run is running. Cancel it or wait for it to finish.");
            }

            audit.append(ws, "workspace.deleted", ctx.slug(), Map.of("name", name));
            Head head = jdbc.sql("""
                    select count(*) over () as entries, hash from audit_events
                    where chain = :chain order by id desc limit 1
                    """)
                    .param("chain", "ws:" + ws)
                    .query((rs, i) -> new Head(rs.getLong("entries"), rs.getBytes("hash"))).single();
            // Clusters do not cascade from the workspace; their settings and reports cascade from them.
            jdbc.sql("delete from clusters where workspace_id = :ws").param("ws", ws).update();
            // Everything else cascades: memberships, invites, keys, tokens, replays, lab runs, webhooks and SCIM.
            jdbc.sql("delete from workspaces where id = :ws").param("ws", ws).update();

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("workspaceId", ws.toString());
            details.put("name", name);
            details.put("auditEntries", head.entries());
            details.put("auditHead", HexFormat.of().formatHex(head.hash()));
            audit.append(null, "workspace.deleted", ctx.slug(), details);
        });
        log.info("Deleted workspace {}", ws);
    }
}
