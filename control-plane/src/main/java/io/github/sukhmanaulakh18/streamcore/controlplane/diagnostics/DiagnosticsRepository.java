package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Call only inside {@code WorkspaceTx.inWorkspace}: {@code diagnostic_reports} is under RLS. */
@Repository
public class DiagnosticsRepository {

    private static final String COLUMNS =
            "id, workspace_id, cluster_id, status, started_at, finished_at, started_by, findings, model, error";

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final StreamcoreMetrics metrics;

    public DiagnosticsRepository(JdbcClient jdbc, JsonMapper json, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Serialises starts in one workspace (also across instances) until the transaction ends. */
    void lockWorkspace(UUID ws) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", "diagnostics:" + ws)
                .query((rs, i) -> 1).single();
    }

    /** Closes reports that are still running although they started before {@code before}: their process is gone. */
    void failStale(UUID ws, Instant before, Instant now, String error) {
        int closed = jdbc.sql("update diagnostic_reports set status = 'FAILED', finished_at = :now, error = :error"
                        + " where workspace_id = :ws and status = 'RUNNING' and started_at < :before")
                .param("ws", ws).param("before", Timestamp.from(before)).param("now", Timestamp.from(now))
                .param("error", error).update();
        metrics.diagnosticReports(DiagnosticReport.FAILED, closed);
    }

    long running(UUID ws) {
        return jdbc.sql("select count(*) from diagnostic_reports where workspace_id = :ws and status = 'RUNNING'")
                .param("ws", ws).query(Long.class).single();
    }

    /** Model tokens of the workspace's reports started at or after {@code since}, cached ones included. */
    long modelTokensSince(UUID ws, Instant since) {
        return jdbc.sql("select coalesce(sum(coalesce((model ->> 'inputTokens')::bigint, 0)"
                        + " + coalesce((model ->> 'outputTokens')::bigint, 0)"
                        + " + coalesce((model ->> 'cacheCreationInputTokens')::bigint, 0)"
                        + " + coalesce((model ->> 'cacheReadInputTokens')::bigint, 0)), 0)"
                        + " from diagnostic_reports where workspace_id = :ws and started_at >= :since")
                .param("ws", ws).param("since", Timestamp.from(since)).query(Long.class).single();
    }

    void insert(UUID ws, UUID id, UUID clusterId, String startedBy, Instant startedAt,
            DiagnosticReport.ModelSection model) {
        jdbc.sql("insert into diagnostic_reports (id, workspace_id, cluster_id, status, started_at, started_by,"
                        + " findings, model) values (:id, :ws, :cluster, 'RUNNING', :startedAt, :startedBy,"
                        + " cast('[]' as jsonb), cast(:model as jsonb))")
                .param("id", id).param("ws", ws).param("cluster", clusterId).param("startedAt", Timestamp.from(startedAt))
                .param("startedBy", startedBy)
                .param("model", json.writeValueAsString(model))
                .update();
    }

    /** False when the report is no longer running (or gone). */
    boolean finish(UUID ws, UUID id, String status, DiagnosticSnapshot snapshot, List<Finding> findings, String error,
            DiagnosticReport.ModelSection model, Instant now) {
        boolean changed = jdbc.sql("update diagnostic_reports set status = :status, finished_at = :now,"
                        + " snapshot = cast(:snapshot as jsonb), findings = cast(:findings as jsonb), error = :error,"
                        + " model = coalesce(cast(:model as jsonb), model)"
                        + " where workspace_id = :ws and id = :id and status = 'RUNNING'")
                .param("ws", ws).param("id", id).param("status", status).param("now", Timestamp.from(now))
                .param("snapshot", snapshot == null ? null : json.writeValueAsString(snapshot))
                .param("findings", json.writeValueAsString(findings))
                .param("error", error)
                .param("model", model == null ? null : json.writeValueAsString(model))
                .update() == 1;
        if (changed) {
            metrics.diagnosticReports(status, 1);
        }
        return changed;
    }

    Optional<DiagnosticReport> find(UUID ws, UUID clusterId, UUID id) {
        return jdbc.sql("select " + COLUMNS + ", snapshot from diagnostic_reports"
                        + " where workspace_id = :ws and cluster_id = :cluster and id = :id")
                .param("ws", ws).param("cluster", clusterId).param("id", id)
                .query((rs, i) -> map(rs, rs.getString("snapshot"))).optional();
    }

    /** A report by id alone, without its snapshot: the proposal operations name no cluster. */
    Optional<DiagnosticReport> findById(UUID ws, UUID id) {
        return jdbc.sql("select " + COLUMNS + " from diagnostic_reports where workspace_id = :ws and id = :id")
                .param("ws", ws).param("id", id).query((rs, i) -> map(rs, null)).optional();
    }

    /**
     * Moves an open proposal to {@code status}; false when there is no open one. The row lock makes concurrent calls
     * wait, so only one of them sees it open.
     */
    boolean closeProposal(UUID ws, UUID id, String status, UUID replayId) {
        return closeProposal(ws, id, status, "replayId", replayId);
    }

    /** As {@link #closeProposal(UUID, UUID, String, UUID)}; {@code field} names what the proposal became. */
    boolean closeProposal(UUID ws, UUID id, String status, String field, UUID became) {
        return jdbc.sql("update diagnostic_reports set model = jsonb_set(jsonb_set(model, '{proposal,status}',"
                        + " to_jsonb(cast(:status as text))), array['proposal', cast(:field as text)],"
                        + " coalesce(to_jsonb(cast(:replay as text)), cast('null' as jsonb)))"
                        + " where workspace_id = :ws and id = :id and model #>> '{proposal,status}' = 'open'")
                .param("ws", ws).param("id", id).param("status", status)
                .param("field", field)
                .param("replay", became == null ? null : became.toString(), java.sql.Types.VARCHAR)
                .update() == 1;
    }

    /** Newest first, without snapshots; rows strictly older than the keyset when one is given. */
    List<DiagnosticReport> page(UUID ws, UUID clusterId, Instant beforeAt, UUID beforeId, int limit) {
        if (beforeAt == null) {
            return jdbc.sql("select " + COLUMNS + " from diagnostic_reports"
                            + " where workspace_id = :ws and cluster_id = :cluster"
                            + " order by started_at desc, id desc limit :limit")
                    .param("ws", ws).param("cluster", clusterId).param("limit", limit)
                    .query((rs, i) -> map(rs, null)).list();
        }
        return jdbc.sql("select " + COLUMNS + " from diagnostic_reports"
                        + " where workspace_id = :ws and cluster_id = :cluster and (started_at, id) < (:at, :id)"
                        + " order by started_at desc, id desc limit :limit")
                .param("ws", ws).param("cluster", clusterId).param("at", Timestamp.from(beforeAt)).param("id", beforeId)
                .param("limit", limit)
                .query((rs, i) -> map(rs, null)).list();
    }

    private DiagnosticReport map(ResultSet rs, String snapshot) throws SQLException {
        Timestamp finished = rs.getTimestamp("finished_at");
        return new DiagnosticReport(
                rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class),
                rs.getObject("cluster_id", UUID.class), rs.getString("status"),
                rs.getTimestamp("started_at").toInstant(), finished == null ? null : finished.toInstant(),
                rs.getString("started_by"),
                snapshot == null ? null : json.readValue(snapshot, DiagnosticSnapshot.class),
                json.readValue(rs.getString("findings"), new TypeReference<List<Finding>>() {}),
                json.readValue(rs.getString("model"), DiagnosticReport.ModelSection.class),
                rs.getString("error"));
    }
}
