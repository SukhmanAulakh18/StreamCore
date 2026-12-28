package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Sets a new password from a one-time link that {@link OperatorActions} printed on the host. */
@Service
public class PasswordResetService {

    private static final String BAD_LINK = "This reset link is not valid. It may have been used or have expired.";

    private final PasswordResetTokens tokens;
    private final UserRepository users;
    private final PasswordService passwords;
    private final LoginRateLimiter limiter;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final AccessTokenService accessTokens;
    private final WorkspaceRepository workspaces;

    public PasswordResetService(UserRepository users, PasswordService passwords, LoginRateLimiter limiter, WorkspaceTx tx,
            AuditLog audit, JdbcClient jdbc, Clock clock, AccessTokenService accessTokens, WorkspaceRepository workspaces) {
        this.accessTokens = accessTokens;
        this.workspaces = workspaces;
        this.tokens = new PasswordResetTokens(jdbc);
        this.users = users;
        this.passwords = passwords;
        this.limiter = limiter;
        this.tx = tx;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Uses the link: sets the password, ends every session and pending login of the user and revokes their access
     * tokens, as a password change does. Workspace API keys and the second factor are left as they are.
     */
    public void reset(String token, String newPassword, String address) {
        if (token == null || token.isBlank() || token.length() > 100) {
            throw ApiException.validation("token", BAD_LINK);
        }
        // A password that breaks the policy does not use up the link.
        passwords.requireAcceptable("newPassword", newPassword);
        limiter.reserveRegistration(address).ifPresent(wait -> {
            throw ApiException.tooManyRequests(Math.max(1, (wait.toMillis() + 999) / 1000));
        });
        try {
            UUID userId = tx.inTransaction(() -> tokens.userOf(token, clock.instant()).orElse(null));
            if (userId == null) {
                limiter.recordRegistrationFailure(address);
                throw ApiException.validation("token", BAD_LINK);
            }
            String hash = passwords.hash(newPassword);
            String email = tx.inTransaction(() -> {
                if (!tokens.consume(token, clock.instant())) {
                    throw ApiException.validation("token", BAD_LINK);
                }
                UserRepository.Account account = users.findById(userId).orElseThrow();
                users.updatePassword(userId, hash);
                Sessions.deleteAll(jdbc, userId);
                AuditActor actor = new AuditActor("user", userId, account.email());
                audit.append(null, actor, "auth.password_reset", userId.toString(), Map.of("ip", address));
                accessTokens.revokeForPasswordChange(userId,
                        workspaces.membershipsOf(userId, null, 10_000).stream().map(m -> m.workspace().id()).toList(),
                        actor);
                return account.email();
            });
            limiter.clearEmail(email);
        } finally {
            limiter.releaseRegistration(address);
        }
    }
}
