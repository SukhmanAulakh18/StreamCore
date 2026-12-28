package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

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

/** The {@code scim_*} tables. All are under row-level security: call inside a transaction with the right setting. */
@Repository
class ScimRepository {

    record Token(UUID id, UUID workspaceId, String prefix, UUID createdBy, String createdByEmail, String createdByName,
            Instant createdAt, Instant lastUsedAt, Instant revokedAt) {}

    record User(UUID userId, String userName, String externalId, String email, String givenName, String familyName,
            String formattedName, String displayName, boolean active, Instant createdAt, Instant updatedAt) {}

    record Group(UUID id, String displayName, String externalId, String role, Instant createdAt, Instant updatedAt) {}

    record Member(UUID userId, String display) {}

    private static final String TOKEN = "select t.id, t.workspace_id, t.token_prefix, t.created_by, u.email,"
            + " u.display_name, t.created_at, t.last_used_at, t.revoked_at from scim_tokens t"
            + " join users u on u.id = t.created_by";
    private static final String USER = "select user_id, user_name, external_id, email, given_name, family_name,"
            + " formatted_name, display_name, active, created_at, updated_at from scim_users where workspace_id = :ws";
    private static final String GROUP = "select id, display_name, external_id, role, created_at, updated_at"
            + " from scim_groups where workspace_id = :ws";

    private final JdbcClient jdbc;

    ScimRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant ts(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Token token(ResultSet rs, int i) throws SQLException {
        return new Token(rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class),
                rs.getString("token_prefix"), rs.getObject("created_by", UUID.class), rs.getString("email"),
                rs.getString("display_name"), ts(rs, "created_at"), ts(rs, "last_used_at"), ts(rs, "revoked_at"));
    }

    private static User user(ResultSet rs, int i) throws SQLException {
        return new User(rs.getObject("user_id", UUID.class), rs.getString("user_name"), rs.getString("external_id"),
                rs.getString("email"), rs.getString("given_name"), rs.getString("family_name"),
                rs.getString("formatted_name"), rs.getString("display_name"), rs.getBoolean("active"),
                ts(rs, "created_at"), ts(rs, "updated_at"));
    }

    private static Group group(ResultSet rs, int i) throws SQLException {
        return new Group(rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getString("external_id"),
                rs.getString("role"), ts(rs, "created_at"), ts(rs, "updated_at"));
    }

    // ---- tokens -----------------------------------------------------------------------------------------------

    /** Lets this transaction read the one token row with this hash, then returns it. */
    Optional<Token> tokenByHash(byte[] hash) {
        jdbc.sql("select set_config('streamcore.scim_token_hash', :h, true)")
                .param("h", HexFormat.of().formatHex(hash)).query((rs, i) -> 1).single();
        return jdbc.sql(TOKEN + " where t.token_hash = :h").param("h", hash).query(ScimRepository::token).optional();
    }

    /** At most one write a minute per token. */
    void touch(UUID id, Instant now) {
        jdbc.sql("update scim_tokens set last_used_at = :now where id = :id and (last_used_at is null"
                        + " or last_used_at < cast(:now as timestamptz) - interval '1 minute')")
                .param("now", Timestamp.from(now)).param("id", id).update();
    }

    /** Newest first; a workspace has one active token and the revoked ones before it. */
    List<Token> tokens(UUID ws) {
        return jdbc.sql(TOKEN + " where t.workspace_id = :ws order by t.created_at desc, t.id limit 20")
                .param("ws", ws).query(ScimRepository::token).list();
    }

    Optional<Token> token(UUID ws, UUID id) {
        return jdbc.sql(TOKEN + " where t.workspace_id = :ws and t.id = :id").param("ws", ws).param("id", id)
                .query(ScimRepository::token).optional();
    }

    /** Empty if the workspace already has an active token. */
    Optional<UUID> insertToken(UUID ws, String prefix, byte[] hash, UUID createdBy, Instant now) {
        return jdbc.sql("insert into scim_tokens (workspace_id, token_prefix, token_hash, created_by, created_at)"
                        + " values (:ws, :p, :h, :by, :at)"
                        + " on conflict (workspace_id) where revoked_at is null do nothing returning id")
                .param("ws", ws).param("p", prefix).param("h", hash).param("by", createdBy)
                .param("at", Timestamp.from(now)).query(UUID.class).optional();
    }

    boolean revokeToken(UUID ws, UUID id, Instant now) {
        return jdbc.sql("update scim_tokens set revoked_at = :now where workspace_id = :ws and id = :id"
                        + " and revoked_at is null")
                .param("now", Timestamp.from(now)).param("ws", ws).param("id", id).update() > 0;
    }

    // ---- users ------------------------------------------------------------------------------------------------

    Optional<User> user(UUID ws, UUID userId) {
        return jdbc.sql(USER + " and user_id = :u").param("ws", ws).param("u", userId)
                .query(ScimRepository::user).optional();
    }

    /** {@code userName} matches ignoring case, {@code externalId} exactly; null means any. */
    List<User> users(UUID ws, String userName, String externalId, int offset, int limit) {
        return jdbc.sql(USER + USER_FILTER + " order by created_at, user_id offset :offset limit :limit")
                .param("ws", ws).param("n", userName).param("x", externalId).param("offset", offset).param("limit", limit)
                .query(ScimRepository::user).list();
    }

    long userCount(UUID ws, String userName, String externalId) {
        return jdbc.sql("select count(*) from scim_users where workspace_id = :ws" + USER_FILTER)
                .param("ws", ws).param("n", userName).param("x", externalId).query(Long.class).single();
    }

    private static final String USER_FILTER = " and (cast(:n as text) is null or lower(user_name) = lower(:n))"
            + " and (cast(:x as text) is null or external_id = :x)";

    void insertUser(UUID ws, User u) {
        userParams(jdbc.sql("insert into scim_users (workspace_id, user_id, user_name, external_id, email, given_name,"
                + " family_name, formatted_name, display_name, active) values (:ws, :u, :n, :x, :e, :g, :f, :fm, :d, :a)"),
                ws, u).update();
    }

    void updateUser(UUID ws, User u) {
        userParams(jdbc.sql("update scim_users set user_name = :n, external_id = :x, email = :e, given_name = :g,"
                + " family_name = :f, formatted_name = :fm, display_name = :d, active = :a, updated_at = now()"
                + " where workspace_id = :ws and user_id = :u"), ws, u).update();
    }

    private static JdbcClient.StatementSpec userParams(JdbcClient.StatementSpec sql, UUID ws, User u) {
        return sql.param("ws", ws).param("u", u.userId()).param("n", u.userName()).param("x", u.externalId())
                .param("e", u.email()).param("g", u.givenName()).param("f", u.familyName())
                .param("fm", u.formattedName()).param("d", u.displayName()).param("a", u.active());
    }

    Optional<String> groupRole(UUID ws, UUID userId) {
        return jdbc.sql("select group_role from scim_users where workspace_id = :ws and user_id = :u"
                        + " and group_role is not null")
                .param("ws", ws).param("u", userId).query(String.class).optional();
    }

    void setGroupDerivedRole(UUID ws, UUID userId, String role) {
        jdbc.sql("update scim_users set group_role = :r where workspace_id = :ws and user_id = :u")
                .param("r", role).param("ws", ws).param("u", userId).update();
    }

    /** Whether a linked single sign-on identity proved, to a provider, that its holder reads this address. */
    boolean hasVerifiedIdentity(UUID userId, String email) {
        return jdbc.sql("select exists (select 1 from user_identities where user_id = :u and email = :e"
                        + " and email_verified)")
                .param("u", userId).param("e", email).query(Boolean.class).single();
    }

    void deleteUser(UUID ws, UUID userId) {
        jdbc.sql("delete from scim_users where workspace_id = :ws and user_id = :u")
                .param("ws", ws).param("u", userId).update();
    }

    /** Ends every console session of the user, inside the caller's transaction (attributes cascade). */
    int endSessions(UUID userId) {
        return jdbc.sql("delete from spring_session where principal_name = :u").param("u", userId.toString()).update();
    }

    /** Serialises changes to one user across workspaces, so that two deprovisions cannot both keep its sessions. */
    void lockUser(UUID userId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "scim-user:" + userId)
                .query((rs, i) -> 1).single();
    }

    // ---- groups -----------------------------------------------------------------------------------------------

    Optional<Group> group(UUID ws, UUID id) {
        return jdbc.sql(GROUP + " and id = :id").param("ws", ws).param("id", id).query(ScimRepository::group).optional();
    }

    List<Group> groups(UUID ws, String displayName, int offset, int limit) {
        return jdbc.sql(GROUP + " and (cast(:n as text) is null or lower(display_name) = lower(:n))"
                        + " order by lower(display_name), id offset :offset limit :limit")
                .param("ws", ws).param("n", displayName).param("offset", offset).param("limit", limit)
                .query(ScimRepository::group).list();
    }

    long groupCount(UUID ws, String displayName) {
        return jdbc.sql("select count(*) from scim_groups where workspace_id = :ws"
                        + " and (cast(:n as text) is null or lower(display_name) = lower(:n))")
                .param("ws", ws).param("n", displayName).query(Long.class).single();
    }

    UUID insertGroup(UUID ws, String displayName, String externalId) {
        return jdbc.sql("insert into scim_groups (workspace_id, display_name, external_id) values (:ws, :n, :x)"
                        + " returning id")
                .param("ws", ws).param("n", displayName).param("x", externalId).query(UUID.class).single();
    }

    void updateGroup(UUID ws, UUID id, String displayName, String externalId) {
        jdbc.sql("update scim_groups set display_name = :n, external_id = :x, updated_at = now()"
                        + " where workspace_id = :ws and id = :id")
                .param("n", displayName).param("x", externalId).param("ws", ws).param("id", id).update();
    }

    void setGroupRole(UUID ws, UUID id, String role) {
        jdbc.sql("update scim_groups set role = :r, updated_at = now() where workspace_id = :ws and id = :id")
                .param("r", role).param("ws", ws).param("id", id).update();
    }

    void deleteGroup(UUID ws, UUID id) {
        jdbc.sql("delete from scim_groups where workspace_id = :ws and id = :id").param("ws", ws).param("id", id).update();
    }

    List<Member> members(UUID ws, UUID groupId) {
        return jdbc.sql("select u.user_id, u.user_name from scim_group_members m join scim_users u"
                        + " on u.workspace_id = m.workspace_id and u.user_id = m.user_id"
                        + " where m.workspace_id = :ws and m.group_id = :g order by u.user_name")
                .param("ws", ws).param("g", groupId)
                .query((rs, i) -> new Member(rs.getObject(1, UUID.class), rs.getString(2))).list();
    }

    List<Group> groupsOf(UUID ws, UUID userId) {
        return jdbc.sql(GROUP + " and id in (select group_id from scim_group_members where workspace_id = :ws"
                        + " and user_id = :u) order by lower(display_name)")
                .param("ws", ws).param("u", userId).query(ScimRepository::group).list();
    }

    void addMember(UUID ws, UUID groupId, UUID userId) {
        jdbc.sql("insert into scim_group_members (workspace_id, group_id, user_id) values (:ws, :g, :u)"
                        + " on conflict do nothing")
                .param("ws", ws).param("g", groupId).param("u", userId).update();
    }

    void removeMember(UUID ws, UUID groupId, UUID userId) {
        jdbc.sql("delete from scim_group_members where workspace_id = :ws and group_id = :g and user_id = :u")
                .param("ws", ws).param("g", groupId).param("u", userId).update();
    }
}
