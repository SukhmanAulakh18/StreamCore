package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates a request as a personal access token ({@code Authorization: Bearer sct_...}), an API key
 * ({@code Bearer sc_...}) or a console session cookie. A request with both an access token and the cookie is refused.
 * A bearer header is the only credential considered when present: a bad key never falls back to the cookie, which
 * is also why bearer requests are exempt from CSRF checks. Not a Spring bean on purpose, so Boot does not also
 * register it as a servlet filter; it is added to the security chain in {@link SecurityConfig}.
 */
final class AuthFilter extends OncePerRequestFilter {

    private final ApiKeyService apiKeys;
    private final SessionService sessions;
    private final UserRepository users;
    private final AccessTokenService accessTokens;
    private final LoginRateLimiter limiter;
    private final ProblemWriter problems;

    AuthFilter(ApiKeyService apiKeys, AccessTokenService accessTokens, SessionService sessions, UserRepository users,
            LoginRateLimiter limiter, ProblemWriter problems) {
        this.apiKeys = apiKeys;
        this.accessTokens = accessTokens;
        this.limiter = limiter;
        this.problems = problems;
        this.sessions = sessions;
        this.users = users;
    }

    private static boolean hasSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SecurityConfig.SESSION_COOKIE.equals(c.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The MCP endpoint takes bearer credentials only: the session cookie is never read for it. */
    static boolean isMcp(HttpServletRequest request) {
        return request.getRequestURI().equals(request.getContextPath() + "/mcp");
    }

    static boolean hasBearer(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<? extends Caller> caller;
        if (hasBearer(request)) {
            String address = request.getRemoteAddr();
            Optional<Duration> wait = limiter.bearerBlockedFor(address);
            if (wait.isPresent()) {
                response.setHeader("Retry-After", Long.toString(Math.max(1, wait.get().toSeconds())));
                problems.write(request, response, 429, "too-many-requests", "Too many requests",
                        "Too many failed credentials from this address. Try again later.");
                return;
            }
            String credential = request.getHeader("Authorization").substring(7).strip();
            boolean personal = credential.startsWith(AccessTokens.PREFIX);
            if (personal && hasSessionCookie(request)) {
                // API keys keep their older rule (the header wins, the cookie is ignored).
                problems.write(request, response, 400, "bad-request", "Bad request",
                        "Send either a session cookie or an access token, not both.");
                return;
            }
            caller = personal ? accessTokens.authenticate(credential) : apiKeys.authenticate(credential);
            if (caller.isEmpty()) {
                limiter.recordBearerFailure(address);
                if (personal) {
                    // Refused here, also on public routes: a bad token is never silently ignored.
                    if (isMcp(request)) {
                        response.setHeader("WWW-Authenticate", "Bearer");
                    }
                    problems.write(request, response, 401, "unauthorized", "Unauthorized",
                            "Authentication is required or the credentials are not valid.");
                    return;
                }
            }
        } else if (isMcp(request)) {
            caller = Optional.empty();
        } else {
            caller = sessions.userOf(request.getSession(false)).flatMap(this::user);
        }
        caller.ifPresent(c -> {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new CallerAuthentication(c));
            SecurityContextHolder.setContext(context);
        });
        chain.doFilter(request, response);
    }

    private Optional<Caller.User> user(UUID id) {
        return users.findById(id).map(a -> new Caller.User(a.id(), a.email(), a.displayName()));
    }
}
