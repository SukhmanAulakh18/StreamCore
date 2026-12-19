package io.github.sukhmanaulakh18.streamcore.controlplane;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One PostgreSQL and one Kafka container per test JVM, shared by every integration test class (and therefore one
 * Spring context). Testcontainers' Ryuk container removes them when the JVM exits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTestBase {

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    static {
        POSTGRES.start();
        KAFKA.start();
    }

    protected static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("streamcore.clusters.allowed-hosts", () -> "localhost,127.0.0.1,kafka," + KAFKA.getHost());
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcClient jdbc;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    protected record Response(int status, HttpResponse<String> raw) {
        public String body() { return raw.body(); }
        public String header(String name) { return raw.headers().firstValue(name).orElse(null); }
        public JsonNode json() { return JSON.readTree(raw.body()); }
    }

    /** The bootstrap address of the shared Kafka container as the browser-facing API stores it. */
    protected static String kafkaBootstrap() {
        return KAFKA.getBootstrapServers().replace("PLAINTEXT://", "");
    }

    protected String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    protected Response get(String path) {
        return send(HttpRequest.newBuilder(URI.create(url(path))).GET());
    }

    protected Response getHtml(String path) {
        return send(HttpRequest.newBuilder(URI.create(url(path))).header("Accept", "text/html").GET());
    }

    protected Response post(String path, String body) {
        return send(HttpRequest.newBuilder(URI.create(url(path)))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    protected Response patch(String path, String body) {
        return send(HttpRequest.newBuilder(URI.create(url(path)))
                .header("Content-Type", "application/json").method("PATCH", HttpRequest.BodyPublishers.ofString(body)));
    }

    protected Response delete(String path) {
        return send(HttpRequest.newBuilder(URI.create(url(path))).DELETE());
    }

    private Response send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(30)).build(), BodyHandlers.ofString());
            return new Response(response.statusCode(), response);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    protected static final String CLUSTERS = "/api/v1/workspaces/local/clusters";

    /** Registers the shared Kafka container as a new cluster and returns its id. */
    protected String registerKafka() {
        return register("kafka-" + UUID.randomUUID(), kafkaBootstrap());
    }

    protected String register(String name, String bootstrap) {
        Response r = post(CLUSTERS, JSON.writeValueAsString(java.util.Map.of("name", name, "bootstrapServers", bootstrap)));
        if (r.status() != 201) {
            throw new AssertionError("register failed: " + r.status() + " " + r.body());
        }
        return r.json().get("id").asString();
    }

    protected String clusterPath(String id) {
        return CLUSTERS + "/" + id;
    }
}
