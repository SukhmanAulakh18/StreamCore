package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class TopicsApiTest extends IntegrationTestBase {

    @Test
    void testConnectionSucceedsAgainstARealBroker() {
        String id = registerKafka();
        Response r = post(clusterPath(id) + "/test-connection", "");
        assertThat(r.status()).isEqualTo(200);
        JsonNode j = r.json();
        assertThat(j.get("ok").asBoolean()).isTrue();
        assertThat(j.get("clusterId").asString()).isNotBlank();
        assertThat(j.get("brokerCount").asInt()).isEqualTo(1);
        assertThat(j.get("controllerId").isNumber()).isTrue();
        assertThat(j.get("latencyMs").asLong()).isBetween(0L, 5000L);
        assertThat(j.get("error").isNull()).isTrue();
    }

    @Test
    void testConnectionFailureIsA200WithAShortError() {
        String id = register("unreachable-" + UUID.randomUUID(), "localhost:1");
        long start = System.nanoTime();
        Response r = post(clusterPath(id) + "/test-connection", "");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(r.status()).isEqualTo(200);
        assertThat(elapsedMs).isLessThan(10_000);
        JsonNode j = r.json();
        assertThat(j.get("ok").asBoolean()).isFalse();
        assertThat(j.get("clusterId").isNull()).isTrue();
        String error = j.get("error").asString();
        assertThat(error).isNotBlank().hasSizeLessThanOrEqualTo(300).doesNotContain("\n").doesNotContain("\tat ");
        assertThat(error).isIn("Could not connect to the cluster.", "The connection timed out.", "Authentication failed.");
        assertThat(error).doesNotContain("Exception").doesNotContain("localhost").doesNotContain("kafka").doesNotContain("Kafka");
        assertThat(get(clusterPath(id) + "/topics").status()).isEqualTo(502);
    }

    @Test
    void kafkaFailuresOnInspectionAre502Problems() {
        String id = register("down-" + UUID.randomUUID(), "localhost:1");
        Response r = get(clusterPath(id) + "/consumer-groups");
        assertThat(r.status()).isEqualTo(502);
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        assertThat(r.json().get("detail").asString()).hasSizeLessThanOrEqualTo(200).doesNotContain("\tat ");
    }

    @Test
    void listsFiltersAndPagesTopics() {
        String prefix = "tp-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(prefix + "-b", 3);
        KafkaFixture.createTopic(prefix + "-a", 1);
        KafkaFixture.createTopic(prefix + "-c", 2);
        KafkaFixture.produce(prefix + "-a", List.of(KafkaFixture.Rec.of("k", "1"), KafkaFixture.Rec.of("k", "2"),
                KafkaFixture.Rec.of("k", "3")));
        String id = registerKafka();
        String base = clusterPath(id) + "/topics";

        Response all = get(base + "?q=" + prefix.toUpperCase());
        assertThat(all.status()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        all.json().get("items").forEach(t -> names.add(t.get("name").asString()));
        assertThat(names).containsExactly(prefix + "-a", prefix + "-b", prefix + "-c");
        JsonNode a = all.json().get("items").get(0);
        assertThat(a.get("partitionCount").asInt()).isEqualTo(1);
        assertThat(a.get("replicationFactor").asInt()).isEqualTo(1);
        assertThat(a.get("internal").asBoolean()).isFalse();
        assertThat(a.get("messageCount").asLong()).isEqualTo(3);
        assertThat(all.json().get("items").get(1).get("partitionCount").asInt()).isEqualTo(3);
        assertThat(all.json().get("items").get(1).get("messageCount").asLong()).isZero();
        assertThat(all.json().get("nextCursor").isNull()).isTrue();

        List<String> paged = new ArrayList<>();
        String cursor = null;
        do {
            Response page = get(base + "?limit=2&q=" + prefix + (cursor == null ? "" : "&cursor=" + cursor));
            page.json().get("items").forEach(t -> paged.add(t.get("name").asString()));
            cursor = page.json().get("nextCursor").isNull() ? null : page.json().get("nextCursor").asString();
        } while (cursor != null);
        assertThat(paged).isEqualTo(names);

        assertThat(get(base + "?q=" + prefix + "-zzz").json().get("items")).isEmpty();
        assertThat(get(base + "?cursor=!!").status()).isEqualTo(400);
    }

    @Test
    void internalTopicsAreHiddenUnlessAskedFor() {
        // Make sure __consumer_offsets exists by committing once for a throwaway group.
        String topic = "int-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 1);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "v")));
        try (var consumer = KafkaFixture.consumer("g-" + topic)) {
            var tp = new org.apache.kafka.common.TopicPartition(topic, 0);
            consumer.assign(List.of(tp));
            consumer.commitSync(Map.of(tp, new org.apache.kafka.clients.consumer.OffsetAndMetadata(1)));
        }
        String base = clusterPath(registerKafka()) + "/topics";
        List<String> hidden = new ArrayList<>();
        get(base + "?limit=200").json().get("items").forEach(t -> hidden.add(t.get("name").asString()));
        assertThat(hidden).noneMatch(n -> n.startsWith("__"));
        List<String> shown = new ArrayList<>();
        get(base + "?limit=200&includeInternal=true").json().get("items").forEach(t -> {
            shown.add(t.get("name").asString());
            if (t.get("name").asString().startsWith("__")) {
                assertThat(t.get("internal").asBoolean()).isTrue();
            }
        });
        assertThat(shown).contains("__consumer_offsets");
    }

    @Test
    void topicDetailHasPartitionsOffsetsAndOnlyDynamicConfigs() {
        String topic = "detail-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 2, Map.of("retention.ms", "123456789", "cleanup.policy", "delete"));
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "1"), KafkaFixture.Rec.of("k", "2")));
        String id = registerKafka();

        Response r = get(clusterPath(id) + "/topics/" + topic);
        assertThat(r.status()).isEqualTo(200);
        JsonNode j = r.json();
        assertThat(j.get("name").asString()).isEqualTo(topic);
        assertThat(j.get("internal").asBoolean()).isFalse();
        assertThat(j.get("partitions")).hasSize(2);
        JsonNode p0 = j.get("partitions").get(0);
        assertThat(p0.get("partition").asInt()).isZero();
        assertThat(p0.get("leader").isNumber()).isTrue();
        assertThat(p0.get("replicas")).hasSize(1);
        assertThat(p0.get("inSyncReplicas")).hasSize(1);
        assertThat(p0.get("startOffset").asLong()).isZero();
        assertThat(p0.get("endOffset").asLong()).isEqualTo(2);
        assertThat(j.get("partitions").get(1).get("endOffset").asLong()).isZero();
        assertThat(j.get("configs").get("retention.ms").asString()).isEqualTo("123456789");
        assertThat(j.get("configs").get("cleanup.policy").asString()).isEqualTo("delete");
        assertThat(j.get("configs").propertyNames()).containsExactlyInAnyOrder("retention.ms", "cleanup.policy");
    }

    @Test
    void unknownTopicIs404() {
        String id = registerKafka();
        assertThat(get(clusterPath(id) + "/topics/does-not-exist-" + UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(get(clusterPath(id) + "/topics/bad%20name").status()).isEqualTo(404);
        assertThat(get(clusterPath(UUID.randomUUID().toString()) + "/topics").status()).isEqualTo(404);
    }
}
