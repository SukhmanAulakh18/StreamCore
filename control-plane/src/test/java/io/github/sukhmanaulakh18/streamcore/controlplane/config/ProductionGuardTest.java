package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.ControlPlaneApplication;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * One test per refusal of the production guard (ADR-0024). Each starts the real application with a configuration that
 * is valid except for one setting. No database is needed: the guard refuses before the context exists. The valid
 * configuration starting is in {@code ProductionStartTest}.
 */
class ProductionGuardTest {

    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private static Map<String, String> valid() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("spring.profiles.active", "production");
        p.put("server.port", "0");
        p.put("spring.datasource.url", "jdbc:postgresql://127.0.0.1:1/none");
        p.put("spring.datasource.password", "a-long-app-password-0001");
        p.put("spring.flyway.password", "a-long-owner-password-0001");
        p.put("streamcore.keyring", "prod-1:" + KEY);
        p.put("streamcore.auth.secure-cookie", "true");
        p.put("streamcore.auth.setup-token", "0123456789abcdef0123456789abcdef");
        p.put("server.forward-headers-strategy", "native");
        p.put("server.tomcat.remoteip.internal-proxies", "172\\.30\\.250\\.2");
        return p;
    }

    private static void start(Map<String, String> properties) {
        String[] args = properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        new SpringApplicationBuilder(ControlPlaneApplication.class).run(args).close();
    }

    private static void refused(String message, Map<String, String> properties) {
        assertThatThrownBy(() -> start(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Refusing to start with the production profile")
                .hasMessageContaining(message);
    }

    private static void refused(String property, String value, String message) {
        Map<String, String> p = valid();
        if (value == null) {
            p.remove(property);
        } else {
            p.put(property, value);
        }
        refused(message, p);
    }

    @Test
    void devKey() {
        refused("streamcore.crypto.dev-key", "true", "dev-key=true is for local development only");
    }

    @Test
    void plainHttpWebhooks() {
        refused("streamcore.webhooks.allow-http", "true", "webhooks.allow-http=true is for local development only");
    }

    @Test
    void plainHttpSingleSignOnIssuers() {
        refused("streamcore.auth.oidc.allow-insecure-issuer", "true", "allow-insecure-issuer=true is for local development only");
    }

    @Test
    void noKeyring() {
        refused("streamcore.keyring", null, "No keyring");
    }

    @Test
    void emptyKeyring() {
        refused("streamcore.keyring", " , ", "No keyring");
    }

    @Test
    void publicExampleKeyOfTheDevelopmentCompose() {
        refused("streamcore.keyring", "local-example-1:DONnsU9AmWDnCmcuw/HPTpsjVOvX9RpDNmonoWxpWMI=",
                "public example key");
    }

    @Test
    void defaultDatabasePassword() {
        refused("spring.datasource.password", "streamcore_app", "spring.datasource.password is a known default password");
    }

    @Test
    void passwordLeftAtTheApplicationYmlDefault() {
        refused("spring.datasource.password", null, "spring.datasource.password is a known default password");
    }

    @Test
    void shortDatabasePassword() {
        refused("spring.datasource.password", "fifteen-chars-x", "spring.datasource.password is shorter than 16");
    }

    @Test
    void defaultOwnerPassword() {
        refused("spring.flyway.password", "streamcore_owner", "spring.flyway.password is a known default password");
    }

    @Test
    void cookieNotSecure() {
        refused("streamcore.auth.secure-cookie", "false", "the session cookie must be Secure");
    }

    @Test
    void forwardedHeadersNotFromTheProxy() {
        refused("server.forward-headers-strategy", null, "server.forward-headers-strategy must be native");
        refused("server.forward-headers-strategy", "framework", "server.forward-headers-strategy must be native");
    }

    @Test
    void proxyAddressNotNamed() {
        refused("server.tomcat.remoteip.internal-proxies", null, "must name the proxy's address");
    }

    @Test
    void proxyPatternTooBroad() {
        refused("server.tomcat.remoteip.internal-proxies", ".*", "trusts more than the proxy");
        refused("server.tomcat.remoteip.internal-proxies", "10\\..*", "trusts more than the proxy");
    }

    @Test
    void extraTrustedProxies() {
        refused("server.tomcat.remoteip.trusted-proxies", "203\\.0\\.113\\.7", "trusted-proxies must not be set");
    }

    @Test
    void noSetupTokenWithFirstUserOnlyRegistration() {
        refused("streamcore.auth.setup-token", null, "setup-token must have at least 32 characters");
    }

    @Test
    void shortSetupToken() {
        refused("streamcore.auth.setup-token", "0123456789abcdef0123456789abcde", "setup-token must have at least 32");
    }

    @Test
    void openRegistrationAlsoNeedsASetupToken() {
        // Regression: with open registration the first person to reach a new install became its owner.
        Map<String, String> p = valid();
        p.remove("streamcore.auth.setup-token");
        p.put("streamcore.auth.registration", "open");
        assertThatThrownBy(() -> start(p)).hasMessageContaining("setup-token must have at least 32 characters");
    }

    @Test
    void streamcoreProfilePropertyActivatesTheGuardToo() {
        Map<String, String> p = valid();
        p.remove("spring.profiles.active");
        p.put("streamcore.profile", "production");
        p.put("streamcore.crypto.dev-key", "true");
        refused("dev-key=true", p);
    }
}
