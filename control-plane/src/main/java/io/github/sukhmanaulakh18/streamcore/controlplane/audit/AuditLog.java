package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The hash-chained audit log (ADR-0018, threat T-13). {@link #append} runs inside the caller's transaction, so an
 * action and its audit record commit or roll back together. Chains are {@code ws:<uuid>} and {@code global}; appends
 * to one chain are serialised by a transaction-scoped advisory lock. {@code hash = SHA-256(prev_hash || canonical)}.
 * Details must never contain secrets, tokens, keys or payloads.
 */
@Component
public class AuditLog {

    public static final String GLOBAL = "global";
    private static final int BATCH = 1000;

    private final JdbcClient jdbc;
    private final JsonMapper mapper;
    private final Clock clock;
    private final StreamcoreMetrics metrics;

    public AuditLog(JdbcClient jdbc, JsonMapper mapper, Clock clock, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Appends an event attributed to the current caller (or the system). {@code workspaceId} null = global chain. */
    public void append(UUID workspaceId, String action, String target, Map<String, Object> details) {
        append(workspaceId, AuditActor.current(), action, target, details);
    }

    public void append(UUID workspaceId, AuditActor actor, String action, String target, Map<String, Object> details) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("AuditLog.append must run inside the caller's transaction");
        }
        String chain = chain(workspaceId);
        selectChain(workspaceId);
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:chain, 0))").param("chain", chain)
                .query((rs, i) -> 1).single();
        byte[] prev = jdbc.sql("select hash from audit_events where chain = :chain order by id desc limit 1")
                .param("chain", chain).query((rs, i) -> rs.getBytes(1)).optional().orElse(null);
        Instant at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        JsonNode detailsNode = mapper.valueToTree(details == null ? Map.of() : details);
        byte[] hash = hash(prev, canonical(chain, workspaceId, at, actor.type(), actor.id(), actor.label(), action,
                target, detailsNode));
        jdbc.sql("""
                insert into audit_events
                    (chain, workspace_id, at, actor_type, actor_id, actor_label, action, target, details, prev_hash, hash)
                values (:chain, :ws, :at, :actorType, :actorId, :actorLabel, :action, :target,
                        cast(:details as jsonb), :prev, :hash)
                """)
                .param("chain", chain).param("ws", workspaceId).param("at", Timestamp.from(at))
                .param("actorType", actor.type()).param("actorId", actor.id()).param("actorLabel", actor.label())
                .param("action", action).param("target", target)
                .param("details", Canonical.json(mapper, detailsNode))
                .param("prev", prev).param("hash", hash)
                .update();
    }

    /**
     * Newest first. Run inside {@code WorkspaceTx.inWorkspace}. {@code action} matches that action and every action
     * below it: {@code replay} finds {@code replay.planned} but not {@code replays.x}.
     */
    public List<AuditEvent> page(UUID workspaceId, Long beforeId, String action, int limit) {
        var query = action == null
                ? jdbc.sql("""
                        select id, at, actor_type, actor_id, actor_label, action, target, details::text as details
                        from audit_events
                        where workspace_id = :ws
                          and (cast(:before as bigint) is null or id < :before)
                        order by id desc limit :limit
                        """)
                // A half-open range ('/' follows '.') rather than LIKE: nothing to escape, and
                // audit_events_action_idx serves it.
                : jdbc.sql("""
                        select id, at, actor_type, actor_id, actor_label, action, target, details::text as details
                        from audit_events
                        where workspace_id = :ws
                          and (cast(:before as bigint) is null or id < :before)
                          and (action collate "C" = :action
                               or (action collate "C" >= :action || '.' and action collate "C" < :action || '/'))
                        order by id desc limit :limit
                        """).param("action", action);
        return query.param("ws", workspaceId).param("before", beforeId).param("limit", limit)
                .query((rs, i) -> new AuditEvent(
                        rs.getLong("id"), rs.getObject("at", OffsetDateTime.class).toInstant(),
                        rs.getString("actor_type"), rs.getObject("actor_id", UUID.class), rs.getString("actor_label"),
                        rs.getString("action"), rs.getString("target"), mapper.readTree(rs.getString("details")), null))
                .list();
    }

    public record Verification(boolean ok, long checked, Long firstBrokenId) {}

    /** Recomputes the workspace's chain; reports the first row whose link or hash does not match. */
    public Verification verify(UUID workspaceId) {
        String chain = chain(workspaceId);
        selectChain(workspaceId);
        byte[] expectedPrev = null;
        Long broken = null;
        long checked = 0;
        long afterId = 0;
        while (true) {
            List<Row> rows = jdbc.sql("""
                    select id, at, actor_type, actor_id, actor_label, action, target, details::text as details,
                           prev_hash, hash
                    from audit_events where chain = :chain and id > :after order by id limit :limit
                    """)
                    .param("chain", chain).param("after", afterId).param("limit", BATCH)
                    .query((rs, i) -> new Row(
                            rs.getLong("id"), rs.getObject("at", OffsetDateTime.class).toInstant(),
                            rs.getString("actor_type"), rs.getObject("actor_id", UUID.class),
                            rs.getString("actor_label"), rs.getString("action"), rs.getString("target"),
                            rs.getString("details"), rs.getBytes("prev_hash"), rs.getBytes("hash")))
                    .list();
            for (Row r : rows) {
                checked++;
                if (broken == null) {
                    byte[] recomputed = hash(r.prevHash(), canonical(chain, workspaceId, r.at().truncatedTo(ChronoUnit.MICROS),
                            r.actorType(), r.actorId(), r.actorLabel(), r.action(), r.target(),
                            mapper.readTree(r.details())));
                    if (!Arrays.equals(r.prevHash(), expectedPrev) || !MessageDigest.isEqual(recomputed, r.hash())) {
                        broken = r.id();
                    }
                }
                expectedPrev = r.hash();
                afterId = r.id();
            }
            if (rows.size() < BATCH) {
                metrics.auditVerified(broken == null);
                return new Verification(broken == null, checked, broken);
            }
        }
    }

    private record Row(
            long id, Instant at, String actorType, UUID actorId, String actorLabel, String action, String target,
            String details, byte[] prevHash, byte[] hash) {}

    private static String chain(UUID workspaceId) {
        return workspaceId == null ? GLOBAL : "ws:" + workspaceId;
    }

    /** Makes the chain's rows visible to this transaction under row-level security. */
    private void selectChain(UUID workspaceId) {
        if (workspaceId == null) {
            jdbc.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
        } else {
            WorkspaceTx.setWorkspace(jdbc, workspaceId);
        }
    }

    private String canonical(
            String chain, UUID workspaceId, Instant at, String actorType, UUID actorId, String actorLabel,
            String action, String target, JsonNode details) {
        ObjectNode n = mapper.createObjectNode();
        n.put("action", action);
        n.put("actorId", actorId == null ? null : actorId.toString());
        n.put("actorLabel", actorLabel);
        n.put("actorType", actorType);
        n.put("at", Canonical.at(at));
        n.put("chain", chain);
        n.set("details", details);
        n.put("target", target);
        n.put("workspaceId", workspaceId == null ? null : workspaceId.toString());
        return Canonical.json(mapper, n);
    }

    private static byte[] hash(byte[] prev, String canonical) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            if (prev != null) {
                sha.update(prev);
            }
            return sha.digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

}
