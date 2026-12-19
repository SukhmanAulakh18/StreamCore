package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates a request as an API key ({@code Authorization: Bearer sc_...}) or as a console session cookie.
 * A bearer header is the only credential considered when present: a bad key never falls back to the cookie, which
 * is also why bearer requests are exempt from CSRF checks. Not a Spring bean on purpose, so Boot does not also
 * register it as a servlet filter; it is added to the security chain in {@link SecurityConfig}.
 */
final class AuthFilter extends OncePerRequestFilter {

    private final ApiKeyService apiKeys;
    private final SessionService sessions;
    private final UserRepository users;

    AuthFilter(ApiKeyService apiKeys, SessionService sessions, UserRepository users) {
        this.apiKeys = apiKeys;
        this.sessions = sessions;
        this.users = users;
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
            caller = apiKeys.authenticate(request.getHeader("Authorization").substring(7).strip());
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
