package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/** ADR-0014: looking at a cluster must not change it. */
class ReadOnlyTest extends IntegrationTestBase {

    @Test
    void browsingAndListingLeaveTopicsGroupsAndOffsetsUnchanged() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "ro-" + suffix;
        String group = "ro-group-" + suffix;
        KafkaFixture.createTopic(topic, 2);
        KafkaFixture.produce(topic, List.of(KafkaFixture.Rec.of("a", "1"), KafkaFixture.Rec.of("b", "2")));
        TopicPartition tp = new TopicPartition(topic, 0);
        try (KafkaConsumer<byte[], byte[]> c = KafkaFixture.consumer(group)) {
            c.assign(List.of(tp));
            c.commitSync(Map.of(tp, new OffsetAndMetadata(1)));
        }
        String id = registerKafka();

        Set<String> topicsBefore = KafkaFixture.topicNames();
        Set<String> groupsBefore = KafkaFixture.groupIds();
        Map<TopicPartition, Long> committedBefore = committed(group, tp);

        String base = clusterPath(id);
        assertThat(post(base + "/test-connection", "").json().get("ok").asBoolean()).isTrue();
        assertThat(get(base + "/topics?includeInternal=true&limit=200").status()).isEqualTo(200);
        assertThat(get(base + "/topics/" + topic).status()).isEqualTo(200);
        for (int partition = 0; partition < 2; partition++) {
            assertThat(get(base + "/topics/" + topic + "/events?partition=" + partition).status()).isEqualTo(200);
            assertThat(get(base + "/topics/" + topic + "/events?partition=" + partition + "&fromEnd=1&filter=x").status())
                    .isEqualTo(200);
        }
        assertThat(get(base + "/consumer-groups?limit=200").status()).isEqualTo(200);
        assertThat(get(base + "/consumer-groups/" + group).status()).isEqualTo(200);

        assertThat(KafkaFixture.topicNames()).isEqualTo(topicsBefore);
        assertThat(KafkaFixture.groupIds()).isEqualTo(groupsBefore);
        assertThat(committed(group, tp)).isEqualTo(committedBefore);
        assertThat(KafkaFixture.groupIds()).noneMatch(g -> g.startsWith("streamcore"));
    }

    private Map<TopicPartition, Long> committed(String group, TopicPartition tp) throws Exception {
        try (var admin = KafkaFixture.admin()) {
            var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
            Map<TopicPartition, Long> out = new java.util.HashMap<>();
            offsets.forEach((k, v) -> out.put(k, v.offset()));
            return out;
        }
    }
}
