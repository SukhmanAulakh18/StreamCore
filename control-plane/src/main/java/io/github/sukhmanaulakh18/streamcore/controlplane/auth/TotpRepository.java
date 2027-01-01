package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.EnvelopeRow;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** TOTP secrets, recovery codes and pending logins. Identity tables: not under row-level security. */
@Repository
public class TotpRepository {

    /** Either envelope may be null: no second factor yet, or no enrolment waiting for its first code. */
    record Enrolment(byte[] secret, byte[] pending) {}

    private final JdbcClient jdbc;

    public TotpRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Enrolment> find(UUID userId) {
        return jdbc.sql("select secret_ciphertext, pending_ciphertext from user_totp where user_id = :u")
                .param("u", userId)
                .query((rs, i) -> new Enrolment(rs.getBytes(1), rs.getBytes(2))).optional();
    }

    public boolean isActive(UUID userId) {
        return jdbc.sql("select exists (select 1 from user_totp where user_id = :u and secret_ciphertext is not null)")
                .param("u", userId).query(Boolean.class).single();
    }

    void savePending(UUID userId, byte[] envelope, String keyId) {
        jdbc.sql("insert into user_totp (user_id, pending_ciphertext, pending_key_id) values (:u, :c, :k)"
                        + " on conflict (user_id) do update set pending_ciphertext = :c, pending_key_id = :k")
                .param("u", userId).param("c", envelope).param("k", keyId).update();
    }

    /** False when the pending enrolment changed in the meantime. */
    boolean activate(UUID userId, byte[] pending, long step, Instant now) {
        return jdbc.sql("update user_totp set secret_ciphertext = pending_ciphertext, secret_key_id = pending_key_id,"
                        + " pending_ciphertext = null, pending_key_id = null, last_step = :step, confirmed_at = :now"
                        + " where user_id = :u and pending_ciphertext = :pending")
                .param("u", userId).param("pending", pending).param("step", step).param("now", Timestamp.from(now))
                .update() > 0;
    }

    /** Uses up a time step: false when a code for it, or a later one, was already accepted. */
    boolean useStep(UUID userId, long step) {
        return jdbc.sql("update user_totp set last_step = :step where user_id = :u and last_step < :step")
                .param("u", userId).param("step", step).update() > 0;
    }

    /** Turns the second factor off: the user's passkeys go with it (ADR-0037). */
    void delete(UUID userId) {
        jdbc.sql("delete from webauthn_challenges where user_id = :u").param("u", userId).update();
        jdbc.sql("delete from webauthn_credentials where user_id = :u").param("u", userId).update();
        jdbc.sql("delete from totp_recovery_codes where user_id = :u").param("u", userId).update();
        jdbc.sql("delete from user_totp where user_id = :u").param("u", userId).update();
        jdbc.sql("delete from login_challenges where user_id = :u").param("u", userId).update();
    }

    /** Holds the row against a concurrent turn-off until the transaction ends; false when the factor is off. */
    boolean lockActive(UUID userId) {
        return jdbc.sql("select user_id from user_totp where user_id = :u and secret_ciphertext is not null for update")
                .param("u", userId).query(UUID.class).optional().isPresent();
    }

    void replaceRecoveryCodes(UUID userId, List<byte[]> hashes) {
        jdbc.sql("delete from totp_recovery_codes where user_id = :u").param("u", userId).update();
        for (byte[] hash : hashes) {
            jdbc.sql("insert into totp_recovery_codes (user_id, code_hash) values (:u, :h)")
                    .param("u", userId).param("h", hash).update();
        }
    }

    List<byte[]> recoveryHashes(UUID userId) {
        return jdbc.sql("select code_hash from totp_recovery_codes where user_id = :u").param("u", userId)
                .query((rs, i) -> rs.getBytes(1)).list();
    }

    /** True for the one caller that removes it. */
    boolean useRecoveryCode(UUID userId, byte[] hash) {
        return jdbc.sql("delete from totp_recovery_codes where user_id = :u and code_hash = :h")
                .param("u", userId).param("h", hash).update() > 0;
    }

    void createChallenge(UUID id, UUID userId, Instant now, Instant expires) {
        jdbc.sql("delete from login_challenges where expires_at <= :now").param("now", Timestamp.from(now)).update();
        jdbc.sql("insert into login_challenges (id, user_id, expires_at) values (:id, :u, :e)")
                .param("id", id).param("u", userId).param("e", Timestamp.from(expires)).update();
    }

    Optional<UUID> challengeUser(UUID id) {
        return jdbc.sql("select user_id from login_challenges where id = :id").param("id", id)
                .query(UUID.class).optional();
    }

    /** Counts an attempt, atomically; returns its number, or empty when the pending login is expired or used up. */
    Optional<Integer> claimAttempt(UUID id, Instant now, int max) {
        return jdbc.sql("update login_challenges set attempts = attempts + 1"
                        + " where id = :id and attempts < :max and expires_at > :now returning attempts")
                .param("id", id).param("max", max).param("now", Timestamp.from(now))
                .query(Integer.class).optional();
    }

    void deleteChallenge(UUID id) {
        jdbc.sql("delete from login_challenges where id = :id").param("id", id).update();
    }

    /** Every stored envelope, keyed by user, for the keyring check and key rotation. */
    public List<EnvelopeRow> envelopes() {
        List<EnvelopeRow> rows = new ArrayList<>(jdbc.sql("select user_id, secret_ciphertext, secret_key_id"
                        + " from user_totp where secret_ciphertext is not null order by user_id")
                .query(TotpRepository::envelope).list());
        rows.addAll(jdbc.sql("select user_id, pending_ciphertext, pending_key_id"
                        + " from user_totp where pending_ciphertext is not null order by user_id")
                .query(TotpRepository::envelope).list());
        return rows;
    }

    public boolean replaceEnvelope(UUID userId, byte[] old, StoredCredentials replacement) {
        int changed = jdbc.sql("update user_totp set secret_ciphertext = :new, secret_key_id = :keyId"
                        + " where user_id = :u and secret_ciphertext = :old")
                .param("new", replacement.ciphertext()).param("keyId", replacement.keyId())
                .param("old", old).param("u", userId).update();
        changed += jdbc.sql("update user_totp set pending_ciphertext = :new, pending_key_id = :keyId"
                        + " where user_id = :u and pending_ciphertext = :old")
                .param("new", replacement.ciphertext()).param("keyId", replacement.keyId())
                .param("old", old).param("u", userId).update();
        return changed > 0;
    }

    private static EnvelopeRow envelope(ResultSet rs, int row) throws SQLException {
        return new EnvelopeRow(rs.getObject(1, UUID.class), rs.getBytes(2), rs.getString(3));
    }
}
