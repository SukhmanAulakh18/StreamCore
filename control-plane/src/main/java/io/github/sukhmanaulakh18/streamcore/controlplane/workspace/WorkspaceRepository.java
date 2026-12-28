package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Workspaces and memberships. Neither table is under row-level security; callers pass resolved ids. */
@Repository
public class WorkspaceRepository {

    public record Resolved(Workspace workspace, String role, boolean requireSso, boolean requireMfa) {}

    private final JdbcClient jdbc;

    public WorkspaceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Workspace map(ResultSet rs, int i) throws SQLException {
        return new Workspace(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private static Workspace mapWs(ResultSet rs, int i) throws SQLException {
        return new Workspace(rs.getObject("w_id", UUID.class), rs.getString("slug"), rs.getString("w_name"),
                rs.getObject("w_created_at", OffsetDateTime.class).toInstant());
    }

    private static final String WS_COLS = "w.id as w_id, w.slug, w.name as w_name, w.created_at as w_created_at";

    public Optional<Workspace> findBySlug(String slug) {
        return jdbc.sql("select id, slug, name, created_at from workspaces where slug = :s").param("s", slug)
                .query(WorkspaceRepository::map).optional();
    }

    public Optional<Workspace> findById(UUID id) {
        return jdbc.sql("select id, slug, name, created_at from workspaces where id = :id").param("id", id)
                .query(WorkspaceRepository::map).optional();
    }

    /** The workspace for a slug and, if given, the user's role in it (null when not a member). One query per request. */
    public Optional<Resolved> resolveForUser(String slug, UUID userId) {
        return jdbc.sql("select " + WS_COLS + ", m.role, w.require_sso, w.require_mfa from workspaces w"
                        + " left join memberships m on m.workspace_id = w.id and m.user_id = :u where w.slug = :s")
                .param("u", userId).param("s", slug)
                .query((rs, i) -> new Resolved(mapWs(rs, i), rs.getString("role"),
                        rs.getBoolean("require_sso"), rs.getBoolean("require_mfa"))).optional();
    }

    public Optional<Workspace> insert(String slug, String name) {
        return jdbc.sql("insert into workspaces (slug, name) values (:s, :n) on conflict (slug) do nothing"
                        + " returning id, slug, name, created_at")
                .param("s", slug).param("n", name).query(WorkspaceRepository::map).optional();
    }

    public Optional<Workspace> rename(UUID id, String name) {
        return jdbc.sql("update workspaces set name = :n where id = :id returning id, slug, name, created_at")
                .param("n", name).param("id", id).query(WorkspaceRepository::map).optional();
    }

    public List<UUID> allIds() {
        return jdbc.sql("select id from workspaces order by slug").query(UUID.class).list();
    }

    /** The user's memberships ordered by workspace slug; {@code afterSlug} is the keyset. */
    public List<Resolved> membershipsOf(UUID userId, String afterSlug, int limit) {
        return jdbc.sql("select " + WS_COLS + ", m.role, w.require_sso, w.require_mfa from memberships m join workspaces w on w.id = m.workspace_id"
                        + " where m.user_id = :u and (cast(:after as text) is null or w.slug > :after)"
                        + " order by w.slug limit :limit")
                .param("u", userId).param("after", afterSlug).param("limit", limit)
                .query((rs, i) -> new Resolved(mapWs(rs, i), rs.getString("role"), rs.getBoolean("require_sso"),
                        rs.getBoolean("require_mfa")))
                .list();
    }

    public Optional<String> roleOf(UUID workspaceId, UUID userId) {
        return jdbc.sql("select role from memberships where workspace_id = :w and user_id = :u")
                .param("w", workspaceId).param("u", userId).query(String.class).optional();
    }

    public void addMember(UUID workspaceId, UUID userId, String role) {
        jdbc.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, :r)")
                .param("w", workspaceId).param("u", userId).param("r", role).update();
    }

    public boolean setRole(UUID workspaceId, UUID userId, String role) {
        return jdbc.sql("update memberships set role = :r where workspace_id = :w and user_id = :u")
                .param("r", role).param("w", workspaceId).param("u", userId).update() > 0;
    }

    public boolean removeMember(UUID workspaceId, UUID userId) {
        return jdbc.sql("delete from memberships where workspace_id = :w and user_id = :u")
                .param("w", workspaceId).param("u", userId).update() > 0;
    }

    public long ownerCount(UUID workspaceId) {
        return jdbc.sql("select count(*) from memberships where workspace_id = :w and role = 'owner'")
                .param("w", workspaceId).query(Long.class).single();
    }

    /** Serialises membership changes of one workspace (last-owner rule). */
    public void lockMembers(UUID workspaceId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "members:" + workspaceId)
                .query((rs, i) -> 1).single();
    }

    public record MemberRow(UserView user, String role, Instant joinedAt) {}

    public Optional<MemberRow> member(UUID workspaceId, UUID userId) {
        return jdbc.sql(MEMBER_SELECT + " where m.workspace_id = :w and m.user_id = :u")
                .param("w", workspaceId).param("u", userId).query(WorkspaceRepository::mapMember).optional();
    }

    /** Ordered by email; {@code afterEmail} is the keyset. */
    public List<MemberRow> members(UUID workspaceId, String afterEmail, int limit) {
        return jdbc.sql(MEMBER_SELECT + " where m.workspace_id = :w and (cast(:after as text) is null or u.email > :after)"
                        + " order by u.email limit :limit")
                .param("w", workspaceId).param("after", afterEmail).param("limit", limit)
                .query(WorkspaceRepository::mapMember).list();
    }

    private static final String MEMBER_SELECT = """
            select u.id, u.email, u.display_name, m.role, m.created_at
            from memberships m join users u on u.id = m.user_id
            """;

    private static MemberRow mapMember(ResultSet rs, int i) throws SQLException {
        return new MemberRow(new UserView(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("display_name")),
                rs.getString("role"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    public record Guardrails(boolean requireSecondApprover, String payloadMinRole, boolean requireSso,
            boolean requireMfa, boolean modelProposals) {}

    private static final String GUARDRAILS = "select require_second_approver, payload_min_role, require_sso,"
            + " require_mfa, model_proposals from workspaces where id = :id";

    public Optional<Guardrails> guardrails(UUID id) {
        return jdbc.sql(GUARDRAILS).param("id", id)
                .query((rs, i) -> new Guardrails(rs.getBoolean(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4),
                        rs.getBoolean(5))).optional();
    }

    /** The settings, with the row locked until the transaction ends. */
    public Guardrails lockGuardrails(UUID id) {
        return jdbc.sql(GUARDRAILS + " for no key update").param("id", id)
                .query((rs, i) -> new Guardrails(rs.getBoolean(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4),
                        rs.getBoolean(5))).single();
    }

    public void setGuardrails(UUID id, boolean requireSecondApprover, String payloadMinRole, boolean requireSso,
            boolean requireMfa, boolean modelProposals) {
        jdbc.sql("update workspaces set require_second_approver = :second, payload_min_role = :role,"
                        + " require_sso = :sso, require_mfa = :mfa, model_proposals = :proposals where id = :id")
                .param("second", requireSecondApprover).param("role", payloadMinRole).param("sso", requireSso)
                .param("mfa", requireMfa).param("proposals", modelProposals)
                .param("id", id).update();
    }

    public int adminCount(UUID id) {
        return jdbc.sql("select count(*) from memberships where workspace_id = :id and role in ('admin', 'owner')")
                .param("id", id).query(Integer.class).single();
    }
}
