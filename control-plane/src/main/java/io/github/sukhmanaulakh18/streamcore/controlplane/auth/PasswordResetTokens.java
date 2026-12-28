package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeys;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The stored side of a password reset link: the database holds only the SHA-256 of a token. */
final class PasswordResetTokens {

    static final Duration TTL = Duration.ofMinutes(30);

    private final JdbcClient jdbc;

    PasswordResetTokens(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A new token for the user; any earlier one stops working. */
    String issue(UUID userId, Instant now) {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        jdbc.sql("delete from password_reset_tokens where user_id = :u or expires_at <= :now")
                .param("u", userId).param("now", Timestamp.from(now)).update();
        jdbc.sql("insert into password_reset_tokens (token_hash, user_id, expires_at) values (:h, :u, :e)")
                .param("h", hash(token)).param("u", userId).param("e", Timestamp.from(now.plus(TTL))).update();
        return token;
    }

    Optional<UUID> userOf(String token, Instant now) {
        return jdbc.sql("select user_id from password_reset_tokens"
                        + " where token_hash = :h and used_at is null and expires_at > :now")
                .param("h", hash(token)).param("now", Timestamp.from(now))
                .query((rs, i) -> rs.getObject("user_id", UUID.class)).optional();
    }

    /** Marks the token used. False when it was used or ran out in the meantime, so it works only once. */
    boolean consume(String token, Instant now) {
        return jdbc.sql("update password_reset_tokens set used_at = :now"
                        + " where token_hash = :h and used_at is null and expires_at > :now")
                .param("h", hash(token)).param("now", Timestamp.from(now)).update() == 1;
    }

    private static byte[] hash(String token) {
        return ApiKeys.sha256(token.getBytes(StandardCharsets.UTF_8));
    }
}
