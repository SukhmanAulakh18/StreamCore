package io.github.sukhmanaulakh18.streamcore.controlplane;

import static io.github.sukhmanaulakh18.streamcore.controlplane.ProductionContainers.post;
import static io.github.sukhmanaulakh18.streamcore.controlplane.ProductionContainers.registration;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A valid production configuration starts, and the client address (audit log, login rate limit) comes from
 * {@code X-Forwarded-For} only when the connection is from the configured proxy (ADR-0024).
 */
class ProductionStartTest {

    private static final PostgreSQLContainer POSTGRES = ProductionContainers.postgres();
    private static final String SPOOFED = "203.0.113.50";

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopDatabase() {
        POSTGRES.stop();
    }

    /** The address in the latest audit record of a login by {@code email}, read as the database superuser. */
    private static String auditedAddress(String email) {
        return JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "streamcore", "bootstrap"))
                .sql("select details->>'ip' from audit_events where action = 'auth.login_failed' and actor_label = :e"
                        + " order by id desc limit 1")
                .param("e", email).query(String.class).single();
    }

    private static void failedLogin(ConfigurableApplicationContext app, String email, Map<String, String> headers)
            throws Exception {
        HttpResponse<String> r = post(app, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"wrong-password-000\"}", headers);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(401);
    }

    @Test
    void forwardedForFromAnUntrustedAddressIsIgnored() throws Exception {
        try (ConfigurableApplicationContext app = ProductionContainers.start(POSTGRES)) {
            failedLogin(app, "untrusted@example.test", Map.of("X-Forwarded-For", SPOOFED));
            assertThat(auditedAddress("untrusted@example.test")).isEqualTo("127.0.0.1");

            // The session cookie is Secure.
            HttpResponse<String> registered =
                    post(app, "/api/v1/auth/register", registration("owner@example.test"), Map.of());
            assertThat(registered.statusCode()).as(registered.body()).isEqualTo(201);
            assertThat(registered.headers().allValues("set-cookie"))
                    .anySatisfy(c -> assertThat(c).startsWith("SC_SESSION=").contains("Secure", "HttpOnly", "SameSite=Lax"));
        }
    }

    @Test
    void forwardedForFromTheProxyIsUsed() throws Exception {
        try (ConfigurableApplicationContext app =
                ProductionContainers.start(POSTGRES, "server.tomcat.remoteip.internal-proxies=127\\.0\\.0\\.1")) {
            failedLogin(app, "proxied@example.test", Map.of("X-Forwarded-For", SPOOFED));
            assertThat(auditedAddress("proxied@example.test")).isEqualTo(SPOOFED);
        }
    }
}
