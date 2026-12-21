package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// The per-workspace cap (default 4) is lifted here to exercise the global cap of 16 from one workspace.
@org.springframework.test.context.TestPropertySource(properties = "streamcore.stream.max-streams-per-workspace=16")
class StreamApiTest extends IntegrationTestBase {

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<Stream<String>> open(String clusterId, int interval) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(clusterPath(clusterId) + "/stream?intervalSeconds=" + interval)))
                .header("Accept", "text/event-stream").header("Cookie", cookieHeader()).GET().build();
        return client.send(request, BodyHandlers.ofLines());
    }

    /** Reads lines until {@code count} events named {@code name} were seen; returns their data payloads. */
    private final java.util.Map<HttpResponse<Stream<String>>, java.util.Iterator<String>> iterators = new java.util.HashMap<>();

    private List<JsonNode> read(HttpResponse<Stream<String>> response, String name, int count) throws Exception {
        java.util.Iterator<String> it = iterators.computeIfAbsent(response, r -> r.body().iterator());
        return CompletableFuture.supplyAsync(() -> {
            List<JsonNode> out = new ArrayList<>();
            String event = null;
            while (it.hasNext() && out.size() < count) {
                String line = it.next();
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:") && name.equals(event)) {
                    out.add(JSON.readTree(line.substring(5).trim()));
                }
            }
            return out;
        }).get(40, TimeUnit.SECONDS);
    }

    @Test
    @Order(1)
    void samplesCarryLagAndThroughput() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "sse-" + suffix;
        KafkaFixture.createTopic(topic, 1);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "1"), KafkaFixture.Rec.of("k", "2")));
        String id = registerKafka();

        HttpResponse<Stream<String>> response = open(id, 1);
        try {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
            assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
            List<JsonNode> samples = read(response, "sample", 2);
            assertThat(samples).hasSize(2);
            JsonNode first = findTopic(samples.get(0), topic);
            assertThat(first.get("endOffsetSum").asLong()).isEqualTo(2);
            assertThat(first.get("recordsPerSecond").isNull()).isTrue();
            assertThat(samples.get(0).get("at").asString()).endsWith("Z");
            JsonNode second = findTopic(samples.get(1), topic);
            assertThat(second.get("recordsPerSecond").isNumber()).isTrue();
            assertThat(second.get("recordsPerSecond").asDouble()).isZero();
            assertThat(samples.get(1).get("groups").isArray()).isTrue();

            KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "3"), KafkaFixture.Rec.of("k", "4"),
                    KafkaFixture.Rec.of("k", "5"), KafkaFixture.Rec.of("k", "6")));
            List<JsonNode> later = read(response, "sample", 2);
            double max = later.stream().mapToDouble(s -> findTopic(s, topic).get("recordsPerSecond").asDouble()).max().orElse(0);
            assertThat(max).isPositive();
        } finally {
            response.body().close();
        }
    }

    private static JsonNode findTopic(JsonNode sample, String name) {
        for (JsonNode t : sample.get("topics")) {
            if (name.equals(t.get("name").asString())) {
                return t;
            }
        }
        throw new AssertionError("topic " + name + " missing from " + sample);
    }

    @Test
    @Order(2)
    void unreachableClustersProduceErrorEventsAndTheStreamStaysOpen() throws Exception {
        String id = register("sse-down-" + UUID.randomUUID(), "localhost:1");
        HttpResponse<Stream<String>> response = open(id, 1);
        try {
            List<JsonNode> errors = read(response, "error", 1);
            assertThat(errors).hasSize(1);
            assertThat(errors.get(0).get("status").asInt()).isEqualTo(502);
            assertThat(errors.get(0).get("detail").asString()).startsWith("Kafka request failed");
        } finally {
            response.body().close();
        }
    }

    @Test
    @Order(3)
    void intervalMustBeInRange() {
        String id = registerKafka();
        assertThat(get(clusterPath(id) + "/stream?intervalSeconds=0").status()).isEqualTo(400);
        assertThat(get(clusterPath(id) + "/stream?intervalSeconds=61").status()).isEqualTo(400);
        assertThat(get(clusterPath(UUID.randomUUID().toString()) + "/stream").status()).isEqualTo(404);
    }

    @Test
    @Order(4)
    void atMostSixteenStreamsAreOpenAndClosingFreesPermits() throws Exception {
        String id = registerKafka();
        List<HttpResponse<Stream<String>>> open = new ArrayList<>();
        try {
            // Streams from earlier tests may still be noticing their closed clients; wait for permits to free up.
            long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (open.size() < 16 && System.nanoTime() < until) {
                HttpResponse<Stream<String>> r = open(id, 1);
                if (r.statusCode() == 200) {
                    open.add(r);
                } else {
                    r.body().close();
                    Thread.sleep(500);
                }
            }
            assertThat(open).hasSize(16);
            HttpRequest extra = HttpRequest.newBuilder(URI.create(url(clusterPath(id) + "/stream"))).header("Cookie", cookieHeader()).GET().build();
            HttpResponse<String> rejected = client.send(extra, BodyHandlers.ofString());
            assertThat(rejected.statusCode()).isEqualTo(503);
            assertThat(rejected.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        } finally {
            open.forEach(r -> r.body().close());
        }
        // Closed clients are noticed when the next sample cannot be written, so a permit frees up shortly.
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        int status = 0;
        HttpResponse<Stream<String>> again = null;
        while (System.nanoTime() < deadline) {
            again = open(id, 1);
            status = again.statusCode();
            if (status == 200) {
                break;
            }
            Thread.sleep(500);
        }
        try {
            assertThat(status).isEqualTo(200);
        } finally {
            if (again != null) {
                again.body().close();
            }
        }
    }
}
