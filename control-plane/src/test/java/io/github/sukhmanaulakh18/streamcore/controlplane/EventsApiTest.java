package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventsApiTest extends IntegrationTestBase {

    private final String topic = "events-" + UUID.randomUUID().toString().substring(0, 8);
    private String events;

    @BeforeAll
    void produce() {
        KafkaFixture.createTopic(topic, 1);
        List<KafkaFixture.Rec> records = new ArrayList<>();
        records.add(new KafkaFixture.Rec(0, "k0".getBytes(StandardCharsets.UTF_8),
                ("{\"user\":\"alice\",\"password\":\"hunter2\",\"nested\":{\"apiKey\":\"abc123\","
                        + "\"list\":[{\"Access-Token\":\"tok456\"}]}}").getBytes(StandardCharsets.UTF_8),
                orderedHeaders()));
        records.add(new KafkaFixture.Rec(0, null, null, Map.of()));
        records.add(new KafkaFixture.Rec(0, "k2".getBytes(StandardCharsets.UTF_8),
                new byte[] {(byte) 0xff, (byte) 0xfe, 0, 1}, Map.of()));
        records.add(KafkaFixture.Rec.of("k3", "hello world"));
        records.add(KafkaFixture.Rec.of("k4", "é".repeat(10_000)));
        for (int i = 5; i < 15; i++) {
            records.add(KafkaFixture.Rec.of("n" + i, "plain-" + i));
        }
        KafkaFixture.produce(topic, records);
        events = clusterPath(registerKafka()) + "/topics/" + topic + "/events";
    }

    private static Map<String, byte[]> orderedHeaders() {
        Map<String, byte[]> headers = new java.util.LinkedHashMap<>();
        headers.put("h1", "v1".getBytes(StandardCharsets.UTF_8));
        headers.put("Authorization", "Bearer xyz789".getBytes(StandardCharsets.UTF_8));
        return headers;
    }

    private JsonNode page(String query) {
        Response r = get(events + "?partition=0" + query);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    @Test
    void readsFromTheStartAndDecodesEveryKind() {
        JsonNode p = page("");
        assertThat(p.get("items")).hasSize(15);
        assertThat(p.get("partition").asInt()).isZero();
        assertThat(p.get("startOffset").asLong()).isZero();
        assertThat(p.get("endOffset").asLong()).isEqualTo(15);
        assertThat(p.get("nextOffset").isNull()).isTrue();
        assertThat(p.get("scanned").asInt()).isEqualTo(15);
        assertThat(p.get("scanLimitReached").asBoolean()).isFalse();

        JsonNode e0 = p.get("items").get(0);
        assertThat(e0.get("offset").asLong()).isZero();
        assertThat(e0.get("partition").asInt()).isZero();
        assertThat(e0.get("timestamp").asString()).matches("\\d{4}-\\d{2}-\\d{2}T.*Z");
        assertThat(e0.get("key").get("encoding").asString()).isEqualTo("utf8");
        assertThat(e0.get("key").get("text").asString()).isEqualTo("k0");
        JsonNode v0 = e0.get("value");
        assertThat(v0.get("encoding").asString()).isEqualTo("json");
        assertThat(v0.get("redacted").asBoolean()).isTrue();
        assertThat(v0.get("text").asString()).isEqualTo(
                "{\"user\":\"alice\",\"password\":\"[REDACTED]\",\"nested\":{\"apiKey\":\"[REDACTED]\","
                        + "\"list\":[{\"Access-Token\":\"[REDACTED]\"}]}}");
        assertThat(p.toString()).doesNotContain("hunter2").doesNotContain("abc123").doesNotContain("tok456")
                .doesNotContain("xyz789");
        JsonNode headers = e0.get("headers");
        assertThat(headers).hasSize(2);
        assertThat(headers.get(0).get("key").asString()).isEqualTo("h1");
        assertThat(headers.get(0).get("value").get("text").asString()).isEqualTo("v1");
        assertThat(headers.get(0).get("value").get("redacted").asBoolean()).isFalse();
        assertThat(headers.get(1).get("key").asString()).isEqualTo("Authorization");
        assertThat(headers.get(1).get("value").get("text").asString()).isEqualTo("[REDACTED]");
        assertThat(headers.get(1).get("value").get("redacted").asBoolean()).isTrue();

        JsonNode e1 = p.get("items").get(1);
        assertThat(e1.get("key").isNull()).isTrue();
        assertThat(e1.get("value").isNull()).isTrue();
        assertThat(e1.get("headers")).isEmpty();

        JsonNode v2 = p.get("items").get(2).get("value");
        assertThat(v2.get("encoding").asString()).isEqualTo("base64");
        assertThat(v2.get("text").asString()).isEqualTo("//4AAQ==");
        assertThat(v2.get("sizeBytes").asInt()).isEqualTo(4);

        assertThat(p.get("items").get(3).get("value").get("encoding").asString()).isEqualTo("utf8");
        assertThat(p.get("items").get(3).get("value").get("text").asString()).isEqualTo("hello world");
    }

    @Test
    void truncatesLargeValuesOnACodePointBoundary() {
        JsonNode v = page("&fromOffset=4&limit=1").get("items").get(0).get("value");
        assertThat(v.get("truncated").asBoolean()).isTrue();
        assertThat(v.get("sizeBytes").asInt()).isEqualTo(20_000);
        assertThat(v.get("text").asString().getBytes(StandardCharsets.UTF_8)).hasSize(4096);
        assertThat(v.get("text").asString()).isEqualTo("é".repeat(2048));
    }

    @Test
    void limitAndNextOffsetPageThroughTheTopic() {
        JsonNode first = page("&limit=4");
        assertThat(first.get("items")).hasSize(4);
        assertThat(first.get("nextOffset").asLong()).isEqualTo(4);
        assertThat(first.get("scanned").asInt()).isEqualTo(4);
        List<Long> offsets = new ArrayList<>();
        long next = 0;
        while (true) {
            JsonNode p = page("&limit=4&fromOffset=" + next);
            p.get("items").forEach(e -> offsets.add(e.get("offset").asLong()));
            if (p.get("nextOffset").isNull()) {
                break;
            }
            next = p.get("nextOffset").asLong();
        }
        assertThat(offsets).containsExactlyElementsOf(java.util.stream.LongStream.range(0, 15).boxed().toList());
    }

    @Test
    void fromOffsetIsClampedAndFromEndCountsBackFromTheEnd() {
        JsonNode tail = page("&fromOffset=10&limit=100");
        assertThat(tail.get("items")).hasSize(5);
        assertThat(tail.get("items").get(0).get("offset").asLong()).isEqualTo(10);

        JsonNode past = page("&fromOffset=9999");
        assertThat(past.get("items")).isEmpty();
        assertThat(past.get("nextOffset").isNull()).isTrue();
        assertThat(past.get("scanned").asInt()).isZero();

        JsonNode fromEnd = page("&fromEnd=2");
        assertThat(fromEnd.get("items")).hasSize(2);
        assertThat(fromEnd.get("items").get(0).get("offset").asLong()).isEqualTo(13);

        assertThat(page("&fromEnd=500").get("items")).hasSize(15);
        // fromOffset wins over fromEnd
        assertThat(page("&fromEnd=2&fromOffset=0&limit=1").get("items").get(0).get("offset").asLong()).isZero();
    }

    @Test
    void filterMatchesTheRedactedTextOnly() {
        assertThat(page("&filter=hunter2").get("items")).isEmpty();
        assertThat(page("&filter=hunter2").get("scanned").asInt()).isEqualTo(15);
        assertThat(page("&filter=abc123").get("items")).isEmpty();
        assertThat(page("&filter=xyz789").get("items")).isEmpty();
        assertThat(page("&filter=%5BREDACTED%5D").get("items")).hasSize(1);
        assertThat(page("&filter=ALICE").get("items")).hasSize(1);
        assertThat(page("&filter=PLAIN-7").get("items").get(0).get("offset").asLong()).isEqualTo(7);
        assertThat(page("&filter=n12").get("items").get(0).get("offset").asLong()).isEqualTo(12); // matches the key
        assertThat(page("&filter=nothing-matches").get("items")).isEmpty();
    }

    @Test
    void filterWithLimitStopsEarlyAndResumes() {
        JsonNode p = page("&filter=plain&limit=2");
        assertThat(p.get("items")).hasSize(2);
        assertThat(p.get("items").get(0).get("offset").asLong()).isEqualTo(5);
        assertThat(p.get("nextOffset").asLong()).isEqualTo(7);
        assertThat(p.get("scanned").asInt()).isEqualTo(7);
    }

    @Test
    void badRequestsAre400AndMissingTopicsAre404() {
        assertThat(get(events + "?partition=5").status()).isEqualTo(400);
        assertThat(get(events + "?partition=-1").status()).isEqualTo(400);
        assertThat(get(events).status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&limit=0").status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&limit=201").status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&fromOffset=-1").status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&fromEnd=0").status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&fromEnd=10001").status()).isEqualTo(400);
        assertThat(get(events + "?partition=0&filter=" + "x".repeat(201)).status()).isEqualTo(400);
        assertThat(get(events + "?partition=zero").status()).isEqualTo(400);
        Response r = get(events + "?partition=5");
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");

        String missing = events.replace(topic, "missing-" + UUID.randomUUID());
        assertThat(get(missing + "?partition=0").status()).isEqualTo(404);
    }

    @Test
    void emptyTopicsReturnAnEmptyPage() {
        String empty = "empty-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(empty, 1);
        Response r = get(events.replace(topic, empty) + "?partition=0");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("items")).isEmpty();
        assertThat(r.json().get("endOffset").asLong()).isZero();
        assertThat(r.json().get("nextOffset").isNull()).isTrue();
    }
}
