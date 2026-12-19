package io.github.sukhmanaulakh18.streamcore.controlplane.apikey;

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

/** API keys are looked up by their public key id before any workspace is known; the table is not under RLS. */
@Repository
public class ApiKeyRepository {

    public record Row(
            UUID id, UUID workspaceId, String keyId, byte[] secretHash, String name, String role, UUID createdBy,
            String createdByEmail, String createdByName, Instant createdAt, Instant expiresAt, Instant lastUsedAt,
            Instant revokedAt) {}

    private static final String SELECT = """
            select k.id, k.workspace_id, k.key_id, k.secret_hash, k.name, k.role, k.created_by,
                   u.email as creator_email, u.display_name as creator_name,
                   k.created_at, k.expires_at, k.last_used_at, k.revoked_at
            from api_keys k join users u on u.id = k.created_by
            """;

    private final JdbcClient jdbc;

    public ApiKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant ts(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static Row map(ResultSet rs, int i) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class), rs.getString("key_id"),
                rs.getBytes("secret_hash"), rs.getString("name"), rs.getString("role"),
                rs.getObject("created_by", UUID.class), rs.getString("creator_email"), rs.getString("creator_name"),
                ts(rs, "created_at"), ts(rs, "expires_at"), ts(rs, "last_used_at"), ts(rs, "revoked_at"));
    }

    public Optional<Row> findByKeyId(String keyId) {
        return jdbc.sql(SELECT + " where k.key_id = :k").param("k", keyId).query(ApiKeyRepository::map).optional();
    }

    public Optional<Row> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " where k.workspace_id = :ws and k.id = :id")
                .param("ws", workspaceId).param("id", id).query(ApiKeyRepository::map).optional();
    }

    public Row insert(UUID workspaceId, String keyId, byte[] secretHash, String name, String role, UUID createdBy,
            Instant createdAt, Instant expiresAt) {
        UUID id = jdbc.sql("""
                insert into api_keys (workspace_id, key_id, secret_hash, name, role, created_by, created_at, expires_at)
                values (:ws, :k, :h, :n, :r, :by, :at, :exp) returning id
                """)
                .param("ws", workspaceId).param("k", keyId).param("h", secretHash).param("n", name).param("r", role)
                .param("by", createdBy).param("at", Timestamp.from(createdAt))
                .param("exp", expiresAt == null ? null : Timestamp.from(expiresAt))
                .query(UUID.class).single();
        return find(workspaceId, id).orElseThrow();
    }

    /** Newest first. */
    public List<Row> page(UUID workspaceId, Instant afterCreatedAt, UUID afterId, int limit) {
        if (afterCreatedAt == null) {
            return jdbc.sql(SELECT + " where k.workspace_id = :ws order by k.created_at desc, k.id desc limit :limit")
                    .param("ws", workspaceId).param("limit", limit).query(ApiKeyRepository::map).list();
        }
        return jdbc.sql(SELECT + " where k.workspace_id = :ws"
                        + " and (k.created_at, k.id) < (cast(:ts as timestamptz), cast(:id as uuid))"
                        + " order by k.created_at desc, k.id desc limit :limit")
                .param("ws", workspaceId).param("ts", Timestamp.from(afterCreatedAt)).param("id", afterId)
                .param("limit", limit).query(ApiKeyRepository::map).list();
    }

    /** At most once a minute per key. */
    public void touch(UUID id, Instant now) {
        jdbc.sql("update api_keys set last_used_at = :now where id = :id"
                        + " and (last_used_at is null or last_used_at < cast(:now as timestamptz) - interval '1 minute')")
                .param("now", Timestamp.from(now)).param("id", id).update();
    }

    /** Returns true if the key was active and is now revoked. */
    public boolean revoke(UUID workspaceId, UUID id, Instant now) {
        return jdbc.sql("update api_keys set revoked_at = :now where workspace_id = :ws and id = :id and revoked_at is null")
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0;
    }

    /** Revokes the still-active keys a user created in a workspace; returns their key ids (prefix part). */
    public List<String> revokeCreatedBy(UUID workspaceId, UUID userId, Instant now) {
        return jdbc.sql("update api_keys set revoked_at = :now where workspace_id = :ws and created_by = :u"
                        + " and revoked_at is null returning key_id")
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("u", userId)
                .query(String.class).list();
    }
}
