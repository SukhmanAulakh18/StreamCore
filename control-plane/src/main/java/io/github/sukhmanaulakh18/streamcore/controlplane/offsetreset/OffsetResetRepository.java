package io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.OffsetReset;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos.Target;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * All SQL for offset resets. {@code offset_resets} is under row-level security (ADR-0018): everything here runs inside
 * {@code WorkspaceTx.inWorkspace}, except {@link #overdue}, which runs with {@code streamcore.replay_worker} set
 * (select only, V24) and only names the requests to look at.
 */
@Repository
public class OffsetResetRepository {

    record Candidate(UUID id, UUID workspaceId) {}

    private static final String SELECT = """
            select r.id, r.status, r.cluster_id, r.cluster_name, r.group_id, r.topic, r.target::text as target, r.reason,
                   r.plan::text as plan, r.created_at, r.updated_at, r.expires_at, r.error, r.proposal_report_id,
                   ru.id as req_id, ru.email as req_email, ru.display_name as req_name,
                   au.id as app_id, au.email as app_email, au.display_name as app_name
            from offset_resets r
            join users ru on ru.id = r.requested_by
            left join users au on au.id = r.approved_by
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final StreamcoreMetrics metrics;

    public OffsetResetRepository(JdbcClient jdbc, JsonMapper json, StreamcoreMetrics metrics) {
        this.jdbc = jdbc;
        this.json = json;
        this.metrics = metrics;
    }

    private OffsetReset map(ResultSet rs, int i) throws SQLException {
        UUID approver = rs.getObject("app_id", UUID.class);
        UUID report = rs.getObject("proposal_report_id", UUID.class);
        return new OffsetReset(
                rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("cluster_id", UUID.class),
                rs.getString("cluster_name"), rs.getString("group_id"), rs.getString("topic"),
                json.readValue(rs.getString("target"), Target.class), rs.getString("reason"),
                json.readValue(rs.getString("plan"), Plan.class),
                new UserView(rs.getObject("req_id", UUID.class), rs.getString("req_email"), rs.getString("req_name")),
                approver == null ? null
                        : new UserView(approver, rs.getString("app_email"), rs.getString("app_name")),
                instant(rs, "created_at"), instant(rs, "updated_at"), instant(rs, "expires_at"), rs.getString("error"),
                report != null, report);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    void insert(UUID ws, String key, OffsetReset r, UUID requestedBy) {
        jdbc.sql("""
                insert into offset_resets (id, workspace_id, idempotency_key, status, cluster_id, group_id, topic,
                    target, reason, plan, requested_by, created_at, updated_at, expires_at, proposal_report_id)
                values (:id, :ws, :key, :status, :cluster, :group, :topic, cast(:target as jsonb), :reason,
                    cast(:plan as jsonb), :requestedBy, :createdAt, :createdAt, :expiresAt, :report)
                """)
                .param("id", r.id()).param("ws", ws).param("key", key).param("status", r.status())
                .param("cluster", r.clusterId()).param("group", r.group()).param("topic", r.topic())
                .param("target", json.writeValueAsString(r.target())).param("reason", r.reason())
                .param("plan", json.writeValueAsString(r.plan())).param("requestedBy", requestedBy)
                .param("createdAt", Timestamp.from(r.createdAt())).param("expiresAt", Timestamp.from(r.expiresAt()))
                .param("report", r.proposalReportId(), Types.OTHER)
                .update();
        metrics.offsetReset(r.status());
    }

    /** False when the cluster is gone; holds it against deletion until the transaction ends. */
    boolean holdCluster(UUID ws, UUID clusterId) {
        return jdbc.sql("select id from clusters where workspace_id = :ws and id = :id for share")
                .param("ws", ws).param("id", clusterId).query(UUID.class).optional().isPresent();
    }

    Optional<OffsetReset> find(UUID ws, UUID id) {
        return jdbc.sql(SELECT + " where r.workspace_id = :ws and r.id = :id")
                .param("ws", ws).param("id", id).query(this::map).optional();
    }

    Optional<OffsetReset> findByKey(UUID ws, String key) {
        return jdbc.sql(SELECT + " where r.workspace_id = :ws and r.idempotency_key = :key")
                .param("ws", ws).param("key", key).query(this::map).optional();
    }

    /** Newest first; {@code status} and the keyset of the previous page's last row are optional. */
    List<OffsetReset> page(UUID ws, String status, Instant afterCreatedAt, UUID afterId, int limit) {
        return jdbc.sql(SELECT + """
                 where r.workspace_id = :ws
                   and (cast(:status as text) is null or r.status = :status)
                   and (cast(:ts as timestamptz) is null or (r.created_at, r.id) < (cast(:ts as timestamptz), cast(:afterId as uuid)))
                 order by r.created_at desc, r.id desc limit :limit
                """)
                .param("ws", ws).param("status", status, Types.VARCHAR)
                .param("ts", afterCreatedAt == null ? null : Timestamp.from(afterCreatedAt), Types.TIMESTAMP)
                .param("afterId", afterId == null ? null : afterId.toString(), Types.VARCHAR).param("limit", limit)
                .query(this::map).list();
    }

    /** pending to approved; false when it is no longer pending or has expired. */
    boolean approve(UUID ws, UUID id, UUID approvedBy, Instant now) {
        return counted(jdbc.sql("""
                update offset_resets set status = 'approved', approved_by = :by, updated_at = :now
                where workspace_id = :ws and id = :id and status = 'pending' and expires_at > :now
                """)
                .param("by", approvedBy).param("now", Timestamp.from(now)).param("ws", ws).param("id", id)
                .update() > 0, OffsetResetDtos.Status.APPROVED);
    }

    /** approved to applied or failed. */
    boolean finish(UUID ws, UUID id, String status, String error, Instant now) {
        return counted(jdbc.sql("""
                update offset_resets set status = :status, error = :error, updated_at = :now
                where workspace_id = :ws and id = :id and status = 'approved'
                """)
                .param("status", status).param("error", error, Types.VARCHAR).param("now", Timestamp.from(now))
                .param("ws", ws).param("id", id).update() > 0, status);
    }

    /** pending (and not yet expired) to rejected or cancelled. */
    boolean close(UUID ws, UUID id, String status, Instant now) {
        return counted(jdbc.sql("""
                update offset_resets set status = :status, updated_at = :now
                where workspace_id = :ws and id = :id and status = 'pending' and expires_at > :now
                """)
                .param("status", status).param("now", Timestamp.from(now)).param("ws", ws).param("id", id)
                .update() > 0, status);
    }

    /** pending and past its deadline to expired. */
    boolean expire(UUID ws, UUID id, Instant now) {
        return counted(jdbc.sql("""
                update offset_resets set status = 'expired', updated_at = :now
                where workspace_id = :ws and id = :id and status = 'pending' and expires_at <= :now
                """)
                .param("now", Timestamp.from(now)).param("ws", ws).param("id", id).update() > 0,
                OffsetResetDtos.Status.EXPIRED);
    }

    /**
     * Pending requests past their deadline, and approved ones untouched since {@code stuckSince}: whatever was
     * applying them is gone. Runs with {@code streamcore.replay_worker = 'on'} (no workspace set).
     */
    List<Candidate> overdue(Instant now, Instant stuckSince, int limit) {
        return jdbc.sql("""
                select id, workspace_id from offset_resets
                where (status = 'pending' and expires_at <= :now) or (status = 'approved' and updated_at <= :stuck)
                order by updated_at limit :limit
                """)
                .param("now", Timestamp.from(now)).param("stuck", Timestamp.from(stuckSince)).param("limit", limit)
                .query((rs, i) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list();
    }

    record Open(UUID id, String status) {}

    /** The pending and approved resets on the cluster, row-locked. */
    List<Open> lockOpen(UUID ws, UUID clusterId) {
        return jdbc.sql("""
                select id, status from offset_resets
                where workspace_id = :ws and cluster_id = :cluster and status in ('pending', 'approved')
                order by id for update""")
                .param("ws", ws).param("cluster", clusterId)
                .query((rs, i) -> new Open(rs.getObject("id", UUID.class), rs.getString("status"))).list();
    }

    void rememberClusterName(UUID ws, UUID clusterId, String name) {
        jdbc.sql("update offset_resets set cluster_name = :name where workspace_id = :ws and cluster_id = :cluster")
                .param("ws", ws).param("cluster", clusterId).param("name", name).update();
    }

    void cancelForDeletedCluster(UUID ws, UUID id, String reason, Instant now) {
        counted(jdbc.sql("""
                update offset_resets set status = 'cancelled', error = :reason, updated_at = :now
                where workspace_id = :ws and id = :id and status = 'pending'""")
                .param("reason", reason).param("now", Timestamp.from(now)).param("ws", ws).param("id", id)
                .update() > 0, OffsetResetDtos.Status.CANCELLED);
    }

    private boolean counted(boolean changed, String state) {
        if (changed) {
            metrics.offsetReset(state);
        }
        return changed;
    }
}
