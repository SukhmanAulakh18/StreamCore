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
        createTopic(name, partitions, Map.of());
    }

    /**
     * Returns once the topic is listed: createTopics completes on the controller before every broker's metadata has
     * it, and a test that snapshots the topic list right after creating one would otherwise miss it.
     */
    static void createTopic(String name, int partitions, Map<String, String> configs) {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(name, partitions, (short) 1).configs(configs))).all().get();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (!admin.listTopics().names().get().contains(name)) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("topic not listed: " + name);
                Thread.sleep(20);
            }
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

    record Got(int partition, long offset, long timestamp, byte[] key, byte[] value, Map<String, byte[]> headers) {
        String keyText() { return key == null ? null : new String(key, java.nio.charset.StandardCharsets.UTF_8); }
        String valueText() { return value == null ? null : new String(value, java.nio.charset.StandardCharsets.UTF_8); }
        String header(String name) {
            byte[] v = headers.get(name);
            return v == null ? null : new String(v, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** Every record of every partition of a topic, read from the beginning with a group-less consumer. */
    static List<Got> readAll(String topic) {
        Properties p = props();
        p.put("key.deserializer", ByteArrayDeserializer.class.getName());
        p.put("value.deserializer", ByteArrayDeserializer.class.getName());
        p.put("isolation.level", "read_committed");
        List<Got> out = new java.util.ArrayList<>();
        try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p)) {
            List<org.apache.kafka.common.TopicPartition> tps = c.partitionsFor(topic).stream()
                    .map(i -> new org.apache.kafka.common.TopicPartition(topic, i.partition())).toList();
            c.assign(tps);
            c.seekToBeginning(tps);
            Map<org.apache.kafka.common.TopicPartition, Long> ends = c.endOffsets(tps);
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (tps.stream().anyMatch(tp -> c.position(tp) < ends.get(tp)) && System.nanoTime() < deadline) {
                for (var r : c.poll(Duration.ofMillis(500))) {
                    Map<String, byte[]> headers = new java.util.LinkedHashMap<>();
                    r.headers().forEach(h -> headers.put(h.key(), h.value()));
                    out.add(new Got(r.partition(), r.offset(), r.timestamp(), r.key(), r.value(), headers));
                }
            }
        }
        return out;
    }

    static long endOffset(String topic, int partition) {
        var tp = new org.apache.kafka.common.TopicPartition(topic, partition);
        try (KafkaConsumer<byte[], byte[]> c = consumer("end-" + System.nanoTime())) {
            return c.endOffsets(List.of(tp)).get(tp);
        }
    }

    /** Commits offsets of partitions of {@code topic} for a group without members, creating the group. */
    static void commit(String group, String topic, Map<Integer, Long> offsets) {
        Map<org.apache.kafka.common.TopicPartition, org.apache.kafka.clients.consumer.OffsetAndMetadata> values =
                new java.util.HashMap<>();
        offsets.forEach((p, o) -> values.put(new org.apache.kafka.common.TopicPartition(topic, p),
                new org.apache.kafka.clients.consumer.OffsetAndMetadata(o)));
        try (Admin admin = admin()) {
            admin.alterConsumerGroupOffsets(group, values).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The group's committed offsets of {@code topic} by partition. */
    static Map<Integer, Long> committed(String group, String topic) {
        try (Admin admin = admin()) {
            Map<Integer, Long> out = new java.util.TreeMap<>();
            admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get().forEach((tp, o) -> {
                if (tp.topic().equals(topic) && o != null) {
                    out.put(tp.partition(), o.offset());
                }
            });
            return out;
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Test setup that simulates retention: records before {@code offset} are deleted. */
    static void deleteBefore(String topic, int partition, long offset) {
        try (Admin admin = admin()) {
            admin.deleteRecords(Map.of(new org.apache.kafka.common.TopicPartition(topic, partition),
                    org.apache.kafka.clients.admin.RecordsToDelete.beforeOffset(offset))).all().get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code count} records on partition 0 with keys k0.. and values v0.. (headers h=<i>). */
    static void produceNumbered(String topic, int count) {
        List<Rec> recs = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            recs.add(new Rec(0, ("k" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    ("v" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    Map.of("h", Integer.toString(i).getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        }
        produce(topic, recs);
    }
}
