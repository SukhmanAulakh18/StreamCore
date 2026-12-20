package io.github.sukhmanaulakh18.streamcore.lab;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** Kafka helpers of the runner: topics, group lag, and a reader of the DLQ topic. */
final class KafkaOps {
    private KafkaOps() {}

    static Properties clientProperties(Target target) {
        Properties p = new Properties();
        p.putAll(target.kafkaProperties());
        p.put("bootstrap.servers", target.bootstrapServers());
        return p;
    }

    static void createTopics(Admin admin, int partitions, String... names) throws Exception {
        List<NewTopic> topics = new ArrayList<>();
        for (String n : names) {
            topics.add(new NewTopic(n, Optional.of(partitions), Optional.empty()));
        }
        admin.createTopics(topics).all().get(30, TimeUnit.SECONDS);
    }

    static void deleteTopics(Admin admin, List<String> names) throws Exception {
        admin.deleteTopics(names).all().get(30, TimeUnit.SECONDS);
    }

    /** Sum over partitions of (end offset - committed offset of the group, 0 if none), or -1 if unavailable. */
    static long lag(Admin admin, String topic, String group) {
        try {
            var desc = admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
            Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
            desc.partitions().forEach(p -> latest.put(new TopicPartition(topic, p.partition()), OffsetSpec.latest()));
            Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(group)
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            long lag = 0;
            for (var e : admin.listOffsets(latest).all().get(10, TimeUnit.SECONDS).entrySet()) {
                OffsetAndMetadata c = committed.get(e.getKey());
                lag += e.getValue().offset() - (c == null ? 0 : c.offset());
            }
            return lag;
        } catch (Exception e) {
            return -1;
        }
    }

    /** Reads a topic from the beginning on its own thread and remembers the keys it saw. */
    static final class DlqReader implements AutoCloseable {
        private final Set<String> keys = ConcurrentHashMap.newKeySet();
        private final Thread thread;
        private volatile boolean running = true;

        DlqReader(Target target, String topic, int partitions) {
            Properties p = clientProperties(target);
            p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
            p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(p);
            List<TopicPartition> tps = new ArrayList<>();
            for (int i = 0; i < partitions; i++) {
                tps.add(new TopicPartition(topic, i));
            }
            consumer.assign(tps);
            consumer.seekToBeginning(tps);
            thread = new Thread(() -> {
                try (consumer) {
                    while (running) {
                        for (ConsumerRecord<byte[], byte[]> r : consumer.poll(Duration.ofMillis(100))) {
                            if (r.key() != null) {
                                keys.add(new String(r.key(), java.nio.charset.StandardCharsets.UTF_8));
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                    // closed while running
                }
            }, "lab-dlq-reader");
            thread.setDaemon(true);
            thread.start();
        }

        Set<String> keys() {
            return Set.copyOf(keys);
        }

        @Override
        public void close() {
            running = false;
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
