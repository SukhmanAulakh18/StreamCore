package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.token.AccessTokenService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.OidcLogin;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * Spring Security 7 configuration (ADR-0016). Public: health, register, login, setup status, single sign-on (ADR-0029), invite lookup and every non-API GET
 * (console files). All other /api requests need a session or an API key; failures are RFC 9457 problems, never
 * redirects. Cookie-authenticated mutations need the CSRF header; bearer requests and login/register do not.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    static final String SESSION_COOKIE = "SC_SESSION";

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    CookieSerializer cookieSerializer(StreamcoreProperties properties) {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName(SESSION_COOKIE);
        serializer.setUseHttpOnlyCookie(true);
        serializer.setSameSite("Lax");
        serializer.setUseSecureCookie(properties.auth().secureCookie());
        serializer.setCookiePath("/");
        return serializer;
    }

    @Bean
    CookieCsrfTokenRepository csrfTokenRepository(StreamcoreProperties properties) {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookiePath("/");
        repository.setCookieCustomizer(c -> c.sameSite("Lax").secure(properties.auth().secureCookie()));
        return repository;
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, CookieCsrfTokenRepository csrfTokenRepository, ApiKeyService apiKeys,
            SessionService sessions, UserRepository users, ProblemWriter problems,
            AccessTokenService accessTokens, LoginRateLimiter limiter, OidcLogin oidcLogin) {
        http
                .csrf(csrf -> csrf.spa().csrfTokenRepository(notForBearer(csrfTokenRepository))
                        .requireCsrfProtectionMatcher(SecurityConfig::needsCsrfCheck))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .anonymous(Customizer.withDefaults())
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/health/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login",
                                "/api/v1/auth/login/totp", "/api/v1/auth/login/passkey/options",
                                "/api/v1/auth/login/passkey", "/api/v1/auth/password-reset").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/invites/*", "/api/v1/auth/setup", "/api/v1/auth/providers").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        // MCP (ADR-0028): personal access tokens only, so neither a browser session nor a CI key.
                        .requestMatchers("/mcp").access((authentication, context) -> new AuthorizationDecision(
                                authentication.get() instanceof CallerAuthentication ca
                                        && ca.caller() instanceof Caller.Token))
                        .requestMatchers(HttpMethod.GET, "/**").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, ex) -> {
                            if (AuthFilter.isMcp(request)) {
                                response.setHeader("WWW-Authenticate", "Bearer");
                            }
                            problems.write(request, response, 401, "unauthorized", "Unauthorized",
                                    "Authentication is required or the credentials are not valid.");
                        })
                        .accessDeniedHandler((request, response, ex) -> problems.write(request, response, 403,
                                "forbidden", "Forbidden", ex instanceof CsrfException
                                        ? "The CSRF token is missing or wrong. Send the XSRF-TOKEN cookie value in the X-XSRF-TOKEN header."
                                        : "Access is denied.")))
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
                .addFilterBefore(new AuthFilter(apiKeys, accessTokens, sessions, users, limiter, problems), AuthorizationFilter.class);
        oidcLogin.configure(http);
        return http.build();
    }

    /** A bearer request gets no CSRF cookie: it never uses one, and a token client should receive no cookies. */
    private static CsrfTokenRepository notForBearer(CsrfTokenRepository cookies) {
        return new CsrfTokenRepository() {
            @Override
            public CsrfToken generateToken(HttpServletRequest request) {
                return cookies.generateToken(request);
            }

            @Override
            public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
                if (!AuthFilter.hasBearer(request)) {
                    cookies.saveToken(token, request, response);
                }
            }

            @Override
            public CsrfToken loadToken(HttpServletRequest request) {
                return cookies.loadToken(request);
            }
        };
    }

    /**
     * CSRF protects ambient cookie credentials, so it applies to mutations that carry the session cookie. Bearer
     * requests never use the cookie; login and register authenticate with the body, not with a cookie.
     */
    static boolean needsCsrfCheck(HttpServletRequest request) {
        String method = request.getMethod();
        if (method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS") || method.equals("TRACE")) {
            return false;
        }
        // /mcp never reads the cookie (bearer only), so a cookie-only request gets 401, not a CSRF 403.
        if (AuthFilter.hasBearer(request) || AuthFilter.isMcp(request)) {
            return false;
        }
        String path = request.getRequestURI();
        if (method.equals("POST") && (path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/register"))) {
            return false;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SESSION_COOKIE.equals(c.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

}
