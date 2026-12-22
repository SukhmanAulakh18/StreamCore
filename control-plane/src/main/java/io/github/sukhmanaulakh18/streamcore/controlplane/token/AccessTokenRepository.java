package io.github.sukhmanaulakh18.streamcore.controlplane.token;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code access_tokens} table. It is under row-level security: call inside a transaction with the right setting. */
@Repository
class AccessTokenRepository {

    record Row(
            UUID id, UUID userId, String email, String displayName, UUID workspaceId, String name, String prefix,
            String role, Instant createdAt, Instant expiresAt, Instant lastUsedAt, Instant revokedAt) {}

    private static final String SELECT = "select t.id, t.user_id, u.email, u.display_name, t.workspace_id, t.name,"
            + " t.token_prefix, t.role, t.created_at, t.expires_at, t.last_used_at, t.revoked_at"
            + " from access_tokens t join users u on u.id = t.user_id";

    private final JdbcClient jdbc;

    AccessTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Row map(ResultSet rs, int i) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("email"),
                rs.getString("display_name"), rs.getObject("workspace_id", UUID.class), rs.getString("name"),
                rs.getString("token_prefix"), rs.getString("role"), ts(rs, "created_at"), ts(rs, "expires_at"),
                ts(rs, "last_used_at"), ts(rs, "revoked_at"));
    }

    private static Instant ts(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** Lets this transaction read the one token row with this hash, then returns it. */
    Optional<Row> findByHash(byte[] hash) {
        jdbc.sql("select set_config('streamcore.token_hash', :h, true)")
                .param("h", HexFormat.of().formatHex(hash)).query((rs, i) -> 1).single();
        return jdbc.sql(SELECT + " where t.token_hash = :h").param("h", hash).query(AccessTokenRepository::map).optional();
    }

    Optional<Row> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " where t.workspace_id = :ws and t.id = :id")
                .param("ws", workspaceId).param("id", id).query(AccessTokenRepository::map).optional();
    }

    Row insert(UUID workspaceId, UUID userId, String name, String prefix, byte[] hash, String role, Instant createdAt,
            Instant expiresAt) {
        UUID id = jdbc.sql("""
                insert into access_tokens
                    (user_id, workspace_id, name, token_prefix, token_hash, role, created_at, expires_at)
                values (:u, :ws, :n, :p, :h, :r, :at, :exp) returning id
                """)
                .param("u", userId).param("ws", workspaceId).param("n", name).param("p", prefix).param("h", hash)
                .param("r", role).param("at", Timestamp.from(createdAt)).param("exp", Timestamp.from(expiresAt))
                .query(UUID.class).single();
        return find(workspaceId, id).orElseThrow();
    }

    /** Newest first. {@code userId} null means everyone's. */
    List<Row> page(UUID workspaceId, UUID userId, Instant afterCreatedAt, UUID afterId, int limit) {
        return jdbc.sql(SELECT + " where t.workspace_id = :ws"
                        + " and (cast(:u as uuid) is null or t.user_id = cast(:u as uuid))"
                        + " and (cast(:ts as timestamptz) is null"
                        + "      or (t.created_at, t.id) < (cast(:ts as timestamptz), cast(:id as uuid)))"
                        + " order by t.created_at desc, t.id desc limit :limit")
                .param("ws", workspaceId).param("u", userId)
                .param("ts", afterCreatedAt == null ? null : Timestamp.from(afterCreatedAt)).param("id", afterId)
                .param("limit", limit).query(AccessTokenRepository::map).list();
    }

    /** Records the first use; true only for the one request that did. */
    boolean markFirstUse(UUID id, Instant now) {
        return jdbc.sql("update access_tokens set last_used_at = :now where id = :id and last_used_at is null")
                .param("now", Timestamp.from(now)).param("id", id).update() > 0;
    }

    /** At most one write a minute per token. */
    void touch(UUID id, Instant now) {
        jdbc.sql("update access_tokens set last_used_at = :now where id = :id"
                        + " and last_used_at < cast(:now as timestamptz) - interval '1 minute'")
                .param("now", Timestamp.from(now)).param("id", id).update();
    }

    boolean revoke(UUID workspaceId, UUID id, Instant now) {
        return jdbc.sql("update access_tokens set revoked_at = :now"
                        + " where workspace_id = :ws and id = :id and revoked_at is null")
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("id", id).update() > 0;
    }

    /** Revokes a user's remaining tokens in a workspace; returns their display prefixes. */
    List<String> revokeOfUser(UUID workspaceId, UUID userId, Instant now) {
        return jdbc.sql("update access_tokens set revoked_at = :now where workspace_id = :ws and user_id = :u"
                        + " and revoked_at is null returning token_prefix")
                .param("now", Timestamp.from(now)).param("ws", workspaceId).param("u", userId)
                .query(String.class).list();
    }
}
