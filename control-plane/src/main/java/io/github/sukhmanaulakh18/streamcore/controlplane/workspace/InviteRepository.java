package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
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

@Repository
public class InviteRepository {

    public record Open(UUID id, UUID workspaceId, String workspaceName, String role, Instant expiresAt) {}

    public record Listed(UUID id, String role, String note, UserView createdBy, Instant createdAt, Instant expiresAt) {}

    private final JdbcClient jdbc;

    public InviteRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String OPEN_COND = " i.used_at is null and i.revoked_at is null and i.expires_at > :now ";

    public Optional<Open> findOpenByHash(byte[] tokenHash, Instant now) {
        return jdbc.sql("select i.id, i.workspace_id, w.name, i.role, i.expires_at from invites i"
                        + " join workspaces w on w.id = i.workspace_id where i.token_hash = :h and" + OPEN_COND)
                .param("h", tokenHash).param("now", Timestamp.from(now))
                .query((rs, n) -> new Open(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getObject(5, OffsetDateTime.class).toInstant())).optional();
    }

    public UUID insert(UUID workspaceId, byte[] tokenHash, String role, String note, UUID createdBy, Instant now,
            Instant expiresAt) {
        return jdbc.sql("insert into invites (workspace_id, token_hash, role, note, created_by, created_at, expires_at)"
                        + " values (:w, :h, :r, :n, :by, :at, :exp) returning id")
                .param("w", workspaceId).param("h", tokenHash).param("r", role).param("n", note).param("by", createdBy)
                .param("at", Timestamp.from(now)).param("exp", Timestamp.from(expiresAt)).query(UUID.class).single();
    }

    public Optional<Listed> find(UUID workspaceId, UUID id) {
        return jdbc.sql(LIST_SELECT + " where i.workspace_id = :w and i.id = :id")
                .param("w", workspaceId).param("id", id).query(InviteRepository::mapListed).optional();
    }

    public long openCount(UUID workspaceId, Instant now) {
        return jdbc.sql("select count(*) from invites i where i.workspace_id = :w and" + OPEN_COND)
                .param("w", workspaceId).param("now", Timestamp.from(now)).query(Long.class).single();
    }

    public List<Listed> open(UUID workspaceId, Instant now) {
        return jdbc.sql(LIST_SELECT + " where i.workspace_id = :w and" + OPEN_COND + " order by i.created_at desc, i.id desc")
                .param("w", workspaceId).param("now", Timestamp.from(now)).query(InviteRepository::mapListed).list();
    }

    /** True if the invite was open and is now revoked. */
    public boolean revoke(UUID workspaceId, UUID id, Instant now) {
        return jdbc.sql("update invites set revoked_at = :now where workspace_id = :w and id = :id"
                        + " and used_at is null and revoked_at is null and expires_at > :now")
                .param("now", Timestamp.from(now)).param("w", workspaceId).param("id", id).update() > 0;
    }

    /** True if the invite was still open and is now used by {@code userId}. */
    public boolean markUsed(UUID id, UUID userId, Instant now) {
        return jdbc.sql("update invites set used_at = :now, used_by = :u where id = :id and used_at is null"
                        + " and revoked_at is null and expires_at > :now")
                .param("now", Timestamp.from(now)).param("u", userId).param("id", id).update() > 0;
    }

    private static final String LIST_SELECT = """
            select i.id, i.role, i.note, i.created_at, i.expires_at, u.id as uid, u.email, u.display_name
            from invites i join users u on u.id = i.created_by
            """;

    private static Listed mapListed(ResultSet rs, int n) throws SQLException {
        return new Listed(rs.getObject("id", UUID.class), rs.getString("role"), rs.getString("note"),
                new UserView(rs.getObject("uid", UUID.class), rs.getString("email"), rs.getString("display_name")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant());
    }
}
