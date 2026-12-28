package io.github.sukhmanaulakh18.streamcore.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers
class DemoAppTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    @Test
    void createsTopicsProducesAndCommitsOffsetsForAllThreeGroups() throws Exception {
        try (DemoApp app = new DemoApp(new DemoConfig(KAFKA.getBootstrapServers(), 100, 1));
                Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            app.start(Duration.ofSeconds(30));

            Set<String> groups = Set.of(DemoApp.BILLING, DemoApp.FULFILLMENT, DemoApp.ANALYTICS);
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            while (!committed(admin, groups) && System.nanoTime() < deadline) {
                Thread.sleep(500);
            }
            assertThat(committed(admin, groups)).as("all groups committed offsets").isTrue();

            var topics = admin.describeTopics(List.of("orders", "payments", "customer-events",
                    "orders.dlq")).allTopicNames().get();
            assertThat(topics.get("orders").partitions()).hasSize(6);
            assertThat(topics.get("payments").partitions()).hasSize(3);
            assertThat(topics.get("customer-events").partitions()).hasSize(3);

            Properties p = new Properties();
            p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
            p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            try (KafkaConsumer<byte[], byte[]> probe = new KafkaConsumer<>(p)) {
                List<TopicPartition> tps = topics.get("orders").partitions().stream()
                        .map(i -> new TopicPartition("orders", i.partition())).toList();
                long records = probe.endOffsets(tps).values().stream().mapToLong(Long::longValue).sum();
                assertThat(records).isGreaterThan(0);
                var dlq = new TopicPartition("orders.dlq", 0);
                assertThat(probe.endOffsets(List.of(dlq)).get(dlq)).isGreaterThan(0);
            }
        }
    }

    private static boolean committed(Admin admin, Set<String> groups) throws Exception {
        for (String group : groups) {
            if (admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get().isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
