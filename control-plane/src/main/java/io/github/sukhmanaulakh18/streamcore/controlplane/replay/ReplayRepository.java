package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Options;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Plan;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Source;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Target;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * All SQL for replay jobs. {@code replay_jobs} is under row-level security (ADR-0018): everything here runs inside
 * {@code WorkspaceTx.inWorkspace}, except the two worker queries, which run in a transaction that sets
 * {@code streamcore.replay_worker} (select only, see V4) and only name the jobs to look at.
 */
@Repository
public class ReplayRepository {

    /** A job as stored, with the columns the API does not show. */
    public record Stored(
            Job job, UUID workspaceId, UUID sourceClusterId, UUID targetClusterId, boolean cancelRequested,
            String leaseOwner, Instant leaseUntil, Boolean approvedTargetSandbox, String approvedTargetBootstrap) {}

    /** Where to look for work: a job and the workspace to open to claim it. */
    public record Candidate(UUID id, UUID workspaceId) {}

    private static final String SELECT = """
            select j.id, j.workspace_id, j.status, j.source::text as source, j.target::text as target,
                   j.source_cluster_name, j.target_cluster_name, j.options::text as options, j.plan::text as plan, j.source_cluster_id, j.target_cluster_id,
                   j.records_done, j.last_source_offset, j.cancel_requested, j.lease_owner, j.lease_until,
                   j.approved_target_sandbox, j.approved_target_bootstrap, j.created_at, j.updated_at, j.expires_at, j.error, j.proposal_report_id,
                   ru.id as req_id, ru.email as req_email, ru.display_name as req_name,
                   au.id as app_id, au.email as app_email, au.display_name as app_name
            from replay_jobs j
            join users ru on ru.id = j.requested_by
            left join users au on au.id = j.approved_by
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final StreamcoreMetrics metrics;
    private final RowMapper<Stored> mapper = this::map;

    public ReplayRepository(JdbcClient jdbc, JsonMapper json, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.json = json;
    }

    private Stored map(ResultSet rs, int i) throws SQLException {
        UserView approver = rs.getObject("app_id", UUID.class) == null ? null
                : new UserView(rs.getObject("app_id", UUID.class), rs.getString("app_email"), rs.getString("app_name"));
        Job job = new Job(
                rs.getObject("id", UUID.class), rs.getString("status"),
                json.readValue(rs.getString("source"), Source.class).named(rs.getString("source_cluster_name")),
                json.readValue(rs.getString("target"), Target.class).named(rs.getString("target_cluster_name")),
                json.readValue(rs.getString("options"), Options.class), json.readValue(rs.getString("plan"), Plan.class),
                rs.getLong("records_done"), rs.getObject("last_source_offset", Long.class),
                new UserView(rs.getObject("req_id", UUID.class), rs.getString("req_email"), rs.getString("req_name")),
                approver, instant(rs, "created_at"), instant(rs, "updated_at"), instant(rs, "expires_at"),
                rs.getString("error"), rs.getObject("proposal_report_id", UUID.class) != null,
                rs.getObject("proposal_report_id", UUID.class));
        return new Stored(job, rs.getObject("workspace_id", UUID.class), rs.getObject("source_cluster_id", UUID.class),
                rs.getObject("target_cluster_id", UUID.class), rs.getBoolean("cancel_requested"),
                rs.getString("lease_owner"), instant(rs, "lease_until"),
                rs.getObject("approved_target_sandbox", Boolean.class), rs.getString("approved_target_bootstrap"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    // ---- API side ---------------------------------------------------------------------------------------------

    public void insert(UUID workspaceId, String key, Job job, UUID requestedBy) {
        jdbc.sql("""
                insert into replay_jobs (id, workspace_id, idempotency_key, status, source, target, options, plan,
                    source_cluster_id, target_cluster_id, records_done, requested_by, created_at, updated_at, expires_at,
                    proposal_report_id)
                values (:id, :ws, :key, :status, cast(:source as jsonb), cast(:target as jsonb), cast(:options as jsonb),
                    cast(:plan as jsonb), :sourceCluster, :targetCluster, 0, :requestedBy, :createdAt, :createdAt,
                    :expiresAt, :proposalReport)
                """)
                .param("id", job.id()).param("ws", workspaceId).param("key", key).param("status", job.status())
                .param("source", json.writeValueAsString(job.source()))
                .param("target", json.writeValueAsString(job.target()))
                .param("options", json.writeValueAsString(job.options()))
                .param("plan", json.writeValueAsString(job.plan()))
                .param("sourceCluster", job.source().clusterId()).param("targetCluster", job.target().clusterId())
                .param("requestedBy", requestedBy)
                .param("proposalReport", job.proposalReportId(), java.sql.Types.OTHER)
                .param("createdAt", Timestamp.from(job.createdAt())).param("expiresAt", Timestamp.from(job.expiresAt()))
                .update();
        metrics.replayJob(job.status());
    }

    public Optional<Stored> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " where j.workspace_id = :ws and j.id = :id")
                .param("ws", workspaceId).param("id", id).query(mapper).optional();
    }

    public Optional<Stored> findByKey(UUID workspaceId, String key) {
        return jdbc.sql(SELECT + " where j.workspace_id = :ws and j.idempotency_key = :key")
                .param("ws", workspaceId).param("key", key).query(mapper).optional();
    }

    /** Newest first; {@code status} and the keyset of the previous page's last row are optional. */
    public List<Stored> page(UUID workspaceId, String status, Instant afterCreatedAt, UUID afterId, int limit) {
        return jdbc.sql(SELECT + """
                 where j.workspace_id = :ws
                   and (cast(:status as text) is null or j.status = :status)
                   and (cast(:ts as timestamptz) is null or (j.created_at, j.id) < (cast(:ts as timestamptz), cast(:afterId as uuid)))
                 order by j.created_at desc, j.id desc limit :limit
                """)
                .param("ws", workspaceId).param("status", status, java.sql.Types.VARCHAR)
                .param("ts", afterCreatedAt == null ? null : Timestamp.from(afterCreatedAt), java.sql.Types.TIMESTAMP)
                .param("afterId", afterId == null ? null : afterId.toString(), java.sql.Types.VARCHAR).param("limit", limit)
                .query(mapper).list();
    }

    /** planned to approved; false when the job is no longer planned or has expired. */
    public boolean approve(UUID workspaceId, UUID id, UUID approvedBy, Instant now, boolean targetSandbox,
            String targetBootstrap) {
        return counted(jdbc.sql("""
                update replay_jobs set status = 'approved', approved_by = :by, updated_at = :now,
                    approved_target_sandbox = :sandbox, approved_target_bootstrap = :bootstrap
                where workspace_id = :ws and id = :id and status = 'planned' and expires_at > :now
                """)
                .param("by", approvedBy).param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id)
                .param("sandbox", targetSandbox).param("bootstrap", targetBootstrap)
                .update() > 0, "approved");
    }

    public boolean reject(UUID workspaceId, UUID id, Instant now) {
        return counted(jdbc.sql("""
                update replay_jobs set status = 'rejected', updated_at = :now
                where workspace_id = :ws and id = :id and status = 'planned' and expires_at > :now
                """)
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0, "rejected");
    }

    /** planned and past its deadline to expired. */
    public boolean expire(UUID workspaceId, UUID id, Instant now) {
        return counted(jdbc.sql("""
                update replay_jobs set status = 'expired', updated_at = :now
                where workspace_id = :ws and id = :id and status = 'planned' and expires_at <= :now
                """)
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0, "expired");
    }

    /** A replay that has not finished and may still write. */
    public record OpenJob(UUID id, String status) {}

    /** The planned, approved and running replays that read or write the cluster, row-locked. */
    public List<OpenJob> lockOpen(UUID workspaceId, UUID clusterId) {
        return jdbc.sql("""
                select id, status from replay_jobs
                where workspace_id = :ws and (source_cluster_id = :cluster or target_cluster_id = :cluster)
                  and status in ('planned', 'approved', 'running')
                order by id for update""")
                .param("ws", workspaceId).param("cluster", clusterId)
                .query((rs, i) -> new OpenJob(rs.getObject("id", UUID.class), rs.getString("status"))).list();
    }

    public void rememberClusterName(UUID workspaceId, UUID clusterId, String name) {
        jdbc.sql("""
                update replay_jobs
                set source_cluster_name = case when source_cluster_id = :cluster then :name else source_cluster_name end,
                    target_cluster_name = case when target_cluster_id = :cluster then :name else target_cluster_name end
                where workspace_id = :ws and (source_cluster_id = :cluster or target_cluster_id = :cluster)""")
                .param("ws", workspaceId).param("cluster", clusterId).param("name", name).update();
    }

    public void cancelForDeletedCluster(UUID workspaceId, UUID id, String reason, Instant now) {
        counted(jdbc.sql("""
                update replay_jobs set status = 'cancelled', error = :reason, updated_at = :now
                where workspace_id = :ws and id = :id and status in ('planned', 'approved')""")
                .param("reason", reason).param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id)
                .update() > 0, "cancelled");
    }

    /** False when either cluster is gone; holds both against deletion until the transaction ends. */
    public boolean holdClusters(UUID workspaceId, UUID source, UUID target) {
        return jdbc.sql("select id from clusters where workspace_id = :ws and id in (:source, :target) for share")
                .param("ws", workspaceId).param("source", source).param("target", target)
                .query(UUID.class).list().size() == (source.equals(target) ? 1 : 2);
    }

    /** approved (not yet picked up) to cancelled. */
    public boolean cancelApproved(UUID workspaceId, UUID id, Instant now) {
        return counted(jdbc.sql("""
                update replay_jobs set status = 'cancelled', updated_at = :now
                where workspace_id = :ws and id = :id and status = 'approved'
                """)
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0, "cancelled");
    }

    /** Asks the worker that runs the job to stop at its next record. */
    public boolean requestCancel(UUID workspaceId, UUID id, Instant now) {
        return jdbc.sql("""
                update replay_jobs set cancel_requested = true, updated_at = :now
                where workspace_id = :ws and id = :id and status = 'running'
                """)
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0;
    }

    private boolean counted(boolean changed, String state) {
        if (changed) {
            metrics.replayJob(state);
        }
        return changed;
    }

    // ---- worker side ------------------------------------------------------------------------------------------

    /** Runs in a transaction with {@code streamcore.replay_worker = 'on'} (no workspace set). Resumes come first. */
    public List<Candidate> claimable(int limit) {
        return jdbc.sql("""
                select id, workspace_id from replay_jobs
                where status in ('approved', 'running') and (lease_until is null or lease_until < now())
                order by (status = 'running') desc, created_at, id limit :limit
                """)
                .param("limit", limit).query((rs, i) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .list();
    }

    /** Runs in a transaction with {@code streamcore.replay_worker = 'on'}. */
    public List<Candidate> expirable(Instant now, int limit) {
        return jdbc.sql("""
                select id, workspace_id from replay_jobs where status = 'planned' and expires_at <= :now
                order by expires_at limit :limit
                """)
                .param("now", Timestamp.from(now)).param("limit", limit)
                .query((rs, i) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list();
    }

    /** Serialises claims for one target cluster (transaction-scoped). */
    public void lockTarget(UUID targetClusterId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", "replay-target:" + targetClusterId)
                .query((rs, i) -> 1).single();
    }

    /**
     * The job when it can be claimed now: approved or running, no live lease, and no other job of the same target
     * cluster running with a live lease. Locks the row. Call {@link #lockTarget} first.
     */
    public Optional<Stored> lockClaimable(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + """
                 where j.workspace_id = :ws and j.id = :id and j.status in ('approved', 'running')
                   and (j.lease_until is null or j.lease_until < now())
                   and not exists (select 1 from replay_jobs o
                                   where o.workspace_id = j.workspace_id and o.target_cluster_id = j.target_cluster_id
                                     and o.id <> j.id and o.status = 'running' and o.lease_until >= now())
                 for update of j
                """)
                .param("ws", workspaceId).param("id", id).query(mapper).optional();
    }

    public void claim(UUID workspaceId, UUID id, String owner, double leaseSeconds) {
        jdbc.sql("""
                update replay_jobs set status = 'running', lease_owner = :owner,
                    lease_until = now() + make_interval(secs => cast(:lease as double precision)), updated_at = now()
                where workspace_id = :ws and id = :id
                """)
                .param("owner", owner).param("lease", leaseSeconds).param("ws", workspaceId).param("id", id).update();
    }

    /** Extends the lease when {@code renew}; always returns the cancel flag. Empty when this owner no longer holds the job. */
    public Optional<Boolean> heartbeat(UUID workspaceId, UUID id, String owner, double leaseSeconds, boolean renew) {
        return jdbc.sql("""
                update replay_jobs set lease_until = case when cast(:renew as boolean) then now() + make_interval(secs => cast(:lease as double precision))
                                                          else lease_until end
                where workspace_id = :ws and id = :id and lease_owner = :owner and status = 'running'
                returning cancel_requested
                """)
                .param("renew", renew).param("lease", leaseSeconds).param("ws", workspaceId).param("id", id)
                .param("owner", owner).query((rs, i) -> rs.getBoolean(1)).optional();
    }

    /** Saves progress and renews the lease; false when this owner no longer holds the job. */
    public boolean checkpoint(UUID workspaceId, UUID id, String owner, long recordsDone, Long lastSourceOffset,
            double leaseSeconds) {
        return jdbc.sql("""
                update replay_jobs set records_done = :done, last_source_offset = :last, updated_at = now(),
                    lease_until = now() + make_interval(secs => cast(:lease as double precision))
                where workspace_id = :ws and id = :id and lease_owner = :owner and status = 'running'
                """)
                .param("done", recordsDone).param("last", lastSourceOffset, java.sql.Types.BIGINT)
                .param("lease", leaseSeconds).param("ws", workspaceId).param("id", id).param("owner", owner).update() > 0;
    }

    /** running to a final status, releasing the lease; false when this owner no longer holds the job. */
    public boolean finish(UUID workspaceId, UUID id, String owner, String status, long recordsDone, Long lastSourceOffset,
            String error) {
        return counted(jdbc.sql("""
                update replay_jobs set status = :status, records_done = :done, last_source_offset = :last, error = :error,
                    lease_owner = null, lease_until = null, updated_at = now()
                where workspace_id = :ws and id = :id and lease_owner = :owner and status = 'running'
                """)
                .param("status", status).param("done", recordsDone).param("last", lastSourceOffset, java.sql.Types.BIGINT)
                .param("error", error, java.sql.Types.VARCHAR).param("ws", workspaceId).param("id", id)
                .param("owner", owner).update() > 0, status);
    }

    /** The user an API key's actions are attributed to: whoever created the key. */
    public Optional<UUID> keyCreator(UUID workspaceId, UUID keyId) {
        return jdbc.sql("select created_by from api_keys where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", keyId).query((rs, i) -> rs.getObject(1, UUID.class)).optional();
    }
}
