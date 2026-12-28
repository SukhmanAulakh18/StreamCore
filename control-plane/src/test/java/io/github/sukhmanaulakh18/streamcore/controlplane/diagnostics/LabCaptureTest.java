package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.AdminKafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.lab.CancellationToken;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentId;
import io.github.sukhmanaulakh18.streamcore.lab.LabException;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunRequest;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunner;
import io.github.sukhmanaulakh18.streamcore.lab.RunIds;
import io.github.sukhmanaulakh18.streamcore.lab.Target;
import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.CauseCategory;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Captures the {@code lab-*} evaluation cases (docs/diagnostics/evaluation.md): runs a lab experiment on a throwaway
 * Kafka, takes a snapshot with the real {@link SnapshotCollector} and default settings while the fault is active, and
 * writes a case file to {@code build/diagnostics-eval/captures/}. The expected labels are written here, from what the
 * experiment does to the cluster, never from what a diagnosis says about the snapshot.
 *
 * <p>Skipped unless {@code DIAGNOSTICS_CAPTURE=true}; needs Docker and takes several minutes.
 */
@EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_CAPTURE", matches = "true")
class LabCaptureTest {

    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    private static final GenericContainer<?> TOXIPROXY = new GenericContainer<>(System.getenv().getOrDefault(
            "LAB_TOXIPROXY_IMAGE", "ghcr.io/shopify/toxiproxy:2.12.0"))
            .withExposedPorts(8474, 8666)
            .withExtraHost("host.docker.internal", "host-gateway")
            .waitingFor(Wait.forHttp("/version").forPort(8474));
    private static final Path OUT = Path.of("build", "diagnostics-eval", "captures");

    /** The run id is fixed per scenario, so names are the same in every capture. */
    private record Scenario(String id, int run, ExperimentId experiment, Set<SampleBug> bugs, Map<String, Object> config,
            int warmupSeconds, String title, String description, String reason, String primary, List<String> causes,
            List<Map<String, Object>> evidence) {

        UUID runId() {
            return new UUID(0, run);
        }
    }

    @BeforeAll
    static void start() {
        KAFKA.start();
        POSTGRES.start();
    }

    @AfterAll
    static void stop() {
        TOXIPROXY.stop();
        POSTGRES.stop();
        KAFKA.stop();
    }

    private static List<Scenario> scenarios() {
        List<Scenario> out = new ArrayList<>();
        out.add(new Scenario("lab-slow-consumer", 1, ExperimentId.SLOW_CONSUMER, Set.of(),
                Map.of("events", 20_000, "ratePerSecond", 200, "maxDurationSeconds", 600), 30,
                "Lab: a consumer slower than its producer",
                "A consumer that needs 80 ms per record while 200 records per second arrive.",
                "slow_consumer with no seeded bug: every record takes 80 ms, so one worker handles at most 12.5 per"
                        + " second while 200 per second are produced. The group must fall behind.",
                "consumer-lag-growing", List.of("consumer-lag-growing"), List.of(group(1))));
        out.add(new Scenario("lab-saturation", 2, ExperimentId.SATURATION, Set.of(),
                Map.of("events", 150_000, "ratePerSecond", 1500, "maxDurationSeconds", 600), 20,
                "Lab: input above processing capacity",
                "1,500 records per second into a consumer that needs at least 5 ms per record.",
                "saturation with no seeded bug: at 5 ms or more per record one worker handles at most 200 per second"
                        + " while 1,500 per second are produced. The group must fall behind.",
                "consumer-lag-growing", List.of("consumer-lag-growing"), List.of(group(2))));
        out.add(new Scenario("lab-duplicate-delivery", 3, ExperimentId.DUPLICATE, Set.of(),
                Map.of("events", 6000, "ratePerSecond", 50, "maxDurationSeconds", 600), 25,
                "Lab: duplicates that a correct consumer absorbs",
                "30 % of the records are produced twice; the consumer keeps up and handles them.",
                "duplicate with no seeded bug: the fault is in record contents, which a snapshot does not hold, and a"
                        + " correct consumer keeps up with 65 records per second. Nothing is wrong with the cluster or"
                        + " the group.",
                "none", List.of(), List.of()));
        out.add(new Scenario("lab-invalid-to-dlq", 4, ExperimentId.INVALID_SCHEMA, Set.of(),
                Map.of("events", 6000, "ratePerSecond", 50, "maxDurationSeconds", 600), 25,
                "Lab: invalid records sent to the DLQ",
                "20 % of the records are invalid and the consumer sends them to its dead letter queue.",
                "invalid_schema with no seeded bug: about 10 invalid records per second are written to the dead letter"
                        + " queue while the consumer keeps up with the rest.",
                "dlq-inflow", List.of("dlq-inflow"), List.of(dlq(4))));
        out.add(new Scenario("lab-consumer-dies", 5, ExperimentId.INVALID_SCHEMA, Set.of(SampleBug.CRASH_ON_INVALID),
                Map.of("events", 12_000, "ratePerSecond", 100, "maxDurationSeconds", 600), 25,
                "Lab: the only consumer dies and producers carry on",
                "The consumer throws on the first invalid record, leaves its group and is not restarted.",
                "invalid_schema with the seeded bug crash_on_invalid: the consumer stops at the first invalid record"
                        + " and leaves the group, and 100 records per second keep arriving. The group has no members and"
                        + " its lag grows.",
                "lag-without-members", List.of("lag-without-members", "consumer-lag-growing"), List.of(group(5))));
        out.add(new Scenario("lab-dependency-outage", 6, ExperimentId.DEPENDENCY_FAILURE, Set.of(),
                Map.of("events", 16_000, "ratePerSecond", 100, "outageSeconds", 120, "maxDurationSeconds", 600), 50,
                "Lab: the consumer's dependency stops answering",
                "The pricing service the consumer calls turns slow and then stops answering.",
                "dependency_failure with no seeded bug: from second 2 every call is delayed 800 ms and later cut, so the"
                        + " worker cannot finish its batch of up to 100 records: the group commits nothing while records"
                        + " keep arriving, and a record that fails 5 attempts goes to the dead letter queue. The"
                        + " dependency itself is not visible in a snapshot.",
                "stuck-consumer", List.of("stuck-consumer", "consumer-lag-growing", "dlq-inflow"),
                List.of(group(6), partition(6, 0), partition(6, 1), partition(6, 2), dlq(6))));
        return out;
    }

    private static Map<String, Object> group(int run) {
        return ref("group", "group", RunIds.groupId(new UUID(0, run)));
    }

    private static Map<String, Object> dlq(int run) {
        return ref("topic", "topic", RunIds.dlqTopic(new UUID(0, run)));
    }

    private static Map<String, Object> partition(int run, int partition) {
        Map<String, Object> ref = ref("partition", "topic", RunIds.ordersTopic(new UUID(0, run)));
        ref.put("partition", partition);
        return ref;
    }

    private static Map<String, Object> ref(String kind, String field, String value) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("kind", kind);
        ref.put(field, value);
        return ref;
    }

    /** {@code DIAGNOSTICS_CAPTURE_ONLY=<case id>} restricts the capture to one case. */
    @Test
    void capture() throws Exception {
        String only = System.getenv("DIAGNOSTICS_CAPTURE_ONLY");
        Files.createDirectories(OUT);
        for (Scenario s : scenarios()) {
            if (only == null || only.isBlank() || only.equals(s.id())) {
                capture(s);
            }
        }
    }

    private void capture(Scenario s) throws Exception {
        CountDownLatch faultStarted = new CountDownLatch(1);
        CancellationToken cancel = new CancellationToken();
        Target target = target(s.experiment() == ExperimentId.DEPENDENCY_FAILURE);
        LabRunRequest request = new LabRunRequest(s.runId(), s.experiment(), s.config(), s.bugs());
        CompletableFuture<Object> run = CompletableFuture.supplyAsync(() -> LabRunner.run(request, target,
                (phase, message) -> {
                    System.out.println(s.id() + " [" + phase + "] " + message);
                    if (phase.equals("fault")) {
                        faultStarted.countDown();
                    }
                }, cancel), Thread::startVirtualThread);
        try {
            assertThat(faultStarted.await(120, TimeUnit.SECONDS)).as("fault phase of " + s.id()).isTrue();
            Thread.sleep(Duration.ofSeconds(s.warmupSeconds()));
            DiagnosticSnapshot snapshot = snapshot();
            assertThat(run).as("the fault of " + s.id() + " must still be running after the snapshot").isNotDone();
            write(s, snapshot);
        } finally {
            cancel.cancel();
            try {
                run.get(120, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertThat(e.getCause()).isInstanceOf(LabException.Cancelled.class);
            }
        }
    }

    private static Target target(boolean toxiproxy) {
        Target.Toxiproxy proxy = null;
        if (toxiproxy) {
            TOXIPROXY.start();
            proxy = new Target.Toxiproxy(
                    URI.create("http://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(8474)), 8666,
                    TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8666), "host.docker.internal");
        }
        return new Target(KAFKA.getBootstrapServers(), Map.of(), POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword(), proxy);
    }

    /** The collector as the service configures it; the cluster id is a placeholder, so nothing needs scrubbing. */
    private static DiagnosticSnapshot snapshot() throws InterruptedException {
        StreamcoreProperties properties = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("streamcore", StreamcoreProperties.class);
        StreamcoreProperties.Diagnostics config = properties.diagnostics();
        AdminKafkaGateway gateway = new AdminKafkaGateway(properties,
                new StreamcoreMetrics(new SimpleMeterRegistry()));
        try (KafkaSession session = gateway.open(ClusterConnection.plaintext(KAFKA.getBootstrapServers()))) {
            return new SnapshotCollector(config.window(), config.maxTopics(), config.maxGroups(),
                    properties.kafka().connectionTestTimeoutMs(), Clock.systemUTC(), Thread::sleep)
                    .collect(session, "lab-cluster", Map.of());
        }
    }

    private static void write(Scenario s, DiagnosticSnapshot snapshot) throws Exception {
        Map<String, Object> lab = new LinkedHashMap<>();
        lab.put("experiment", s.experiment().id());
        lab.put("bugs", s.bugs().stream().map(SampleBug::id).sorted().toList());
        lab.put("config", new java.util.TreeMap<>(s.config()));
        lab.put("warmupSeconds", s.warmupSeconds());
        lab.put("capturedOn", LocalDate.now(ZoneOffset.UTC).toString());
        lab.put("labelReason", s.reason());
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("primary", s.primary());
        expected.put("runbook", CauseCategory.runbook(s.primary()));
        expected.put("causes", s.causes());
        expected.put("evidence", s.evidence());
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("id", s.id());
        file.put("title", s.title());
        file.put("origin", "lab");
        file.put("split", "tune");
        file.put("description", s.description());
        file.put("lab", lab);
        file.put("snapshot", snapshot);
        file.put("expected", expected);
        Files.writeString(OUT.resolve(s.id() + ".json"),
                JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(file) + "\n");
    }
}
