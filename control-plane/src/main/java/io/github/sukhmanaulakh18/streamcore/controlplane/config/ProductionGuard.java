package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Refuses to start an unsafe production configuration (ADR-0024). Active with the Spring profile {@code production} or
 * {@code streamcore.profile=production}. It runs before the application context, so nothing has connected to the
 * database or migrated it when it refuses. All problems are reported together; no secret value is ever printed.
 */
public class ProductionGuard implements EnvironmentPostProcessor, Ordered {

    static final int MIN_PASSWORD_LENGTH = 16;
    static final int MIN_SETUP_TOKEN_LENGTH = 32;

    /** Passwords that appear in this repository or are common placeholders. */
    private static final Set<String> KNOWN_PASSWORDS = Set.of("streamcore", "streamcore_app", "streamcore_owner",
            "bootstrap", "postgres", "password", "changeme");

    /** The public example key of docker-compose.yml, as base64. */
    private static final String PUBLIC_EXAMPLE_KEY = "DONnsU9AmWDnCmcuw/HPTpsjVOvX9RpDNmonoWxpWMI=";

    /** Addresses that a proxy pattern restricted to one proxy (or one small network) has no reason to match. */
    private static final List<String> UNRELATED_ADDRESSES =
            List.of("203.0.113.7", "198.51.100.23", "10.1.2.3", "192.168.1.77", "172.17.0.1");

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean production = environment.matchesProfiles("production")
                || "production".equalsIgnoreCase(environment.getProperty("streamcore.profile", "").strip());
        if (!production) {
            return;
        }
        List<String> problems = problems(environment);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Refusing to start with the production profile (docs/deploy/production.md): "
                    + String.join(" | ", problems));
        }
    }

    private static List<String> problems(ConfigurableEnvironment environment) {
        Binder binder = Binder.get(environment);
        List<String> problems = new ArrayList<>();
        if (binder.bind("streamcore.crypto.dev-key", Boolean.class).orElse(false)) {
            problems.add("streamcore.crypto.dev-key=true is for local development only.");
        }
        keyring(binder, problems);
        password("spring.datasource.password", environment.getProperty("spring.datasource.password"), true, problems);
        password("spring.flyway.password", environment.getProperty("spring.flyway.password"), false, problems);
        password("streamcore.lab.effects-jdbc-password",
                binder.bind("streamcore.lab.effects-jdbc-password", String.class).orElse(null), false, problems);
        if (!binder.bind("streamcore.auth.secure-cookie", Boolean.class).orElse(true)) {
            problems.add("streamcore.auth.secure-cookie=false: the session cookie must be Secure.");
        }
        if (binder.bind("streamcore.webhooks.allow-http", Boolean.class).orElse(false)) {
            problems.add("streamcore.webhooks.allow-http=true is for local development only.");
        }
        if (binder.bind("streamcore.auth.oidc.allow-insecure-issuer", Boolean.class).orElse(false)) {
            problems.add("streamcore.auth.oidc.allow-insecure-issuer=true is for local development only.");
        }
        forwardedHeaders(binder, problems);
        setupToken(binder, problems);
        return problems;
    }

    /**
     * The first account owns the installation, whatever the registration mode, so on a public host it must take a token
     * to create it. With open registration too: otherwise whoever reaches a new install first becomes its owner.
     */
    private static void setupToken(Binder binder, List<String> problems) {
        if (binder.bind("streamcore.auth.setup-token", String.class).orElse("").strip().length() < MIN_SETUP_TOKEN_LENGTH) {
            problems.add("streamcore.auth.setup-token must have at least " + MIN_SETUP_TOKEN_LENGTH
                    + " characters (STREAMCORE_SETUP_TOKEN_FILE): the first account owns the installation.");
        }
    }

    private static void keyring(Binder binder, List<String> problems) {
        String inline = binder.bind("streamcore.keyring", String.class).orElse("").strip();
        String file = binder.bind("streamcore.keyring-file", String.class).orElse("").strip();
        if (inline.isEmpty() && file.isEmpty()) {
            problems.add("No keyring: set STREAMCORE_KEYRING_FILE (or STREAMCORE_KEYRING).");
            return;
        }
        try {
            Keyring keyring = inline.isEmpty() ? Keyring.parseFile(Path.of(file)) : Keyring.parse(inline);
            if (keyring.isEmpty()) {
                problems.add("No keyring: the configured keyring has no key.");
            } else if (keyring.containsKey(PUBLIC_EXAMPLE_KEY)) {
                problems.add("The keyring contains the public example key of docker-compose.yml.");
            }
        } catch (CredentialCryptoException e) {
            problems.add("The keyring cannot be read: " + e.getMessage());
        }
    }

    private static void password(String property, String value, boolean required, List<String> problems) {
        if (value == null || value.isEmpty()) {
            if (required) {
                problems.add(property + " is not set.");
            }
        } else if (KNOWN_PASSWORDS.contains(value)) {
            problems.add(property + " is a known default password.");
        } else if (value.length() < MIN_PASSWORD_LENGTH) {
            problems.add(property + " is shorter than " + MIN_PASSWORD_LENGTH + " characters.");
        }
    }

    private static void forwardedHeaders(Binder binder, List<String> problems) {
        String strategy = binder.bind("server.forward-headers-strategy", String.class).orElse("");
        if (!strategy.equalsIgnoreCase("native")) {
            problems.add("server.forward-headers-strategy must be native, so that client addresses come from the proxy.");
        }
        String proxies = binder.bind("server.tomcat.remoteip.internal-proxies", String.class).orElse("").strip();
        if (proxies.isEmpty()) {
            problems.add("server.tomcat.remoteip.internal-proxies must name the proxy's address;"
                    + " the default trusts every private network.");
        } else {
            try {
                Pattern pattern = Pattern.compile(proxies);
                if (UNRELATED_ADDRESSES.stream().anyMatch(a -> pattern.matcher(a).matches())) {
                    problems.add("server.tomcat.remoteip.internal-proxies trusts more than the proxy.");
                }
            } catch (PatternSyntaxException e) {
                problems.add("server.tomcat.remoteip.internal-proxies is not a valid regular expression.");
            }
        }
        if (!binder.bind("server.tomcat.remoteip.trusted-proxies", String.class).orElse("").isBlank()) {
            problems.add("server.tomcat.remoteip.trusted-proxies must not be set.");
        }
    }
}
