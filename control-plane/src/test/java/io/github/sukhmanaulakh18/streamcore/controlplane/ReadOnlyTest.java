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
class ReadOnlyTest extends ReplayTestBase {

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

    private static Map<TopicPartition, Long> allEndOffsets() {
        try (KafkaConsumer<byte[], byte[]> c = KafkaFixture.consumer("ends-" + UUID.randomUUID())) {
            List<TopicPartition> tps = new java.util.ArrayList<>();
            for (String topic : KafkaFixture.topicNames()) {
                c.partitionsFor(topic).forEach(p -> tps.add(new TopicPartition(topic, p.partition())));
            }
            return c.endOffsets(tps);
        }
    }

    @Test
    void everyOperationExceptReplayExecutionLeavesTheClusterUnchanged() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String src = "ro2-src-" + suffix;
        String dst = "ro2-dst-" + suffix;
        String dlq = "ro2-" + suffix + ".dlq";
        KafkaFixture.createTopic(src, 2);
        KafkaFixture.createTopic(dst, 1);
        KafkaFixture.createTopic(dlq, 1);
        KafkaFixture.produceNumbered(src, 20);
        String id = registerSandboxKafka();
        String base = clusterPath(id);

        Set<String> topicsBefore = KafkaFixture.topicNames();
        Set<String> groupsBefore = KafkaFixture.groupIds();
        Map<TopicPartition, Long> endsBefore = allEndOffsets();

        assertThat(get(base + "/topics?limit=200").status()).isEqualTo(200);
        assertThat(get(base + "/dlqs").status()).isEqualTo(200);
        assertThat(localOwner().put(base + "/topics/" + dlq + "/settings", "{\"dlq\":true}").status()).isEqualTo(200);
        assertThat(localOwner().put(base + "/topics/" + dlq + "/settings", "{\"dlq\":null}").status()).isEqualTo(200);
        assertThat(get(base + "/topics/" + src + "/events?partition=0&filter=k1").status()).isEqualTo(200);
        assertThat(get(REPLAYS).status()).isEqualTo(200);
        // planning is a dry run; rejecting a plan only changes the database
        String planned = planned(localOwner(), body(id, src, 0, 9, "k", id, dst, null));
        assertThat(get(REPLAYS + "/" + planned).status()).isEqualTo(200);
        assertThat(post(REPLAYS + "/" + planned + "/reject", null).status()).isEqualTo(200);
        String idle = planned(localOwner(), body(id, src, 0, 9, null, id, dst, null));
        assertThat(post(base + "/test-connection", "").json().get("ok").asBoolean()).isTrue();

        assertThat(KafkaFixture.topicNames()).isEqualTo(topicsBefore);
        assertThat(KafkaFixture.groupIds()).isEqualTo(groupsBefore);
        assertThat(allEndOffsets()).isEqualTo(endsBefore);
        assertThat(job(idle).get("status").asString()).isEqualTo("planned");
    }

    @Test
    void anExecutedReplayChangesOnlyItsTargetTopicByExactlyThePlannedRecords() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String src = "ro3-src-" + suffix;
        String dst = "ro3-dst-" + suffix;
        KafkaFixture.createTopic(src, 2);
        KafkaFixture.createTopic(dst, 1);
        KafkaFixture.produceNumbered(src, 20);
        String id = registerSandboxKafka();
        Set<String> topicsBefore = KafkaFixture.topicNames();
        Set<String> groupsBefore = KafkaFixture.groupIds();
        Map<TopicPartition, Long> endsBefore = allEndOffsets();

        String job = planned(localOwner(), body(id, src, 0, 19, null, id, dst, null));
        assertThat(post(REPLAYS + "/" + job + "/approve", "{}").status()).isEqualTo(200);
        awaitStatus(job, java.time.Duration.ofSeconds(60), "succeeded");

        Map<TopicPartition, Long> expected = new java.util.HashMap<>(endsBefore);
        expected.put(new TopicPartition(dst, 0), endsBefore.get(new TopicPartition(dst, 0)) + 20);
        assertThat(allEndOffsets()).isEqualTo(expected);
        assertThat(KafkaFixture.topicNames()).isEqualTo(topicsBefore);
        assertThat(KafkaFixture.groupIds()).isEqualTo(groupsBefore);
    }
}
