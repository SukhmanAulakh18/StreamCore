package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Passkeys and their single-use WebAuthn challenges (ADR-0037). */
@Repository
class PasskeyRepository {

    record Credential(UUID id, byte[] credentialId, byte[] publicKey, long signCount, String name, Instant createdAt,
            Instant lastUsedAt) {}

    enum Purpose {
        REGISTER, LOGIN;

        private String column() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static final String SELECT =
            "select id, credential_id, public_key, sign_count, name, created_at, last_used_at from webauthn_credentials";

    private final JdbcClient jdbc;

    PasskeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Credential> list(UUID userId) {
        return jdbc.sql(SELECT + " where user_id = :u order by created_at, id").param("u", userId)
                .query(PasskeyRepository::credential).list();
    }

    Optional<Credential> find(UUID userId, byte[] credentialId) {
        return jdbc.sql(SELECT + " where user_id = :u and credential_id = :c").param("u", userId)
                .param("c", credentialId).query(PasskeyRepository::credential).optional();
    }

    boolean exists(UUID userId) {
        return jdbc.sql("select exists (select 1 from webauthn_credentials where user_id = :u)").param("u", userId)
                .query(Boolean.class).single();
    }

    /** False when the credential id is already registered. */
    boolean insert(UUID userId, Credential c) {
        return jdbc.sql("insert into webauthn_credentials (id, user_id, credential_id, public_key, sign_count, name,"
                        + " created_at) values (:id, :u, :c, :k, :n, :name, :at) on conflict (credential_id) do nothing")
                .param("id", c.id()).param("u", userId).param("c", c.credentialId()).param("k", c.publicKey())
                .param("n", c.signCount()).param("name", c.name()).param("at", Timestamp.from(c.createdAt()))
                .update() > 0;
    }

    /**
     * Records a use, atomically: false when the counter did not go up from a stored value above zero (a replay or a
     * cloned authenticator).
     */
    boolean used(UUID id, long signCount, Instant now) {
        return jdbc.sql("update webauthn_credentials set sign_count = :n, last_used_at = :now"
                        + " where id = :id and (sign_count = 0 or sign_count < :n)")
                .param("id", id).param("n", signCount).param("now", Timestamp.from(now)).update() > 0;
    }

    boolean delete(UUID userId, UUID id) {
        return jdbc.sql("delete from webauthn_credentials where user_id = :u and id = :id").param("u", userId)
                .param("id", id).update() > 0;
    }

    /** Replaces any earlier challenge of the same kind; {@code loginChallengeId} is null for a registration. */
    void saveChallenge(UUID userId, UUID loginChallengeId, Purpose purpose, byte[] challenge, Instant now,
            Instant expires) {
        jdbc.sql("delete from webauthn_challenges where expires_at <= :now").param("now", Timestamp.from(now)).update();
        jdbc.sql("insert into webauthn_challenges (id, user_id, login_challenge_id, purpose, challenge, expires_at)"
                        + " values (:id, :u, cast(:l as uuid), :p, :c, :e)"
                        + " on conflict (user_id, purpose, login_challenge_id)"
                        + " do update set challenge = excluded.challenge, expires_at = excluded.expires_at")
                .param("id", UUID.randomUUID()).param("u", userId).param("l", loginChallengeId)
                .param("p", purpose.column()).param("c", challenge).param("e", Timestamp.from(expires)).update();
    }

    /** Removes the challenge, so it works once; empty when there is none or it has expired. */
    Optional<byte[]> takeChallenge(UUID userId, UUID loginChallengeId, Purpose purpose, Instant now) {
        record Taken(byte[] challenge, Instant expires) {}
        return jdbc.sql("delete from webauthn_challenges where user_id = :u and purpose = :p"
                        + " and login_challenge_id is not distinct from cast(:l as uuid) returning challenge, expires_at")
                .param("u", userId).param("l", loginChallengeId).param("p", purpose.column())
                .query((rs, i) -> new Taken(rs.getBytes(1), rs.getTimestamp(2).toInstant())).optional()
                .filter(t -> t.expires().isAfter(now)).map(Taken::challenge);
    }

    private static Credential credential(ResultSet rs, int row) throws SQLException {
        Timestamp lastUsed = rs.getTimestamp(7);
        return new Credential(rs.getObject(1, UUID.class), rs.getBytes(2), rs.getBytes(3), rs.getLong(4),
                rs.getString(5), rs.getTimestamp(6).toInstant(), lastUsed == null ? null : lastUsed.toInstant());
    }
}
