package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Component;

/** Console sessions (ADR-0016): opaque id in the SC_SESSION cookie, state in PostgreSQL via Spring Session JDBC. */
@Component
public class SessionService {

    static final String USER_ID = "sc.userId";
    private static final String METHOD = "sc.authMethod";

    /** How a session was established: {@value #PASSWORD}, or this prefix and a single sign-on provider id. */
    public static final String PASSWORD = "password";
    public static final String OIDC_PREFIX = "oidc:";
    private static final String MFA = "sc.mfa";
    private static final String CHALLENGE = "sc.loginChallenge";

    /** The second factor behind a session: none, a TOTP or recovery code, or left to the identity provider. */
    public static final String NONE = "none";
    public static final String TOTP = "totp";
    public static final String RECOVERY = "recovery";
    public static final String PASSKEY = "passkey";
    public static final String SSO = "sso";

    private final FindByIndexNameSessionRepository<? extends Session> repository;
    private final StreamcoreProperties.Auth.Session settings;
    private final Clock clock;

    public SessionService(FindByIndexNameSessionRepository<? extends Session> repository, StreamcoreProperties properties,
            Clock clock) {
        this.repository = repository;
        this.settings = properties.auth().session();
        this.clock = clock;
    }

    /** Starts a session for the user, always with a new id (an old session of this browser is dropped). */
    public void start(HttpServletRequest request, UUID userId, String method) {
        start(request, userId, method, method.startsWith(OIDC_PREFIX) ? SSO : NONE);
    }

    public void start(HttpServletRequest request, UUID userId, String method, String mfa) {
        HttpSession session = fresh(request, userId, settings.idleTimeout());
        session.setAttribute(USER_ID, userId.toString());
        session.setAttribute(METHOD, method);
        session.setAttribute(MFA, mfa);
    }

    /**
     * A session that signs nobody in: it only binds a pending login to this browser. It is indexed under the user, so
     * {@link #deleteOthers} (a password change) ends pending logins too.
     */
    public void startPending(HttpServletRequest request, UUID userId, UUID challengeId, Duration ttl) {
        fresh(request, userId, ttl).setAttribute(CHALLENGE, challengeId.toString());
    }

    public Optional<UUID> pendingChallenge(HttpSession session) {
        return session != null && session.getAttribute(CHALLENGE) instanceof String s
                ? Optional.of(UUID.fromString(s)) : Optional.empty();
    }

    private HttpSession fresh(HttpServletRequest request, UUID userId, Duration idle) {
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setMaxInactiveInterval((int) idle.toSeconds());
        session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, userId.toString());
        return session;
    }

    public String mfaOf(HttpSession session) {
        return session != null && session.getAttribute(MFA) instanceof String s ? s : NONE;
    }

    public void setMfa(HttpSession session, String mfa) {
        if (session != null) {
            session.setAttribute(MFA, mfa);
        }
    }

    /** After the factor is turned off. A single sign-on session keeps relying on its provider. */
    public void clearMfa(HttpSession session) {
        setMfa(session, methodOf(session).startsWith(OIDC_PREFIX) ? SSO : NONE);
    }

    /** A session from before methods were recorded was a password login. */
    public String methodOf(HttpSession session) {
        return session != null && session.getAttribute(METHOD) instanceof String s ? s : PASSWORD;
    }

    /** The user of a session, unless it is absent or past its absolute lifetime (then it is deleted). */
    public Optional<UUID> userOf(HttpSession session) {
        if (session == null) {
            return Optional.empty();
        }
        try {
            Instant created = Instant.ofEpochMilli(session.getCreationTime());
            if (created.plus(settings.absoluteTimeout()).isBefore(clock.instant())) {
                session.invalidate();
                return Optional.empty();
            }
            Object id = session.getAttribute(USER_ID);
            return id instanceof String s ? Optional.of(UUID.fromString(s)) : Optional.empty();
        } catch (IllegalStateException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Deletes every session of the user except {@code keepSessionId}. */
    public int deleteOthers(UUID userId, String keepSessionId) {
        Map<String, ? extends Session> sessions = repository.findByPrincipalName(userId.toString());
        int n = 0;
        for (String id : sessions.keySet()) {
            if (!id.equals(keepSessionId)) {
                repository.deleteById(id);
                n++;
            }
        }
        return n;
    }

    public Duration idleTimeout() {
        return settings.idleTimeout();
    }
}
