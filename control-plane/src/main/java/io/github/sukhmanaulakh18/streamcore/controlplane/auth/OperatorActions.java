package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

/**
 * What an installation operator may do to any account, from the host only (the {@code operator} command). Not a bean:
 * nothing reachable over the network can call it.
 */
public final class OperatorActions {

    private final UserRepository users;
    private final TotpRepository secondFactors;
    private final PasswordResetTokens tokens;
    private final JdbcClient jdbc;
    private final TransactionOperations tx;
    private final AuditLog audit;
    private final Clock clock;

    public OperatorActions(JdbcClient jdbc, TransactionOperations tx, AuditLog audit, Clock clock) {
        this.users = new UserRepository(jdbc);
        this.secondFactors = new TotpRepository(jdbc);
        this.tokens = new PasswordResetTokens(jdbc);
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    /** Turns the second factor off, deletes its recovery codes and ends the user's sessions. */
    public void resetSecondFactor(String email, String by) {
        tx.executeWithoutResult(status -> {
            UserRepository.Account account = account(email);
            if (!secondFactors.isActive(account.id())) {
                throw new IllegalArgumentException(account.email() + " has no second factor. Nothing was changed.");
            }
            secondFactors.delete(account.id());
            Sessions.deleteAll(jdbc, account.id());
            record("auth.second_factor_reset", account, by);
        });
    }

    /** A link that sets a new password, once, within 30 minutes. */
    public String passwordResetLink(String email, String by, String baseUrl) {
        return tx.execute(status -> {
            UserRepository.Account account = account(email);
            if (account.passwordHash() == null) {
                throw new IllegalArgumentException(
                        account.email() + " signs in with single sign-on and has no password to reset.");
            }
            String token = tokens.issue(account.id(), clock.instant());
            record("auth.password_reset_link_created", account, by);
            // In the fragment, so the token is never sent to a server or written to an access log.
            return baseUrl.replaceAll("/+$", "") + "/reset-password#token=" + token;
        });
    }

    private UserRepository.Account account(String email) {
        return users.findByEmail(email.strip().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new IllegalArgumentException("No account has that email."));
    }

    private void record(String action, UserRepository.Account account, String by) {
        audit.append(null, AuditActor.system("operator:" + by), action, account.id().toString(),
                Map.of("email", account.email(), "by", by));
    }
}
