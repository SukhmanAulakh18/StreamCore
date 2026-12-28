package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.InviteRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.InviteService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeys;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Registration, login and password change (ADR-0016). The web layer owns cookies; this owns the rules. */
@Service
public class AuthService {

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final UserRepository users;
    private final PasswordService passwords;
    private final LoginRateLimiter limiter;
    private final InviteRepository invites;
    private final InviteService inviteService;
    private final WorkspaceRepository workspaces;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final JdbcClient jdbc;
    private final StreamcoreProperties properties;
    private final AccessTokenService accessTokens;

    public AuthService(UserRepository users, PasswordService passwords, LoginRateLimiter limiter, InviteRepository invites,
            InviteService inviteService, WorkspaceRepository workspaces, WorkspaceTx tx, AuditLog audit, JdbcClient jdbc,
            StreamcoreProperties properties, Clock clock, AccessTokenService accessTokens, TotpRepository secondFactors) {
        this.secondFactors = secondFactors;
        this.accessTokens = accessTokens;
        this.users = users;
        this.passwords = passwords;
        this.limiter = limiter;
        this.invites = invites;
        this.inviteService = inviteService;
        this.workspaces = workspaces;
        this.tx = tx;
        this.audit = audit;
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    private final Clock clock;
    private final TotpRepository secondFactors;

    /** A right password: the account, and whether a second factor is still needed. */
    public record PasswordLogin(UserRepository.Account account, boolean secondFactorRequired) {}

    static String normalizeEmail(String email) {
        return email == null ? null : email.strip().toLowerCase(Locale.ROOT);
    }

    /** Whether the next registration needs the setup token: one is configured and no account exists yet. */
    public boolean setupTokenRequired() {
        return properties.auth().configuredSetupToken() != null && tx.inTransaction(() -> !users.anyExist());
    }

    /** Whether someone without an invite can register now: open mode, or no account exists yet. */
    public boolean registrationOpen() {
        return properties.auth().registration() == StreamcoreProperties.Auth.Registration.OPEN
                || tx.inTransaction(() -> !users.anyExist());
    }

    /**
     * The first account of an installation owns it, so with a configured setup token only someone who holds the token
     * can create it. Once any account exists the token is not looked at.
     */
    private void requireSetupToken(String given) {
        String expected = properties.auth().configuredSetupToken();
        if (expected == null || users.anyExist()) {
            return;
        }
        // Digests, so that the comparison takes the same time whatever the length of the guess.
        if (given == null || !MessageDigest.isEqual(sha256(expected), sha256(given.strip()))) {
            throw ApiException.forbidden("The setup token is missing or not correct.");
        }
    }

    private static byte[] sha256(String value) {
        return ApiKeys.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    public UserRepository.Account register(String emailInput, String password, String displayName, String inviteToken,
            String setupToken, String address) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        String email = normalizeEmail(emailInput);
        if (email == null || email.length() > 254 || !EMAIL.matcher(email).matches()) {
            errors.add(new ApiException.FieldError("email", "Must be an email address of at most 254 characters."));
        }
        String name = displayName == null ? "" : displayName.strip();
        if (name.isEmpty() || name.length() > 100) {
            errors.add(new ApiException.FieldError("displayName", "Must be 1 to 100 characters."));
        }
        try {
            passwords.requireAcceptable("password", password);
        } catch (ApiException e) {
            errors.addAll(e.errors());
        }
        if (inviteToken != null && inviteToken.length() > 100) {
            errors.add(new ApiException.FieldError("inviteToken", "Must be at most 100 characters."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        reserveOrThrow(limiter.reserveRegistration(address));
        try {
            // Refuse closed registration and unknown invites before spending an Argon2 hash on the request.
            tx.inTransaction(() -> {
                requireSetupToken(setupToken);
                requireMayRegister(inviteToken);
                return null;
            });
            String hash = passwords.hash(password);
            return registerInTransaction(email, name, hash, inviteToken, setupToken);
        } catch (ApiException e) {
            limiter.recordRegistrationFailure(address);
            throw e;
        } finally {
            limiter.releaseRegistration(address);
        }
    }

    private InviteRepository.Open requireMayRegister(String inviteToken) {
        InviteRepository.Open invite = null;
        if (inviteToken != null && !inviteToken.isBlank()) {
            invite = invites.findOpenByHash(InviteService.hashToken(inviteToken), clock.instant())
                    .orElseThrow(() -> ApiException.notFound("Invite"));
        }
        boolean open = properties.auth().registration() == StreamcoreProperties.Auth.Registration.OPEN;
        if (invite == null && !open && users.anyExist()) {
            throw ApiException.forbidden("Registration is closed. Ask a workspace admin for an invite.");
        }
        return invite;
    }

    private UserRepository.Account registerInTransaction(String email, String name, String hash, String inviteToken,
            String setupToken) {
        return tx.inTransaction(() -> {
            // One registration at a time, so two simultaneous "first" accounts cannot both become owners.
            jdbc.sql("select pg_advisory_xact_lock(hashtextextended('register', 0))").query((rs, i) -> 1).single();
            // Again under the lock: "no account yet" is only certain here.
            requireSetupToken(setupToken);
            InviteRepository.Open invite = null;
            if (inviteToken != null && !inviteToken.isBlank()) {
                invite = invites.findOpenByHash(InviteService.hashToken(inviteToken), clock.instant())
                        .orElseThrow(() -> ApiException.notFound("Invite"));
            }
            boolean first = !users.anyExist();
            boolean open = properties.auth().registration() == StreamcoreProperties.Auth.Registration.OPEN;
            if (invite == null && !first && !open) {
                throw ApiException.forbidden("Registration is closed. Ask a workspace admin for an invite.");
            }
            UserRepository.Account account = users.insert(email, name, hash)
                    .orElseThrow(() -> ApiException.conflict("An account with this email already exists."));
            AuditActor actor = new AuditActor("user", account.id(), account.email());
            audit.append(null, actor, "auth.registered", account.id().toString(),
                    Map.of("via", invite != null ? "invite" : first ? "first_user" : "open"));
            if (invite != null) {
                inviteService.join(invite, account.id(), account.email());
            } else if (first) {
                for (UUID ws : workspaces.allIds()) {
                    workspaces.addMember(ws, account.id(), Role.OWNER.value());
                    audit.append(ws, actor, "member.joined", account.id().toString(),
                            Map.of("email", account.email(), "role", "owner", "reason", "first_user"));
                }
            }
            return account;
        });
    }

    /** Verifies credentials. Unknown email and wrong password are indistinguishable, including in time. */
    public PasswordLogin login(String emailInput, String password, String address) {
        String email = normalizeEmail(emailInput);
        if (email == null || email.isEmpty() || email.length() > 254 || password == null || password.length() > 128) {
            throw ApiException.validation("body", "email and password are required.");
        }
        reserveOrThrow(limiter.reserve(email, address));
        UserRepository.Account account;
        boolean ok;
        try {
            account = users.findByEmail(email).orElse(null);
            // An account made by single sign-on has no password, and answers like an unknown one.
            if (account == null || account.passwordHash() == null) {
                passwords.matchAgainstDummy(password);
                ok = false;
            } else {
                ok = passwords.matches(password, account.passwordHash());
            }
            if (!ok) {
                limiter.recordFailure(email, address);
            }
        } finally {
            limiter.release(email, address);
        }
        if (!ok) {
            tx.inTransaction(() -> {
                audit.append(null, new AuditActor("user", null, email), "auth.login_failed", null, Map.of("ip", address));
                return null;
            });
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid-credentials", "Unauthorized",
                    "Wrong email or password.", List.of());
        }
        if (secondFactors.isActive(account.id())) {
            // Not a login yet: the failure count stays, or each password entry would give an attacker fresh code guesses.
            return new PasswordLogin(account, true);
        }
        limiter.clearEmail(email);
        tx.inTransaction(() -> {
            audit.append(null, new AuditActor("user", account.id(), account.email()), "auth.login", null, Map.of("ip", address));
            return null;
        });
        return new PasswordLogin(account, false);
    }

    public void recordLogout(Caller.User user) {
        tx.inTransaction(() -> {
            audit.append(null, "auth.logout", null, Map.of());
            return null;
        });
    }

    /**
     * Changes the password. A wrong current password is a 400 on {@code currentPassword} (401 would mean the session is
     * invalid) and counts as a failed login for the user's email.
     */
    public void changePassword(Caller.User user, String current, String next, String address) {
        if (current == null || current.length() > 128) {
            throw ApiException.validation("currentPassword", "Is required.");
        }
        if (users.findById(user.id()).orElseThrow(ApiException::unauthorized).passwordHash() == null) {
            throw ApiException.validation("currentPassword", "This account signs in with single sign-on and has no password.");
        }
        requirePassword(user, current, address, "auth.password_change_failed");
        passwords.requireAcceptable("newPassword", next);
        String hash = passwords.hash(next);
        tx.inTransaction(() -> {
            users.updatePassword(user.id(), hash);
            audit.append(null, "auth.password_changed", null, Map.of());
            accessTokens.revokeForPasswordChange(user.id(),
                    workspaces.membershipsOf(user.id(), null, 10_000).stream().map(m -> m.workspace().id()).toList());
            return null;
        });
        limiter.clearEmail(user.email());
    }

    /** A wrong password is a 400 on {@code currentPassword}, rate limited and audited like a failed login. */
    private void requirePassword(Caller.User user, String current, String address, String failureAction) {
        reserveOrThrow(limiter.reserve(user.email(), address));
        boolean matches;
        try {
            UserRepository.Account account = users.findById(user.id()).orElseThrow(ApiException::unauthorized);
            matches = passwords.matches(current, account.passwordHash());
            if (!matches) {
                limiter.recordFailure(user.email(), address);
            }
        } finally {
            limiter.release(user.email(), address);
        }
        if (!matches) {
            tx.inTransaction(() -> {
                audit.append(null, failureAction, null, Map.of("ip", address));
                return null;
            });
            throw ApiException.validation("currentPassword", "Is not correct.");
        }
    }

    /**
     * Changes the display name, the email address or both; {@code null} leaves a field alone. A new address needs the
     * current password, so accounts without one (single sign-on) cannot change it, and neither can a user an identity
     * provider manages through SCIM (ADR-0029). Returns whether the address changed, in which case the caller ends the
     * user's other sessions.
     */
    public boolean updateAccount(Caller.User user, String displayName, String emailInput, String current,
            String address) {
        UserRepository.Account account = users.findById(user.id()).orElseThrow(ApiException::unauthorized);
        List<ApiException.FieldError> errors = new ArrayList<>();
        String name = displayName == null ? null : displayName.strip();
        if (name != null && (name.isEmpty() || name.length() > 100)) {
            errors.add(new ApiException.FieldError("displayName", "Must be 1 to 100 characters."));
        }
        String email = normalizeEmail(emailInput);
        boolean changesEmail = email != null && !email.equals(account.email());
        if (changesEmail && (email.length() > 254 || !EMAIL.matcher(email).matches())) {
            errors.add(new ApiException.FieldError("email", "Must be an email address of at most 254 characters."));
        }
        if (displayName == null && emailInput == null) {
            errors.add(new ApiException.FieldError("displayName", "Give a display name, an email or both."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (changesEmail) {
            if (account.passwordHash() == null) {
                throw ApiException.validation("email",
                        "This account signs in with single sign-on and has no password, so its email cannot be changed.");
            }
            if (current == null || current.isEmpty() || current.length() > 128) {
                throw ApiException.validation("currentPassword", "Is required to change the email.");
            }
            requirePassword(user, current, address, "auth.email_change_failed");
            if (provisionedByScim(user.id())) {
                throw ApiException.forbidden("Your identity provider manages this account (SCIM); change the email there.");
            }
        }
        tx.inTransaction(() -> {
            if (name != null) {
                users.updateDisplayName(user.id(), name);
            }
            if (changesEmail) {
                try {
                    users.updateEmail(user.id(), email);
                } catch (DuplicateKeyException e) {
                    throw ApiException.conflict("An account with this email already exists.");
                }
                // A reset link was made for the account as it was.
                jdbc.sql("delete from password_reset_tokens where user_id = :u").param("u", user.id()).update();
                audit.append(null, "auth.email_changed", user.id().toString(),
                        Map.of("from", account.email(), "to", email));
            }
            return null;
        });
        if (changesEmail) {
            limiter.clearEmail(account.email());
        }
        return changesEmail;
    }

    /** In any workspace, whether or not the user is still a member of it. */
    private boolean provisionedByScim(UUID userId) {
        return tx.inTransaction(() -> workspaces.allIds().stream().anyMatch(ws -> {
            WorkspaceTx.setWorkspace(jdbc, ws);
            return jdbc.sql("select exists (select 1 from scim_users where workspace_id = :ws and user_id = :u)")
                    .param("ws", ws).param("u", userId).query(Boolean.class).single();
        }));
    }

    private static void reserveOrThrow(java.util.Optional<java.time.Duration> refused) {
        refused.ifPresent(wait -> {
            throw ApiException.tooManyRequests(Math.max(1, (wait.toMillis() + 999) / 1000));
        });
    }
}
