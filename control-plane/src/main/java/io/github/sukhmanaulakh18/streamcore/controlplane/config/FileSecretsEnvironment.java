package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * {@code X_FILE} support for secrets (ADR-0024): for the allowlisted names only, {@code X_FILE=/path} sets the mapped
 * property to the file's contents without surrounding whitespace. Setting both {@code X} and {@code X_FILE} is an
 * error. Values are never logged and never appear in error messages; file permissions are not checked.
 * The keyring has its own file setting ({@code STREAMCORE_KEYRING_FILE}, ADR-0017).
 */
public class FileSecretsEnvironment implements EnvironmentPostProcessor, Ordered {

    /** Environment variable (without {@code _FILE}) to the property it sets. */
    static final Map<String, String> ALLOWED = new LinkedHashMap<>();

    static {
        ALLOWED.put("STREAMCORE_DB_PASSWORD", "spring.datasource.password");
        ALLOWED.put("SPRING_DATASOURCE_PASSWORD", "spring.datasource.password");
        ALLOWED.put("STREAMCORE_DB_OWNER_PASSWORD", "spring.flyway.password");
        ALLOWED.put("SPRING_FLYWAY_PASSWORD", "spring.flyway.password");
        ALLOWED.put("STREAMCORE_SETUP_TOKEN", "streamcore.auth.setup-token");
    }

    /** After the configuration files are loaded, before {@link ProductionGuard}. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : ALLOWED.entrySet()) {
            String variable = entry.getKey() + "_FILE";
            String file = environment.getProperty(variable);
            if (file == null || file.isBlank()) {
                continue;
            }
            String property = entry.getValue();
            for (Map.Entry<String, String> other : ALLOWED.entrySet()) {
                if (other.getValue().equals(property) && environment.getProperty(other.getKey()) != null) {
                    throw new IllegalStateException("Set only one of " + other.getKey() + " and " + variable + ".");
                }
            }
            if (properties.containsKey(property)) {
                throw new IllegalStateException(variable + " and another _FILE variable both set " + property + ".");
            }
            properties.put(property, read(variable, Path.of(file.strip())));
        }
        if (!properties.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("streamcore-secret-files", properties));
        }
    }

    private static String read(String variable, Path file) {
        String value;
        try {
            value = Files.readString(file, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the file named by " + variable + ": " + file, e);
        }
        if (value.isEmpty()) {
            throw new IllegalStateException("The file named by " + variable + " is empty: " + file);
        }
        return value;
    }
}
