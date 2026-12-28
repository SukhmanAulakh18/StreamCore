package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.LoginRateLimiter;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.ProblemWriter;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SessionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.Serializable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Wires Spring Security's {@code oauth2Login} (authorization code, PKCE, state, nonce, ID token validation) to our own
 * session: a successful login starts the same server-side session as a password login, and nothing of the provider's
 * tokens is kept.
 */
@Component
public class OidcLogin {

    private static final Logger log = LoggerFactory.getLogger(OidcLogin.class);
    private static final String AUTHORIZATION = "/oauth2/authorization";
    private static final String CALLBACK = "/login/oauth2/code/";
    private static final String LINK = "sc.oidc.link";
    private static final Duration LINK_TTL = Duration.ofMinutes(5);
    /** A session that only holds a pending authorization request. */
    private static final int PENDING_SECONDS = 600;
    private static final Pattern ERROR_CODE = Pattern.compile("[a-z_]{1,64}");

    /** A signed-in user's wish to link a provider, carried by one authorization request. */
    private record LinkIntent(UUID userId, String providerId, Instant expires) implements Serializable {}

    private final OidcProviders providers;
    private final SsoService sso;
    private final SessionService sessions;
    private final LoginRateLimiter limiter;
    private final CookieCsrfTokenRepository csrf;
    private final Clock clock;
    private final ProblemWriter problems;

    public OidcLogin(OidcProviders providers, SsoService sso, SessionService sessions, LoginRateLimiter limiter,
            CookieCsrfTokenRepository csrf, Clock clock,
            ProblemWriter problems) {
        this.problems = problems;
        this.providers = providers;
        this.sso = sso;
        this.sessions = sessions;
        this.limiter = limiter;
        this.csrf = csrf;
        this.clock = clock;
    }

    /** Remembers that the next authorization request of this session links the provider; returns where to send the browser. */
    public String startLink(HttpServletRequest request, UUID userId, String providerId) {
        request.getSession(true).setAttribute(LINK, new LinkIntent(userId, providerId, clock.instant().plus(LINK_TTL)));
        return request.getContextPath() + AUTHORIZATION + "/" + providerId;
    }

    /** Does nothing without providers, so those paths stay what they were. */
    public void configure(HttpSecurity http) {
        if (!providers.enabled()) {
            return;
        }
        var requests = new Requests();
        http.oauth2Login(o -> o
                .clientRegistrationRepository(providers::registration)
                .authorizedClientRepository(new NoTokens())
                // Also stops Spring Security generating a login page over the console's /login.
                .loginPage("/login")
                .authorizationEndpoint(a -> a.authorizationRequestResolver(resolver()).authorizationRequestRepository(requests))
                .successHandler(this::succeeded)
                .failureHandler((request, response, e) -> {
                    String code = e instanceof OAuth2AuthenticationException oauth ? oauth.getError().getErrorCode() : null;
                    refuse(request, response, providerOf(request), SsoRefusal.Reason.FAILED, linkOf(request),
                            code != null && ERROR_CODE.matcher(code).matches() ? code : "error");
                }));
        http.addFilterBefore(new Guard(), OAuth2AuthorizationRequestRedirectFilter.class);
    }

    private OAuth2AuthorizationRequestResolver resolver() {
        var defaults = new DefaultOAuth2AuthorizationRequestResolver(providers::registration, AUTHORIZATION);
        return new OAuth2AuthorizationRequestResolver() {
            @Override
            public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
                return withLink(request, defaults.resolve(request));
            }

            @Override
            public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String registrationId) {
                return withLink(request, defaults.resolve(request, registrationId));
            }
        };
    }

    /** Moves a pending link intent into the request it belongs to, so it applies to that one round trip. */
    private OAuth2AuthorizationRequest withLink(HttpServletRequest request, OAuth2AuthorizationRequest resolved) {
        HttpSession session = request.getSession(false);
        if (resolved == null || session == null || !(session.getAttribute(LINK) instanceof LinkIntent intent)) {
            return resolved;
        }
        session.removeAttribute(LINK);
        if (!intent.providerId().equals(resolved.getAttribute("registration_id")) || intent.expires().isBefore(clock.instant())) {
            return resolved;
        }
        return OAuth2AuthorizationRequest.from(resolved).attributes(a -> a.put(LINK, intent)).build();
    }

    private static LinkIntent linkOf(HttpServletRequest request) {
        return (LinkIntent) request.getAttribute(LINK);
    }

    private static String providerOf(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private void succeeded(HttpServletRequest request, HttpServletResponse response, Authentication authentication)
            throws IOException {
        SecurityContextHolder.clearContext();
        LinkIntent link = linkOf(request);
        String providerId = ((OAuth2AuthenticationToken) authentication).getAuthorizedClientRegistrationId();
        try {
            OidcProviders.Provider provider = providers.find(providerId)
                    .orElseThrow(() -> new SsoRefusal(SsoRefusal.Reason.FAILED));
            OidcUser user = (OidcUser) authentication.getPrincipal();
            var claims = new SsoService.Claims(user.getIdToken().getClaimAsString("iss"), user.getSubject(),
                    user.getEmail(), Boolean.TRUE.equals(user.getEmailVerified()),
                    user.getFullName() != null ? user.getFullName() : user.getPreferredUsername());
            if (link != null) {
                // Only the user who asked, still signed in.
                if (!sessions.userOf(request.getSession(false)).filter(link.userId()::equals).isPresent()) {
                    throw new SsoRefusal(SsoRefusal.Reason.FAILED);
                }
                sso.link(link.userId(), provider, claims, request.getRemoteAddr());
                response.sendRedirect(request.getContextPath() + "/account?sso=linked");
                return;
            }
            UserRepository.Account account = sso.signIn(provider, claims, request.getRemoteAddr());
            sessions.start(request, account.id(), SessionService.OIDC_PREFIX + provider.id());
            Cookie[] cookies = request.getCookies();
            if (cookies != null && Arrays.stream(cookies).anyMatch(c -> "XSRF-TOKEN".equals(c.getName()))) {
                csrf.saveToken(csrf.generateToken(request), request, response);
            }
            response.sendRedirect(request.getContextPath() + "/");
        } catch (SsoRefusal e) {
            refuse(request, response, providerId, e, link);
        } catch (RuntimeException e) {
            log.error("Single sign-on with provider {} failed after authentication", providerId, e);
            refuse(request, response, providerId, new SsoRefusal(SsoRefusal.Reason.FAILED), link);
        }
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response, String providerId, SsoRefusal refusal,
            LinkIntent link) throws IOException {
        answer(request, response, providerId, refusal.code(), link, refusal.code());
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response, String providerId, SsoRefusal.Reason reason,
            LinkIntent link, String audited) throws IOException {
        answer(request, response, providerId, new SsoRefusal(reason).code(), link, audited);
    }

    private void answer(HttpServletRequest request, HttpServletResponse response, String providerId, String code,
            LinkIntent link, String audited) throws IOException {
        limiter.recordAddressFailure(request.getRemoteAddr());
        // The path segment is the browser's: record it only when it names a provider.
        String provider = providers.find(providerId).map(OidcProviders.Provider::id).orElse("unknown");
        log.warn("Single sign-on with provider {} refused: {}", provider, audited);
        sso.recordRefusal(provider, link == null ? null : link.userId(), audited, request.getRemoteAddr());
        response.sendRedirect(request.getContextPath() + (link == null ? "/login" : "/account") + "?sso=" + code);
    }

    /** Limits starts per address, refuses a blocked address at the callback, and answers a provider that cannot be reached without a 500. */
    private final class Guard extends OncePerRequestFilter {
        private final RequestMatcher callback = PathPatternRequestMatcher.withDefaults().matcher(CALLBACK + "{id}");
        private final PathPatternRequestMatcher authorization = PathPatternRequestMatcher.withDefaults()
                .matcher(AUTHORIZATION + "/{id}");

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // The matchers Spring Security's own filters use, so an encoded path cannot slip past.
            if (callback.matches(request) && limiter.addressBlockedFor(request.getRemoteAddr()).isPresent()) {
                response.sendRedirect(request.getContextPath() + "/login?sso=rate_limited");
                return;
            }
            var start = authorization.matcher(request);
            if (start.isMatch()) {
                Optional<Duration> wait = limiter.countSsoStart(request.getRemoteAddr());
                if (wait.isPresent()) {
                    response.setHeader("Retry-After", Long.toString(Math.max(1, wait.get().toSeconds())));
                    problems.write(request, response, 429, "too-many-requests", "Too many requests",
                            "Too many sign-in attempts from this address. Try again later.");
                    return;
                }
                if (providers.registration(start.getVariables().get("id")) == null) {
                    response.sendRedirect(request.getContextPath() + "/login?sso=unavailable");
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }

    private static final class Requests implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {
        private final HttpSessionOAuth2AuthorizationRequestRepository session = new HttpSessionOAuth2AuthorizationRequestRepository();

        @Override
        public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
            return session.loadAuthorizationRequest(request);
        }

        @Override
        public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorization, HttpServletRequest request,
                HttpServletResponse response) {
            session.saveAuthorizationRequest(authorization, request, response);
            HttpSession s = request.getSession(false);
            if (authorization != null && s != null && s.isNew()) {
                s.setMaxInactiveInterval(PENDING_SECONDS);
            }
        }

        @Override
        public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request, HttpServletResponse response) {
            OAuth2AuthorizationRequest removed = session.removeAuthorizationRequest(request, response);
            if (removed != null) {
                request.setAttribute(LINK, removed.getAttribute(LINK));
            }
            return removed;
        }
    }

    /** The console never calls the provider on the user's behalf, so access and refresh tokens are dropped. */
    private static final class NoTokens implements OAuth2AuthorizedClientRepository {
        @Override
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String registrationId, Authentication principal,
                HttpServletRequest request) {
            return null;
        }

        @Override
        public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal, HttpServletRequest request,
                HttpServletResponse response) {
            // Deliberately nothing.
        }

        @Override
        public void removeAuthorizedClient(String registrationId, Authentication principal, HttpServletRequest request,
                HttpServletResponse response) {
            // Nothing is stored.
        }
    }
}
