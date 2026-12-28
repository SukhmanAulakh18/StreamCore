package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Ends every session and pending login of a user in the caller's transaction, so it commits or rolls back with the
 * change that requires it. Plain SQL, because the operator command runs without the session repository.
 */
final class Sessions {

    private Sessions() {}

    static void deleteAll(JdbcClient jdbc, UUID userId) {
        jdbc.sql("delete from spring_session where principal_name = :u").param("u", userId.toString()).update();
        jdbc.sql("delete from login_challenges where user_id = :u").param("u", userId).update();
    }
}
