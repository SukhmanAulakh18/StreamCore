package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeyService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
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
 * Spring Security 7 configuration (ADR-0016). Public: health, register, login, setup status, invite lookup and every non-API GET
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
            SessionService sessions, UserRepository users, ProblemWriter problems) {
        http
                .csrf(csrf -> csrf.spa().csrfTokenRepository(csrfTokenRepository)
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
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/invites/*", "/api/v1/auth/setup").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .requestMatchers(HttpMethod.GET, "/**").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, ex) -> problems.write(request, response, 401,
                                "unauthorized", "Unauthorized", "Authentication is required or the credentials are not valid."))
                        .accessDeniedHandler((request, response, ex) -> problems.write(request, response, 403,
                                "forbidden", "Forbidden", ex instanceof CsrfException
                                        ? "The CSRF token is missing or wrong. Send the XSRF-TOKEN cookie value in the X-XSRF-TOKEN header."
                                        : "Access is denied.")))
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
                .addFilterBefore(new AuthFilter(apiKeys, sessions, users), AuthorizationFilter.class);
        return http.build();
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
        if (AuthFilter.hasBearer(request)) {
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
