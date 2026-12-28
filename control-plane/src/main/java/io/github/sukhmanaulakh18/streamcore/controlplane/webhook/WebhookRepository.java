package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.EnvelopeRow;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the webhook tables. Every method runs inside a {@code WorkspaceTx} transaction. */
@Repository
public class WebhookRepository {

    private static final String SELECT = """
            select e.id, e.name, e.url, e.format, e.events, e.enabled, e.created_at,
                   (select d.status from webhook_deliveries d where d.endpoint_id = e.id
                     order by d.created_at desc, d.id desc limit 1) as last_status
              from webhook_endpoints e where e.workspace_id = :ws""";

    /** A claimed delivery with what is needed to send it. */
    record Claimed(UUID id, String event, String payload, int attempts, UUID endpointId, String url, String format,
            byte[] secret) {}

    private final JdbcClient jdbc;

    public WebhookRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Webhook> list(UUID ws) {
        return jdbc.sql(SELECT + " order by e.created_at desc, e.id desc").param("ws", ws)
                .query(WebhookRepository::webhook).list();
    }

    Optional<Webhook> find(UUID ws, UUID id) {
        return jdbc.sql(SELECT + " and e.id = :id").param("ws", ws).param("id", id)
                .query(WebhookRepository::webhook).optional();
    }

    /** Serialises creation per workspace, so the endpoint limit holds. */
    void lockWorkspace(UUID ws) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", "webhooks:" + ws)
                .query((rs, i) -> 1).single();
    }

    long count(UUID ws) {
        return jdbc.sql("select count(*) from webhook_endpoints where workspace_id = :ws").param("ws", ws)
                .query(Long.class).single();
    }

    void insert(UUID ws, Webhook webhook, StoredCredentials secret, UUID createdBy) {
        jdbc.sql("""
                insert into webhook_endpoints (id, workspace_id, name, url, format, events, secret_ciphertext,
                    secret_key_id, enabled, created_by, created_at)
                values (:id, :ws, :name, :url, :format, :events, :secret, :keyId, :enabled, :by, :at)
                """)
                .param("id", webhook.id()).param("ws", ws).param("name", webhook.name()).param("url", webhook.url())
                .param("format", webhook.format()).param("events", webhook.events().toArray(String[]::new))
                .param("secret", secret.ciphertext()).param("keyId", secret.keyId())
                .param("enabled", webhook.enabled()).param("by", createdBy)
                .param("at", Timestamp.from(webhook.createdAt()))
                .update();
    }

    void update(UUID ws, UUID id, String name, List<String> events, boolean enabled) {
        jdbc.sql("update webhook_endpoints set name = :name, events = :events, enabled = :enabled"
                        + " where workspace_id = :ws and id = :id")
                .param("name", name).param("events", events.toArray(String[]::new)).param("enabled", enabled)
                .param("ws", ws).param("id", id).update();
    }

    /** A disabled endpoint sends nothing, so what was waiting is closed rather than sent much later. */
    void failPending(UUID ws, UUID endpointId) {
        jdbc.sql("update webhook_deliveries set status = 'failed', last_error = 'endpoint disabled'"
                        + " where workspace_id = :ws and endpoint_id = :id and status = 'pending'")
                .param("ws", ws).param("id", endpointId).update();
    }

    boolean delete(UUID ws, UUID id) {
        return jdbc.sql("delete from webhook_endpoints where workspace_id = :ws and id = :id")
                .param("ws", ws).param("id", id).update() > 0;
    }

    List<Webhook.Delivery> deliveries(UUID ws, UUID endpointId, int limit) {
        return jdbc.sql("""
                select id, event, status, attempts, next_attempt_at, last_status_code, last_error, created_at,
                       delivered_at
                  from webhook_deliveries where workspace_id = :ws and endpoint_id = :id
                 order by created_at desc, id desc limit :limit
                """)
                .param("ws", ws).param("id", endpointId).param("limit", limit)
                .query((rs, i) -> new Webhook.Delivery(rs.getObject("id", UUID.class), rs.getString("event"),
                        rs.getString("status"), rs.getInt("attempts"),
                        "pending".equals(rs.getString("status")) ? instant(rs, "next_attempt_at") : null,
                        rs.getObject("last_status_code", Integer.class), rs.getString("last_error"),
                        instant(rs, "created_at"), instant(rs, "delivered_at")))
                .list();
    }

    // ---- outbox -----------------------------------------------------------------------------------------------

    /** One delivery for every enabled endpoint of the workspace that subscribes to the event. */
    void enqueue(UUID ws, String event, String payload, Instant now) {
        jdbc.sql("""
                insert into webhook_deliveries (id, endpoint_id, workspace_id, event, payload, status, next_attempt_at,
                    created_at)
                select gen_random_uuid(), id, workspace_id, :event, cast(:payload as jsonb), 'pending', :now, :now
                  from webhook_endpoints where workspace_id = :ws and enabled and :event = any(events)
                """)
                .param("ws", ws).param("event", event).param("payload", payload).param("now", Timestamp.from(now))
                .update();
    }

    void enqueueFor(UUID ws, UUID endpointId, UUID deliveryId, String event, String payload, Instant now) {
        jdbc.sql("""
                insert into webhook_deliveries (id, endpoint_id, workspace_id, event, payload, status, next_attempt_at,
                    created_at)
                values (:id, :endpoint, :ws, :event, cast(:payload as jsonb), 'pending', :now, :now)
                """)
                .param("id", deliveryId).param("endpoint", endpointId).param("ws", ws).param("event", event)
                .param("payload", payload).param("now", Timestamp.from(now)).update();
    }

    String slug(UUID ws) {
        return jdbc.sql("select slug from workspaces where id = :ws").param("ws", ws).query(String.class).single();
    }

    String clusterName(UUID ws, UUID clusterId) {
        return jdbc.sql("select name from clusters where workspace_id = :ws and id = :id")
                .param("ws", ws).param("id", clusterId).query(String.class).optional().orElse(clusterId.toString());
    }

    String labExperiment(UUID ws, UUID runId) {
        return jdbc.sql("select experiment from lab_runs where workspace_id = :ws and id = :id")
                .param("ws", ws).param("id", runId).query(String.class).single();
    }

    // ---- worker -----------------------------------------------------------------------------------------------

    /** Across workspaces: runs inside {@code WorkspaceTx.asWebhookWorker}. */
    List<UUID> dueWorkspaces(Instant now) {
        return jdbc.sql("select distinct workspace_id from webhook_deliveries"
                        + " where status = 'pending' and next_attempt_at <= :now")
                .param("now", Timestamp.from(now)).query(UUID.class).list();
    }

    /** Across workspaces: runs inside {@code WorkspaceTx.asWebhookWorker}. */
    long pending() {
        return jdbc.sql("select count(*) from webhook_deliveries where status = 'pending'").query(Long.class).single();
    }

    /**
     * Takes the oldest due delivery: counts the attempt and moves its next attempt to {@code lease}, so no other worker
     * takes it while it is being sent. {@code skip locked} lets several instances work side by side.
     */
    Optional<Claimed> claim(UUID ws, Instant now, Instant lease) {
        return jdbc.sql("""
                with next as (
                    select d.id from webhook_deliveries d join webhook_endpoints e on e.id = d.endpoint_id
                     where d.workspace_id = :ws and d.status = 'pending' and d.next_attempt_at <= :now and e.enabled
                     order by d.next_attempt_at, d.id limit 1
                       for update of d skip locked)
                update webhook_deliveries d set attempts = d.attempts + 1, next_attempt_at = :lease
                  from next, webhook_endpoints e
                 where d.id = next.id and e.id = d.endpoint_id
                returning d.id, d.event, d.payload::text as payload, d.attempts, e.id as endpoint_id, e.url, e.format,
                          e.secret_ciphertext
                """)
                .param("ws", ws).param("now", Timestamp.from(now)).param("lease", Timestamp.from(lease))
                .query((rs, i) -> new Claimed(rs.getObject("id", UUID.class), rs.getString("event"),
                        rs.getString("payload"), rs.getInt("attempts"), rs.getObject("endpoint_id", UUID.class),
                        rs.getString("url"), rs.getString("format"), rs.getBytes("secret_ciphertext")))
                .optional();
    }

    /** Records an attempt, unless the lease ran out and another worker has claimed the row since. */
    boolean record(UUID ws, UUID id, int attempts, String status, Instant next, Integer code, String error,
            Instant deliveredAt) {
        return jdbc.sql("""
                update webhook_deliveries set status = :status, next_attempt_at = :next, last_status_code = :code,
                       last_error = :error, delivered_at = :delivered
                 where workspace_id = :ws and id = :id and status = 'pending' and attempts = :attempts
                """)
                .param("status", status).param("next", Timestamp.from(next)).param("code", code).param("error", error)
                .param("delivered", deliveredAt == null ? null : Timestamp.from(deliveredAt))
                .param("ws", ws).param("id", id).param("attempts", attempts).update() > 0;
    }

    // ---- key rotation -----------------------------------------------------------------------------------------

    public List<EnvelopeRow> envelopes(UUID ws) {
        return jdbc.sql("select id, secret_ciphertext, secret_key_id from webhook_endpoints"
                        + " where workspace_id = :ws order by id")
                .param("ws", ws)
                .query((rs, i) -> new EnvelopeRow(rs.getObject(1, UUID.class), rs.getBytes(2), rs.getString(3))).list();
    }

    public boolean replaceEnvelope(UUID ws, UUID id, byte[] old, StoredCredentials replacement) {
        return jdbc.sql("update webhook_endpoints set secret_ciphertext = :new, secret_key_id = :keyId"
                        + " where workspace_id = :ws and id = :id and secret_ciphertext = :old")
                .param("new", replacement.ciphertext()).param("keyId", replacement.keyId()).param("old", old)
                .param("ws", ws).param("id", id).update() > 0;
    }

    private static Webhook webhook(ResultSet rs, int row) throws SQLException {
        return new Webhook(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("url"),
                rs.getString("format"), List.of((String[]) rs.getArray("events").getArray()),
                rs.getBoolean("enabled"), instant(rs, "created_at"), rs.getString("last_status"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
