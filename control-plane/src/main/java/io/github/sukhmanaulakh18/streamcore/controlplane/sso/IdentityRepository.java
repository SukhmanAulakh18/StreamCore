package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code user_identities} table; not under row-level security, like {@code users}. */
@Repository
public class IdentityRepository {

    public record Identity(UUID id, UUID userId, String providerId, String email, Instant createdAt, Instant lastLoginAt) {}

    private static final String COLS = "id, user_id, provider_id, email, created_at, last_login_at";

    private final JdbcClient jdbc;

    public IdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Identity map(ResultSet rs, int i) throws SQLException {
        Timestamp last = rs.getTimestamp("last_login_at");
        return new Identity(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("provider_id"),
                rs.getString("email"), rs.getTimestamp("created_at").toInstant(), last == null ? null : last.toInstant());
    }

    public Optional<Identity> find(String issuer, String subject) {
        return jdbc.sql("select " + COLS + " from user_identities where issuer = :i and subject = :s")
                .param("i", issuer).param("s", subject).query(IdentityRepository::map).optional();
    }

    public List<Identity> ofUser(UUID userId) {
        return jdbc.sql("select " + COLS + " from user_identities where user_id = :u order by created_at, id")
                .param("u", userId).query(IdentityRepository::map).list();
    }

    /** Empty when (issuer, subject) is already taken. */
    public Optional<Identity> insert(UUID userId, String providerId, String issuer, String subject, String email,
            boolean emailVerified) {
        return jdbc.sql("insert into user_identities (user_id, provider_id, issuer, subject, email, email_verified)"
                        + " values (:u, :p, :i, :s, :e, :v) on conflict (issuer, subject) do nothing returning " + COLS)
                .param("u", userId).param("p", providerId).param("i", issuer).param("s", subject).param("e", email)
                .param("v", emailVerified)
                .query(IdentityRepository::map).optional();
    }

    public void recordLogin(UUID id, String providerId, String email, boolean emailVerified, Instant at) {
        jdbc.sql("update user_identities set provider_id = :p, email = :e, email_verified = :v, last_login_at = :at"
                        + " where id = :id")
                .param("p", providerId).param("e", email).param("v", emailVerified).param("at", Timestamp.from(at)).param("id", id).update();
    }

    public void delete(UUID id) {
        jdbc.sql("delete from user_identities where id = :id").param("id", id).update();
    }

    /** Serialises changes to one user's ways of signing in until the transaction ends. */
    public void lockUser(UUID userId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "identities:" + userId)
                .query((rs, i) -> 1).single();
    }
}
