package io.github.sukhmanaulakh18.streamcore.controlplane;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.LoginRateLimiter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One PostgreSQL and one Kafka container per test JVM, shared by every integration test class. PostgreSQL is created
 * with deploy/postgres/init/01-roles.sh, exactly like Compose: Flyway runs as streamcore_owner, the application connects
 * as streamcore_app. Registration is open here so tests can create users freely; the first-user-only rules have their
 * own test class. Every request goes through a {@link Client} with its own cookie jar.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "streamcore.auth.registration=open")
public abstract class IntegrationTestBase {

    protected static final String OWNER_PASSWORD = "owner-pw";
    protected static final String APP_PASSWORD = "app-pw";
    /** Test-only key (base64 of 32 ASCII bytes). */
    protected static final String TEST_KEYRING = "test-1:MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    protected static final String USER_PASSWORD = "correct-horse-battery-1";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("streamcore").withUsername("streamcore").withPassword("bootstrap")
            .withEnv("STREAMCORE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
            .withEnv("STREAMCORE_DB_APP_PASSWORD", APP_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(Path.of(System.getProperty("roles.script")), 0755),
                    "/docker-entrypoint-initdb.d/01-roles.sh");
    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    static {
        POSTGRES.start();
        KAFKA.start();
    }

    protected static final JsonMapper JSON = JsonMapper.builder().build();

    /** JDBC as the owner role (bypasses nothing: row-level security still applies, see {@link #ownerTx}). */
    protected static final DriverManagerDataSource OWNER_DS = new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), "streamcore_owner", OWNER_PASSWORD);
    protected static final JdbcClient OWNER = JdbcClient.create(OWNER_DS);
    private static final TransactionTemplate OWNER_TX = new TransactionTemplate(new DataSourceTransactionManager(OWNER_DS));
    /** JDBC as the runtime role, with no workspace setting. */
    private static final DriverManagerDataSource APP_DS = new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), "streamcore_app", APP_PASSWORD);
    protected static final JdbcClient APP = JdbcClient.create(APP_DS);
    private static final TransactionTemplate APP_TX = new TransactionTemplate(new DataSourceTransactionManager(APP_DS));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "streamcore_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "streamcore_owner");
        registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
        registry.add("streamcore.keyring", () -> TEST_KEYRING);
        // Webhook rounds are run by the tests that want them (WebhookScheduleTest covers the schedule).
        registry.add("streamcore.webhooks.worker-enabled", () -> "${streamcore.test.webhook-worker:false}");
        // Short replay timings so the lease, resume and cancel tests run in seconds (production defaults are in
        // StreamcoreProperties.Replay and docs/control-plane/README.md).
        registry.add("streamcore.replay.workers", () -> "4");
        registry.add("streamcore.replay.lease", () -> "4s");
        registry.add("streamcore.replay.renew-every", () -> "1s");
        registry.add("streamcore.replay.cancel-poll", () -> "200ms");
        registry.add("streamcore.replay.poll-interval", () -> "200ms");
        registry.add("streamcore.replay.checkpoint-records", () -> "200");
        registry.add("streamcore.replay.checkpoint-interval", () -> "1s");
        registry.add("streamcore.replay.sweep-interval", () -> "1h");
        // A short diagnostics window: long enough to observe a running report, short enough for tests (default 5s).
        registry.add("streamcore.diagnostics.window", () -> "1s");
        registry.add("streamcore.clusters.allowed-hosts", () -> "localhost,127.0.0.1,kafka," + KAFKA.getHost());
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected LoginRateLimiter limiter;

    private Client local;

    @BeforeEach
    void resetLimiterAndClient() {
        limiter.reset();
        local = null;
    }

    // ---- HTTP -------------------------------------------------------------------------------------------------

    protected record Response(int status, HttpResponse<String> raw) {
        public String body() { return raw.body(); }
        public String header(String name) { return raw.headers().firstValue(name).orElse(null); }
        public List<String> headers(String name) { return raw.headers().allValues(name); }
        public JsonNode json() { return JSON.readTree(raw.body()); }
    }

    /** An HTTP client with a cookie jar. Sends X-XSRF-TOKEN on mutations when it has the cookie, unless {@code csrf} is off. */
    protected final class Client {
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private String bearer;
        public boolean csrf = true;
        public String email;

        public String cookie(String name) { return cookies.get(name); }
        public void setCookie(String name, String value) { cookies.put(name, value); }
        public void clearCookies() { cookies.clear(); }
        public Map<String, String> cookies() { return cookies; }
        public Client bearer(String key) { Client c = new Client(); c.bearer = key; return c; }

        public String cookieHeader() {
            StringBuilder sb = new StringBuilder();
            cookies.forEach((k, v) -> sb.append(sb.isEmpty() ? "" : "; ").append(k).append('=').append(v));
            return sb.toString();
        }

        public Response get(String path) { return send("GET", path, null); }
        public Response post(String path, String body) { return send("POST", path, body); }
        public Response patch(String path, String body) { return send("PATCH", path, body); }
        public Response delete(String path) { return send("DELETE", path, null); }
        public Response put(String path, String body) { return send("PUT", path, body); }

        public Response send(String method, String path, String body) {
            return send(method, path, body, Map.of());
        }

        public Response send(String method, String path, String body, Map<String, String> extra) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(30));
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (body != null) {
                b.header("Content-Type", "application/json");
            }
            if (bearer != null) {
                b.header("Authorization", "Bearer " + bearer);
            } else if (!cookies.isEmpty()) {
                b.header("Cookie", cookieHeader());
            }
            boolean mutation = !method.equals("GET") && !method.equals("HEAD");
            if (mutation && csrf && bearer == null && cookies.containsKey("XSRF-TOKEN")) {
                b.header("X-XSRF-TOKEN", cookies.get("XSRF-TOKEN"));
            }
            extra.forEach(b::header);
            try {
                HttpResponse<String> r = http.send(b.build(), BodyHandlers.ofString());
                storeCookies(r);
                return new Response(r.statusCode(), r);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        private void storeCookies(HttpResponse<String> r) {
            for (String header : r.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                String name = pair.substring(0, eq);
                String value = pair.substring(eq + 1);
                if (value.isEmpty() || header.toLowerCase().contains("max-age=0")) {
                    cookies.remove(name);
                } else {
                    cookies.put(name, value);
                }
            }
        }

        public Response login(String emailAddress, String password) {
            this.email = emailAddress;
            return post("/api/v1/auth/login", JSON.writeValueAsString(Map.of("email", emailAddress, "password", password)));
        }
    }

    protected Client newClient() {
        return new Client();
    }

    protected String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    // ---- users, workspaces ------------------------------------------------------------------------------------

    protected static String uniqueEmail() {
        return "user-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }

    protected static UUID workspaceId(String slug) {
        return OWNER.sql("select id from workspaces where slug = :s").param("s", slug).query(UUID.class).single();
    }

    /** Registers (open mode) and signs in; the user belongs to no workspace yet. */
    protected Client signedUp(String email) {
        Client c = newClient();
        Response r = c.post("/api/v1/auth/register", JSON.writeValueAsString(
                Map.of("email", email, "password", USER_PASSWORD, "displayName", "Test " + email)));
        if (r.status() != 201) {
            throw new AssertionError("register failed: " + r.status() + " " + r.body());
        }
        c.email = email;
        return c;
    }

    protected UUID userId(String email) {
        return OWNER.sql("select id from users where email = :e").param("e", email).query(UUID.class).single();
    }

    /** A signed-in user with the given role in the workspace (membership inserted directly). */
    protected Client userIn(String slug, String role) {
        Client c = signedUp(uniqueEmail());
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, :r)"
                        + " on conflict (workspace_id, user_id) do update set role = excluded.role")
                .param("w", workspaceId(slug)).param("u", userId(c.email)).param("r", role).update();
        return c;
    }

    /** A new workspace created by a fresh user (who becomes its owner). */
    protected record Tenant(String slug, Client owner) {}

    protected Tenant newTenant() {
        Client owner = signedUp(uniqueEmail());
        String slug = "t-" + UUID.randomUUID().toString().substring(0, 8);
        Response r = owner.post("/api/v1/workspaces", JSON.writeValueAsString(Map.of("slug", slug, "name", "Tenant " + slug)));
        if (r.status() != 201) {
            throw new AssertionError("create workspace failed: " + r.status() + " " + r.body());
        }
        return new Tenant(slug, owner);
    }

    /** Creates an API key in a workspace through the API and returns the full key. */
    protected String apiKey(Client sessionAdmin, String slug, String role) {
        Response r = sessionAdmin.post("/api/v1/workspaces/" + slug + "/api-keys",
                JSON.writeValueAsString(Map.of("name", "k-" + role, "role", role)));
        if (r.status() != 201) {
            throw new AssertionError("create key failed: " + r.status() + " " + r.body());
        }
        return r.json().get("key").asString();
    }

    /** Runs SQL as the owner role inside a transaction scoped to a workspace (row-level security still applies). */
    protected static <T> T ownerTx(UUID workspace, Function<JdbcClient, T> work) {
        return OWNER_TX.execute(status -> {
            if (workspace != null) {
                OWNER.sql("select set_config('streamcore.workspace_id', :w, true)").param("w", workspace.toString())
                        .query((rs, i) -> 1).single();
            }
            return work.apply(OWNER);
        });
    }

    /** Runs SQL as the runtime role in a transaction with {@code streamcore.workspace_id} set (null = not set). */
    protected static <T> T appTx(UUID workspace, Function<JdbcClient, T> work) {
        return APP_TX.execute(status -> {
            if (workspace != null) {
                APP.sql("select set_config('streamcore.workspace_id', :w, true)").param("w", workspace.toString())
                        .query((rs, i) -> 1).single();
            }
            return work.apply(APP);
        });
    }

    /** A count query as the runtime role with the given workspace setting (null = none); {@code id} may be null. */
    protected static long appCount(UUID workspace, String sql, UUID id) {
        Long n = appTx(workspace, j -> id == null ? j.sql(sql).query(Long.class).single()
                : j.sql(sql).param("id", id).query(Long.class).single());
        return n;
    }

    // ---- the local workspace, as its owner (used by the Phase 3 tests) -----------------------------------------

    protected Client localOwner() {
        if (local == null) {
            local = userIn("local", "owner");
        }
        return local;
    }

    protected String cookieHeader() {
        return localOwner().cookieHeader();
    }

    protected Response get(String path) { return localOwner().get(path); }
    protected Response post(String path, String body) { return localOwner().post(path, body); }
    protected Response patch(String path, String body) { return localOwner().patch(path, body); }
    protected Response delete(String path) { return localOwner().delete(path); }

    protected Response getHtml(String path) {
        return localOwner().send("GET", path, null, Map.of("Accept", "text/html"));
    }

    /** The bootstrap address of the shared Kafka container as the browser-facing API stores it. */
    protected static String kafkaBootstrap() {
        return KAFKA.getBootstrapServers().replace("PLAINTEXT://", "");
    }

    protected static final String CLUSTERS = "/api/v1/workspaces/local/clusters";

    /** Removes every cluster (TRUNCATE is not subject to row-level security). */
    protected static void cleanClusters() {
        OWNER.sql("truncate clusters cascade").update();
    }

    protected static long clusterCount(String where) {
        return ownerTx(workspaceId("local"),
                j -> j.sql("select count(*) from clusters" + (where == null ? "" : " where " + where)).query(Long.class).single());
    }

    /** Registers the shared Kafka container as a new cluster and returns its id. */
    protected String registerKafka() {
        return register("kafka-" + UUID.randomUUID(), kafkaBootstrap());
    }

    /** Registers the shared Kafka container as a sandbox cluster (a replay target without production rules). */
    protected String registerSandboxKafka() {
        Response r = post(CLUSTERS, JSON.writeValueAsString(Map.of(
                "name", "sandbox-" + UUID.randomUUID(), "bootstrapServers", kafkaBootstrap(), "isSandbox", true)));
        if (r.status() != 201) {
            throw new AssertionError("register failed: " + r.status() + " " + r.body());
        }
        return r.json().get("id").asString();
    }

    protected String register(String name, String bootstrap) {
        Response r = post(CLUSTERS, JSON.writeValueAsString(Map.of("name", name, "bootstrapServers", bootstrap)));
        if (r.status() != 201) {
            throw new AssertionError("register failed: " + r.status() + " " + r.body());
        }
        return r.json().get("id").asString();
    }

    protected String clusterPath(String id) {
        return CLUSTERS + "/" + id;
    }
}
