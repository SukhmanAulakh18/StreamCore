package io.github.sukhmanaulakh18.streamcore.controlplane.lab;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Run;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * All SQL for lab runs. {@code lab_runs} is under row-level security (ADR-0018): everything runs inside
 * {@code WorkspaceTx.inWorkspace}, except {@link #findStale}, which runs in the recovery scope (select only, V5).
 */
@Repository
public class LabRepository {
    /** A run as stored, with the columns the API does not show. */
    public record Stored(Run run, UUID workspaceId) {}

    /** A run a previous process left running. */
    public record Interrupted(UUID id, UUID workspaceId, UUID clusterId) {}

    /** Who runs a run and when it last said so; both null for runs written before V7. */
    public record Owner(String owner, Instant heartbeatAt) {}

    private static final String SELECT = """
            select r.id, r.workspace_id, r.experiment, r.cluster_id, r.request::text as request, r.status,
                   r.report::text as report, r.progress, r.error, r.started_at, r.finished_at,
                   u.id as u_id, u.email as u_email, u.display_name as u_name
            from lab_runs r join users u on u.id = r.requested_by
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final RowMapper<Stored> mapper = this::map;

    private final StreamcoreMetrics metrics;

    public LabRepository(JdbcClient jdbc, JsonMapper json, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.json = json;
    }

    private Stored map(ResultSet rs, int i) throws SQLException {
        Create request = json.readValue(rs.getString("request"), Create.class);
        String report = rs.getString("report");
        Timestamp finished = rs.getTimestamp("finished_at");
        Run run = new Run(rs.getObject("id", UUID.class), rs.getString("experiment"),
                rs.getObject("cluster_id", UUID.class), request.sampleBugs(), rs.getString("status"),
                new UserView(rs.getObject("u_id", UUID.class), rs.getString("u_email"), rs.getString("u_name")),
                rs.getTimestamp("started_at").toInstant(), finished == null ? null : finished.toInstant(),
                report == null ? null : json.readValue(report, new TypeReference<java.util.Map<String, Object>>() {}),
                rs.getString("progress"), rs.getString("error"));
        return new Stored(run, rs.getObject("workspace_id", UUID.class));
    }

    /** @throws org.springframework.dao.DuplicateKeyException when the workspace already has a running run */
    public void insert(UUID workspaceId, UUID id, String experiment, UUID clusterId, Create request, UUID requestedBy,
            Instant startedAt, String owner) {
        jdbc.sql("""
                insert into lab_runs (id, workspace_id, experiment, cluster_id, request, status, requested_by, started_at,
                                      owner, heartbeat_at)
                values (:id, :ws, :experiment, :cluster, cast(:request as jsonb), 'running', :by, :startedAt,
                        :owner, :startedAt)
                """)
                .param("owner", owner)
                .param("id", id).param("ws", workspaceId).param("experiment", experiment).param("cluster", clusterId)
                .param("request", json.writeValueAsString(request)).param("by", requestedBy)
                .param("startedAt", Timestamp.from(startedAt)).update();
    }

    public Optional<Stored> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " where r.workspace_id = :ws and r.id = :id")
                .param("ws", workspaceId).param("id", id).query(mapper).optional();
    }

    /** Newest first, with the keyset of the previous page's last row optional. */
    public List<Stored> page(UUID workspaceId, Instant afterStartedAt, UUID afterId, int limit) {
        return jdbc.sql(SELECT + """
                 where r.workspace_id = :ws
                   and (cast(:ts as timestamptz) is null or (r.started_at, r.id) < (cast(:ts as timestamptz), cast(:afterId as uuid)))
                 order by r.started_at desc, r.id desc limit :limit
                """)
                .param("ws", workspaceId)
                .param("ts", afterStartedAt == null ? null : Timestamp.from(afterStartedAt), java.sql.Types.TIMESTAMP)
                .param("afterId", afterId == null ? null : afterId.toString(), java.sql.Types.VARCHAR)
                .param("limit", limit).query(mapper).list();
    }

    public void progress(UUID workspaceId, UUID id, String progress) {
        jdbc.sql("update lab_runs set progress = :p where workspace_id = :ws and id = :id and status = 'running'")
                .param("p", progress).param("ws", workspaceId).param("id", id).update();
    }

    public void requestCancel(UUID workspaceId, UUID id) {
        jdbc.sql("update lab_runs set cancel_requested = true where workspace_id = :ws and id = :id and status = 'running'")
                .param("ws", workspaceId).param("id", id).update();
    }

    /** running to a final status; false when the run was no longer running. */
    public boolean finish(UUID workspaceId, UUID id, String status, String reportJson, String error, Instant at) {
        boolean changed = jdbc.sql("""
                update lab_runs set status = :status, report = cast(:report as jsonb), error = :error, finished_at = :at
                where workspace_id = :ws and id = :id and status = 'running'
                """)
                .param("status", status).param("report", reportJson, java.sql.Types.VARCHAR)
                .param("error", error, java.sql.Types.VARCHAR).param("at", Timestamp.from(at))
                .param("ws", workspaceId).param("id", id).update() == 1;
        if (changed) {
            metrics.labRun(status);
        }
        return changed;
    }

    /** Records that {@code owner} is alive; returns whether cancel was requested, empty if it no longer owns a running run. */
    public Optional<Boolean> heartbeat(UUID workspaceId, UUID id, String owner, Instant now) {
        return jdbc.sql("""
                update lab_runs set heartbeat_at = :now
                where workspace_id = :ws and id = :id and status = 'running' and owner = :owner
                returning cancel_requested
                """)
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).param("owner", owner)
                .query(Boolean.class).optional();
    }

    public Optional<Owner> owner(UUID workspaceId, UUID id) {
        return jdbc.sql("select owner, heartbeat_at from lab_runs where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", id)
                .query((rs, i) -> new Owner(rs.getString("owner"),
                        rs.getTimestamp("heartbeat_at") == null ? null : rs.getTimestamp("heartbeat_at").toInstant()))
                .optional();
    }

    /** A running run with the config it was asked for, to find the ones past their deadline. */
    public record RunningRun(UUID id, String experiment, Instant startedAt, java.util.Map<String, Object> config) {}

    public List<RunningRun> running(UUID workspaceId) {
        return jdbc.sql("select id, experiment, started_at, request::text as request from lab_runs"
                        + " where workspace_id = :ws and status = 'running'")
                .param("ws", workspaceId)
                .query((rs, i) -> {
                    Create request = json.readValue(rs.getString("request"), Create.class);
                    return new RunningRun(rs.getObject("id", UUID.class), rs.getString("experiment"),
                            rs.getTimestamp("started_at").toInstant(),
                            request.config() == null ? java.util.Map.of() : request.config());
                }).list();
    }

    /** Recovery scope only: clusters with a run whose owner is alive (heartbeat at or after {@code cutoff}). */
    public List<UUID> liveClusters(Instant cutoff) {
        return jdbc.sql("select distinct cluster_id from lab_runs where status = 'running' and heartbeat_at >= :cutoff")
                .param("cutoff", Timestamp.from(cutoff)).query((rs, i) -> rs.getObject(1, UUID.class)).list();
    }

    /** Recovery scope only: running runs whose owner is gone (no heartbeat since {@code cutoff}), in every workspace. */
    public List<Interrupted> findStale(Instant cutoff) {
        return jdbc.sql("""
                select id, workspace_id, cluster_id from lab_runs
                where status = 'running' and (heartbeat_at is null or heartbeat_at < :cutoff)
                """)
                .param("cutoff", Timestamp.from(cutoff))
                .query((rs, i) -> new Interrupted(rs.getObject("id", UUID.class),
                        rs.getObject("workspace_id", UUID.class), rs.getObject("cluster_id", UUID.class)))
                .list();
    }

    public Optional<UUID> keyCreator(UUID workspaceId, UUID keyId) {
        return jdbc.sql("select created_by from api_keys where workspace_id = :ws and id = :id")
                .param("ws", workspaceId).param("id", keyId).query((rs, i) -> rs.getObject(1, UUID.class)).optional();
    }
}
