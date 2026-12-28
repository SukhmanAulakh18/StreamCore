package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelTelemetry;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.ArrayList;
import java.nio.file.Path;
import java.nio.file.Files;
import java.math.BigDecimal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Metrics, traces and logs of the running application (ADR-0024, threat T-3): JSON logs, trace export to an in-test
 * OTLP/HTTP receiver, and the Prometheus endpoint on the management port.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "streamcore.auth.registration=open", "STREAMCORE_LOG_FORMAT=json",
        "management.opentelemetry.tracing.export.schedule-delay=200ms"})
@ExtendWith(OutputCaptureExtension.class)
@Import(ObservabilityTest.LogsOneLine.class)
class ObservabilityTest extends ReplayTestBase {

    private static final String MARKER = "X-Test-Log";
    private static final List<byte[]> EXPORTED = new CopyOnWriteArrayList<>();
    private static final HttpServer OTLP = receiver();

    private static HttpServer receiver() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/traces", exchange -> {
                EXPORTED.add(exchange.getRequestBody().readAllBytes());
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void otlp(DynamicPropertyRegistry registry) {
        registry.add("management.opentelemetry.tracing.export.otlp.endpoint",
                () -> "http://127.0.0.1:" + OTLP.getAddress().getPort() + "/v1/traces");
    }

    /**
     * Boot configures logging once per JVM, so a context that starts after other cached ones would keep their plain
     * format. Forget that, and this class's context applies its own (the production path).
     */
    @BeforeAll
    static void letThisContextConfigureLogging() {
        LoggingSystem.get(ObservabilityTest.class.getClassLoader()).cleanUp();
    }

    /** Writes one log line inside the request, so the test can see which trace id it carries. */
    @TestConfiguration(proxyBeanMethods = false)
    static class LogsOneLine {
        @Bean
        Filter logsOneLine() {
            return (request, response, chain) -> {
                if (((jakarta.servlet.http.HttpServletRequest) request).getHeader(MARKER) != null) {
                    LoggerFactory.getLogger(ObservabilityTest.class).info("observed request");
                }
                chain.doFilter(request, response);
            };
        }
    }

    @LocalManagementPort
    int managementPort;

    @Autowired
    MeterRegistry meters;

    @Autowired
    LabService labs;

    private HttpResponse<String> management(String path) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + path))
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private double count(String name, String tag, String value) {
        return meters.counter(name, tag, value).count();
    }

    @Test
    void theActuatorIsOnTheManagementPortOnly() {
        assertThat(managementPort).isNotEqualTo(port);
        assertThat(management("/actuator/health").statusCode()).isEqualTo(200);
        assertThat(management("/actuator/info").statusCode()).isEqualTo(200);
        assertThat(management("/actuator/prometheus").body()).contains("jvm_memory_used_bytes");
        assertThat(management("/actuator/env").statusCode()).isNotEqualTo(200);
        assertThat(management("/actuator/heapdump").statusCode()).isNotEqualTo(200);
        assertThat(management("/api/v1/workspaces/local/clusters").statusCode()).isNotEqualTo(200);
        for (Client caller : List.of(newClient(), localOwner())) {
            for (String path : List.of("/actuator", "/actuator/prometheus", "/actuator/health", "/actuator/info")) {
                Response r = caller.get(path);
                assertThat(r.status()).as(path).isEqualTo(404);
                assertThat(r.body()).doesNotContain("jvm_");
            }
        }
    }

    @Test
    void domainMetricsAreCountedAndTheScrapeHoldsNoNamesOrSecrets() {
        Tenant tenant = newTenant();
        String ws = "/api/v1/workspaces/" + tenant.slug();
        String topic = newTopic("secret-topic", 1);
        String group = "secret-group-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.produceNumbered(topic, 5);
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer(group)) {
            consumer.subscribe(List.of(topic));
            consumer.poll(Duration.ofSeconds(10));
            consumer.commitSync();
        }
        String clusterName = "secret-cluster-" + UUID.randomUUID().toString().substring(0, 8);
        Response created = tenant.owner().post(ws + "/clusters",
                JSON.writeValueAsString(Map.of("name", clusterName, "bootstrapServers", kafkaBootstrap())));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String cluster = ws + "/clusters/" + created.json().get("id").asString();

        double done = count("streamcore.diagnostics.reports", "status", "DONE");
        double skipped = count("streamcore.diagnostics.model.calls", "status", "SKIPPED");
        double verified = count("streamcore.audit.verify", "result", "ok");
        double planned = count("streamcore.replay.jobs", "state", "planned");
        double succeeded = count("streamcore.replay.jobs", "state", "succeeded");
        double running = count("streamcore.replay.jobs", "state", "running");
        double errored = count("streamcore.lab.runs", "result", "error");

        assertThat(tenant.owner().get(cluster + "/topics/" + topic).status()).isEqualTo(200);
        assertThat(tenant.owner().get(cluster + "/consumer-groups/" + group).status()).isEqualTo(200);
        assertThat(tenant.owner().get(cluster + "/topics/" + topic + "/events?partition=0").status()).isEqualTo(200);

        Response report = tenant.owner().post(cluster + "/diagnostics", null);
        assertThat(report.status()).as(report.body()).isEqualTo(202);
        await(() -> count("streamcore.diagnostics.reports", "status", "DONE") == done + 1);
        assertThat(count("streamcore.diagnostics.model.calls", "status", "SKIPPED")).isEqualTo(skipped + 1);

        assertThat(tenant.owner().post(ws + "/audit-events/verification", null).status()).isEqualTo(200);
        assertThat(count("streamcore.audit.verify", "result", "ok")).isEqualTo(verified + 1);

        String sandbox = registerSandboxKafka();
        String target = newTopic("secret-target", 1);
        String job = planned(localOwner(), body(sandbox, topic, 0, 4, null, sandbox, target, null));
        assertThat(post(REPLAYS + "/" + job + "/approve", "{}").status()).isEqualTo(200);
        awaitStatus(job, Duration.ofSeconds(60), "succeeded");
        await(() -> count("streamcore.replay.jobs", "state", "succeeded") == succeeded + 1);
        assertThat(count("streamcore.replay.jobs", "state", "planned")).isEqualTo(planned + 1);
        assertThat(count("streamcore.replay.jobs", "state", "running")).isEqualTo(running + 1);

        // A run left behind by a dead process is closed as an error, which is counted like any other end of a run.
        UUID local = workspaceId("local");
        ownerTx(local, j -> j.sql("""
                insert into lab_runs (id, workspace_id, experiment, cluster_id, request, status, requested_by, started_at)
                values (:id, :ws, 'duplicate', :cluster, cast('{}' as jsonb), 'running',
                        (select id from users where email = :email), now())
                """)
                .param("id", UUID.randomUUID()).param("ws", local).param("cluster", UUID.fromString(sandbox))
                .param("email", localOwner().email).update());
        labs.recoverInterruptedRuns();
        assertThat(count("streamcore.lab.runs", "result", "error")).isGreaterThan(errored);

        String scrape = management("/actuator/prometheus").body();
        assertThat(scrape).contains(
                "streamcore_replay_jobs_total{state=\"succeeded\"}",
                "streamcore_lab_runs_total{result=\"error\"}",
                "streamcore_diagnostics_reports_total{status=\"DONE\"}",
                "streamcore_diagnostics_model_calls_total{status=\"SKIPPED\"}",
                "streamcore_audit_verify_total{result=\"ok\"}",
                "streamcore_kafka_admin_seconds_bucket{",
                "operation=\"describe_topics\",outcome=\"success\"",
                "operation=\"scan\",outcome=\"success\"",
                "http_server_requests_seconds_bucket{");
        assertThat(scrape).doesNotContain(topic, target, group, clusterName, tenant.slug(), tenant.owner().email,
                localOwner().email, workspaceId(tenant.slug()).toString(), local.toString(), sandbox,
                USER_PASSWORD, TEST_KEYRING, TEST_KEYRING.substring(TEST_KEYRING.indexOf(':') + 1), APP_PASSWORD,
                tenant.owner().cookie("SC_SESSION"));
    }

    @Autowired
    MeterRegistry modelMeters;

    @Autowired
    StreamcoreMetrics modelMetrics;

    @Test
    void theDashboardAndAlertsUseOnlyModelMetricsThatAreExported() throws IOException {
        modelMetrics.modelCall(ModelResult.Status.OK);
        modelMetrics.modelRun(ModelResult.Outcome.OK, BigDecimal.ONE);
        modelMeters.counter(ModelTelemetry.CACHE_TOKENS, "type", "read").increment();
        DistributionSummary.builder(ModelTelemetry.TOKEN_USAGE).tag("gen_ai.token.type", "input")
                .register(modelMeters).record(1);
        Timer.builder(ModelTelemetry.DURATION).publishPercentileHistogram().register(modelMeters)
                .record(Duration.ofSeconds(1));
        String scrape = management("/actuator/prometheus").body();

        Path root = Path.of(System.getProperty("project.root"), "deploy/observability");
        List<String> used = new ArrayList<>();
        for (String file : List.of("alerts.yml", "grafana/dashboards/streamcore-overview.json")) {
            Matcher m = Pattern.compile("(?:gen_ai_client_|streamcore_diagnostics_model_|streamcore_webhook_)[a-z_]+")
                    .matcher(Files.readString(root.resolve(file)));
            while (m.find()) {
                used.add(m.group());
            }
        }
        assertThat(used).contains("streamcore_diagnostics_model_runs_total",
                "streamcore_diagnostics_model_cost_usd_total", "gen_ai_client_token_usage_sum",
                "gen_ai_client_operation_duration_seconds_bucket", "streamcore_webhook_deliveries_total");
        assertThat(used).allSatisfy(name -> assertThat(scrape).contains("\n" + name));
    }

    @Test
    void aRequestIsExportedAsASpanWhoseTraceIdIsInTheLogLine(CapturedOutput output) {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        String inviteToken = "invite-token-" + UUID.randomUUID();
        localOwner().send("GET", "/api/v1/invites/" + inviteToken, null, Map.of(
                MARKER, "1", "traceparent", "00-" + traceId + "-00f067aa0ba902b7-01"));

        assertThat(output.getAll().lines().filter(l -> l.contains("observed request")).toList())
                .anySatisfy(line -> assertThat(JSON.readTree(line).toString()).contains(traceId));
        byte[] id = HexFormat.of().parseHex(traceId);
        await(() -> contains(exported(), id));
        String spans = new String(exported(), StandardCharsets.ISO_8859_1);
        // The route template is exported, never the path with the token in it, nor anything about the caller.
        assertThat(spans).contains("/api/v1/invites/{token}").doesNotContain(inviteToken, localOwner().email,
                localOwner().cookie("SC_SESSION"));
    }

    @Test
    void noCredentialSessionIdOrKeyReachesTheLogOrASpan(CapturedOutput output) {
        String sasl = "sasl-secret-" + UUID.randomUUID();
        Client owner = localOwner();
        Client signedIn = newClient();
        assertThat(signedIn.login(owner.email, USER_PASSWORD).status()).isEqualTo(200);
        String session = signedIn.cookie("SC_SESSION");
        Response created = signedIn.post(CLUSTERS, JSON.writeValueAsString(Map.of(
                "name", "sasl-" + UUID.randomUUID(), "bootstrapServers", kafkaBootstrap(),
                "securityProtocol", "SASL_PLAINTEXT", "credentials", Map.of("sasl",
                        Map.of("mechanism", "SCRAM-SHA-512", "username", "svc", "password", sasl)))));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        // The broker speaks no SASL, so this exercises the failure path of a connection that carries the password.
        signedIn.post(CLUSTERS + "/" + created.json().get("id").asString() + "/connection-test", null);
        signedIn.get(CLUSTERS + "/" + created.json().get("id").asString() + "/topics");

        assertThat(output.getAll()).contains("\"ecs\"").doesNotContain(sasl, session, USER_PASSWORD, TEST_KEYRING,
                TEST_KEYRING.substring(TEST_KEYRING.indexOf(':') + 1));
        String spans = new String(exported(), StandardCharsets.ISO_8859_1);
        assertThat(spans).doesNotContain(sasl, session, USER_PASSWORD);
    }

    private static byte[] exported() {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        EXPORTED.forEach(all::writeBytes);
        return all.toByteArray();
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        return new String(haystack, StandardCharsets.ISO_8859_1)
                .contains(new String(needle, StandardCharsets.ISO_8859_1));
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition within 30 s").isLessThan(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
