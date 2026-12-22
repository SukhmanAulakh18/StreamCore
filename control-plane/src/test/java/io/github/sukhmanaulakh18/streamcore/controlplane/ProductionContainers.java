package io.github.sukhmanaulakh18.streamcore.controlplane;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** PostgreSQL and application starts with production-grade settings, for tests that need their own database. */
final class ProductionContainers {

    static final String OWNER_PASSWORD = "production-owner-password-1";
    static final String APP_PASSWORD = "production-app-password-1";
    static final String KEYRING = "prod-1:MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    static final String USER_PASSWORD = "correct-horse-battery-1";
    static final String SETUP_TOKEN = "test-setup-token-0123456789abcdef";

    private ProductionContainers() {}

    static PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:17-alpine")
                .withDatabaseName("streamcore").withUsername("streamcore").withPassword("bootstrap")
                .withEnv("STREAMCORE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
                .withEnv("STREAMCORE_DB_APP_PASSWORD", APP_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(Path.of(System.getProperty("roles.script")), 0755),
                        "/docker-entrypoint-initdb.d/01-roles.sh");
    }

    /** Starts the application with the production profile; {@code extra} overrides ({@code key=value}). */
    static ConfigurableApplicationContext start(PostgreSQLContainer db, String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "spring.profiles.active=production",
                "server.port=0",
                "spring.datasource.url=" + db.getJdbcUrl(),
                "spring.datasource.username=streamcore_app",
                "spring.datasource.password=" + APP_PASSWORD,
                "spring.flyway.url=" + db.getJdbcUrl(),
                "spring.flyway.user=streamcore_owner",
                "spring.flyway.password=" + OWNER_PASSWORD,
                "streamcore.keyring=" + KEYRING,
                "streamcore.replay.worker-enabled=false",
                "streamcore.auth.setup-token=" + SETUP_TOKEN,
                "server.forward-headers-strategy=native",
                "server.tomcat.remoteip.internal-proxies=172\\.30\\.250\\.2"));
        for (String e : extra) {
            String key = e.substring(0, e.indexOf('=') + 1);
            args.removeIf(a -> a.startsWith(key));
            args.add(e);
        }
        return new SpringApplicationBuilder(ControlPlaneApplication.class)
                .run(args.stream().map(a -> "--" + a).toArray(String[]::new));
    }

    static int port(ConfigurableApplicationContext app) {
        return app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    static HttpResponse<String> post(ConfigurableApplicationContext app, String path, String body,
            Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(app) + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    static String registration(String email) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + USER_PASSWORD + "\",\"displayName\":\"T\",\"setupToken\":\"" + SETUP_TOKEN + "\"}";
    }
}
