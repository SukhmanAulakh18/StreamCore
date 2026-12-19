package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ConsumerGroupsApiTest extends IntegrationTestBase {

    private JsonNode find(JsonNode items, String groupId) {
        for (JsonNode g : items) {
            if (groupId.equals(g.get("groupId").asString())) {
                return g;
            }
        }
        return null;
    }

    @Test
    void lagIsExactForAGroupThatConsumedPartOfATopic() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "lag-" + suffix;
        String group = "group-a-" + suffix;
        KafkaFixture.createTopic(topic, 1);
        List<KafkaFixture.Rec> records = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            records.add(KafkaFixture.Rec.of("k" + i, "v" + i));
        }
        KafkaFixture.produce(topic, records);
        String id = registerKafka();
        TopicPartition tp = new TopicPartition(topic, 0);

        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer(group)) {
            consumer.subscribe(List.of(topic));
            int received = 0;
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (received == 0 && System.nanoTime() < deadline) {
                ConsumerRecords<byte[], byte[]> polled = consumer.poll(Duration.ofMillis(500));
                received += polled.count();
            }
            assertThat(received).isPositive();
            consumer.commitSync(Map.of(tp, new OffsetAndMetadata(4)));

            JsonNode list = get(clusterPath(id) + "/consumer-groups?limit=200").json();
            JsonNode summary = find(list.get("items"), group);
            assertThat(summary).isNotNull();
            assertThat(summary.get("state").asString()).isEqualTo("STABLE");
            assertThat(summary.get("members").asInt()).isEqualTo(1);
            assertThat(summary.get("totalLag").asLong()).isEqualTo(6);

            Response detail = get(clusterPath(id) + "/consumer-groups/" + group);
            assertThat(detail.status()).isEqualTo(200);
            JsonNode d = detail.json();
            assertThat(d.get("groupId").asString()).isEqualTo(group);
            assertThat(d.get("state").asString()).isEqualTo("STABLE");
            assertThat(d.get("totalLag").asLong()).isEqualTo(6);
            assertThat(d.get("partitions")).hasSize(1);
            JsonNode p = d.get("partitions").get(0);
            assertThat(p.get("topic").asString()).isEqualTo(topic);
            assertThat(p.get("partition").asInt()).isZero();
            assertThat(p.get("committedOffset").asLong()).isEqualTo(4);
            assertThat(p.get("endOffset").asLong()).isEqualTo(10);
            assertThat(p.get("lag").asLong()).isEqualTo(6);
            assertThat(p.get("memberId").asString()).isNotBlank();
            assertThat(d.get("members")).hasSize(1);
            JsonNode m = d.get("members").get(0);
            assertThat(m.get("memberId").asString()).isEqualTo(p.get("memberId").asString());
            assertThat(m.get("clientId").asString()).isNotBlank();
            assertThat(m.get("host").asString()).isNotBlank();
            assertThat(m.get("assignments").get(0).get("topic").asString()).isEqualTo(topic);

            // New records raise the lag; committing everything brings it to zero.
            KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "more"), KafkaFixture.Rec.of("k", "more")));
            assertThat(get(clusterPath(id) + "/consumer-groups/" + group).json().get("totalLag").asLong()).isEqualTo(8);
            consumer.commitSync(Map.of(tp, new OffsetAndMetadata(12)));
            assertThat(get(clusterPath(id) + "/consumer-groups/" + group).json().get("totalLag").asLong()).isZero();
        }
    }

    @Test
    void groupsPageSortedByIdAndUnknownGroupsAre404() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "pg-" + suffix;
        KafkaFixture.createTopic(topic, 1);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("k", "1"), KafkaFixture.Rec.of("k", "2"),
                KafkaFixture.Rec.of("k", "3")));
        TopicPartition tp = new TopicPartition(topic, 0);
        List<String> groups = List.of("page-a-" + suffix, "page-b-" + suffix, "page-c-" + suffix);
        for (int i = 0; i < groups.size(); i++) {
            try (KafkaConsumer<byte[], byte[]> c = KafkaFixture.consumer(groups.get(i))) {
                c.assign(List.of(tp));
                c.commitSync(Map.of(tp, new OffsetAndMetadata(i)));
            }
        }
        String id = registerKafka();

        List<String> ids = new ArrayList<>();
        Map<String, Long> lags = new java.util.HashMap<>();
        String cursor = null;
        do {
            JsonNode page = get(clusterPath(id) + "/consumer-groups?limit=1" + (cursor == null ? "" : "&cursor=" + cursor)).json();
            page.get("items").forEach(g -> {
                ids.add(g.get("groupId").asString());
                lags.put(g.get("groupId").asString(), g.get("totalLag").asLong());
            });
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
        } while (cursor != null);
        assertThat(ids).isSorted().containsAll(groups);
        assertThat(lags.get(groups.get(0))).isEqualTo(3);
        assertThat(lags.get(groups.get(1))).isEqualTo(2);
        assertThat(lags.get(groups.get(2))).isEqualTo(1);

        assertThat(get(clusterPath(id) + "/consumer-groups/no-such-group-" + suffix).status()).isEqualTo(404);
        assertThat(get(clusterPath(id) + "/consumer-groups?cursor=%25%25").status()).isEqualTo(400);
        JsonNode simple = get(clusterPath(id) + "/consumer-groups/" + groups.get(0)).json();
        assertThat(simple.get("members")).isEmpty();
        assertThat(simple.get("partitions").get(0).get("memberId").isNull()).isTrue();
    }
}
