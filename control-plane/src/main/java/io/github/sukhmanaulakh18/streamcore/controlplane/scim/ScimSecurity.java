package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.LoginRateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code /scim/**} has its own filter chain: the only credential is a SCIM token. No session, API key or personal
 * access token is read, so there is nothing ambient for CSRF to protect; and the SCIM token is unknown to the other
 * chain.
 */
@Configuration
class ScimSecurity {

    @Bean
    @Order(1)
    SecurityFilterChain scimFilterChain(HttpSecurity http, ScimTokenService tokens, ScimRateLimiter rateLimiter,
            LoginRateLimiter loginLimiter, ScimResponses responses) {
        http.securityMatcher("/scim/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(a -> a.anyRequest().authenticated())
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) -> {
                    response.setHeader("WWW-Authenticate", "Bearer");
                    responses.write(response, 401, null, "A valid SCIM token is required.");
                }))
                .addFilterBefore(new TokenFilter(tokens, rateLimiter, loginLimiter, responses), AuthorizationFilter.class);
        return http.build();
    }

    /** Not a Spring bean, so Boot does not also register it as a servlet filter. */
    private static final class TokenFilter extends OncePerRequestFilter {

        private final ScimTokenService tokens;
        private final ScimRateLimiter rateLimiter;
        private final LoginRateLimiter loginLimiter;
        private final ScimResponses responses;

        TokenFilter(ScimTokenService tokens, ScimRateLimiter rateLimiter, LoginRateLimiter loginLimiter,
                ScimResponses responses) {
            this.tokens = tokens;
            this.rateLimiter = rateLimiter;
            this.loginLimiter = loginLimiter;
            this.responses = responses;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            response.setHeader("Cache-Control", "no-store");
            String header = request.getHeader("Authorization");
            if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String address = request.getRemoteAddr();
                Optional<Duration> blocked = loginLimiter.bearerBlockedFor(address);
                if (blocked.isPresent()) {
                    tooMany(response, Math.max(1, blocked.get().toSeconds()));
                    return;
                }
                Optional<ScimPrincipal> principal = tokens.authenticate(header.substring(7).strip());
                if (principal.isEmpty()) {
                    loginLimiter.recordBearerFailure(address);
                } else {
                    long wait = rateLimiter.acquire(principal.get().tokenId());
                    if (wait > 0) {
                        tooMany(response, wait);
                        return;
                    }
                    SecurityContext context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(
                            UsernamePasswordAuthenticationToken.authenticated(principal.get(), null, List.of()));
                    SecurityContextHolder.setContext(context);
                }
            }
            chain.doFilter(request, response);
        }

        private void tooMany(HttpServletResponse response, long seconds) throws IOException {
            response.setHeader("Retry-After", Long.toString(seconds));
            responses.write(response, 429, null, "Too many requests. Try again later.");
        }
    }
}
