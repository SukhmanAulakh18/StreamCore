package io.github.sukhmanaulakh18.streamcore.controlplane;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/** Test-only helpers that write to the container directly (the control plane itself never does). */
final class KafkaFixture {

    private KafkaFixture() {}

    static Properties props() {
        Properties p = new Properties();
        p.put("bootstrap.servers", IntegrationTestBase.KAFKA.getBootstrapServers().replace("PLAINTEXT://", ""));
        return p;
    }

    static Admin admin() {
        return Admin.create(props());
    }

    static void createTopic(String name, int partitions) {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(name, partitions, (short) 1))).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    static void createTopic(String name, int partitions, Map<String, String> configs) {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(name, partitions, (short) 1).configs(configs))).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    record Rec(int partition, byte[] key, byte[] value, Map<String, byte[]> headers) {
        static Rec of(String key, String value) {
            return new Rec(0, key == null ? null : key.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    value == null ? null : value.getBytes(java.nio.charset.StandardCharsets.UTF_8), Map.of());
        }
    }

    static void produce(String topic, List<Rec> records) {
        Properties p = props();
        p.put("key.serializer", ByteArraySerializer.class.getName());
        p.put("value.serializer", ByteArraySerializer.class.getName());
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(p)) {
            for (Rec r : records) {
                ProducerRecord<byte[], byte[]> pr = new ProducerRecord<>(topic, r.partition(), r.key(), r.value());
                r.headers().forEach((k, v) -> pr.headers().add(new RecordHeader(k, v)));
                producer.send(pr);
            }
            producer.flush();
        }
    }

    static KafkaConsumer<byte[], byte[]> consumer(String groupId) {
        Properties p = props();
        p.put("key.deserializer", ByteArrayDeserializer.class.getName());
        p.put("value.deserializer", ByteArrayDeserializer.class.getName());
        p.put("group.id", groupId);
        p.put("enable.auto.commit", "false");
        p.put("auto.offset.reset", "earliest");
        return new KafkaConsumer<>(p);
    }

    static Set<String> topicNames() {
        try (Admin admin = admin()) {
            return admin.listTopics(new org.apache.kafka.clients.admin.ListTopicsOptions().listInternal(true)).names()
                    .get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Set<String> groupIds() {
        try (Admin admin = admin()) {
            return admin.listGroups(org.apache.kafka.clients.admin.ListGroupsOptions.forConsumerGroups()).all()
                    .get(30, java.util.concurrent.TimeUnit.SECONDS).stream()
                    .map(org.apache.kafka.clients.admin.GroupListing::groupId).collect(java.util.stream.Collectors.toSet());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Duration seconds(long s) {
        return Duration.ofSeconds(s);
    }
}
