package io.github.sukhmanaulakh18.streamcore.labsample;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class OrderProcessorTest {
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private String id;
    private String orders;
    private String dlq;
    private String table;
    private PricingService pricing;
    private OrderProcessor processor;
    private KafkaProducer<byte[], byte[]> producer;

    @BeforeEach
    void setUp() throws Exception {
        id = UUID.randomUUID().toString().replace("-", "");
        orders = "orders-" + id;
        dlq = "dlq-" + id;
        table = "lab_effects_" + id;
        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(orders, Optional.of(2), Optional.empty()),
                    new NewTopic(dlq, Optional.of(1), Optional.empty()))).all().get(30, TimeUnit.SECONDS);
        }
        pricing = PricingService.start(InetAddress.getLoopbackAddress());
        Properties p = new Properties();
        p.put("bootstrap.servers", KAFKA.getBootstrapServers());
        p.put("key.serializer", ByteArraySerializer.class.getName());
        p.put("value.serializer", ByteArraySerializer.class.getName());
        producer = new KafkaProducer<>(p);
    }

    @AfterEach
    void tearDown() {
        if (processor != null) {
            processor.stop();
        }
        producer.close();
        pricing.close();
    }

    private void createTable(boolean unique) throws SQLException {
        try (Connection c = connect()) {
            c.createStatement().execute("create table " + table + " (id bigserial primary key, experiment_id text,"
                    + " event_key text, seq bigint, checksum text, kafka_partition int, kafka_offset bigint,"
                    + " price double precision, produced_at_ms bigint, processed_at_ms bigint"
                    + (unique ? ", unique (experiment_id, event_key, seq)" : "") + ")");
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private OrderProcessor start(Set<SampleBug> bugs) {
        processor = new OrderProcessor(OrderProcessor.Config.of(KAFKA.getBootstrapServers(), orders, dlq, "g-" + id,
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), table,
                URI.create("http://127.0.0.1:" + pricing.port()), bugs));
        processor.start();
        return processor;
    }

    private void send(String key, String value) throws Exception {
        producer.send(new ProducerRecord<>(orders, key.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8))).get();
    }

    private String order(String key, long seq) {
        return OrderEvent.create("t", key, seq, "sku", 1, System.currentTimeMillis()).toJson();
    }

    private long rows() throws SQLException {
        try (Connection c = connect(); ResultSet rs = c.createStatement().executeQuery("select count(*) from " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void await(BooleanSupplier cond, String what) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < end) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }

    private Set<String> dlqKeys() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        Set<String> keys = new HashSet<>();
        try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p)) {
            c.assign(List.of(new TopicPartition(dlq, 0)));
            c.seekToBeginning(List.of(new TopicPartition(dlq, 0)));
            c.poll(Duration.ofSeconds(2)).forEach(r -> keys.add(new String(r.key(), StandardCharsets.UTF_8)));
        }
        return keys;
    }

    private long committedLag() throws Exception {
        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            var committed = admin.listConsumerGroupOffsets("g-" + id).partitionsToOffsetAndMetadata().get();
            long end = 0;
            Properties p = new Properties();
            p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
            p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p)) {
                List<TopicPartition> tps = List.of(new TopicPartition(orders, 0), new TopicPartition(orders, 1));
                for (long o : c.endOffsets(tps).values()) {
                    end += o;
                }
            }
            return end - committed.values().stream().mapToLong(o -> o.offset()).sum();
        }
    }

    @Test
    void writesOneEffectPerOrderSendsInvalidToTheDlqAndCommitsAfterProcessing() throws Exception {
        createTable(true);
        start(Set.of());
        for (int i = 0; i < 5; i++) {
            send("k" + i, order("k" + i, 0));
        }
        send("bad-1", "{not json");

        await(() -> {
            try {
                return rows() == 5 && processor.stats().dlq() == 1;
            } catch (SQLException e) {
                return false;
            }
        }, "5 effects and 1 DLQ record");
        assertThat(dlqKeys()).containsExactly("bad-1");
        await(() -> {
            try {
                return committedLag() == 0;
            } catch (Exception e) {
                return false;
            }
        }, "offsets committed");
        assertThat(processor.stats().buffered()).isZero();
    }

    @Test
    void aRedeliveredRecordGivesOneEffectWhenIdempotentAndTwoWhenNot() throws Exception {
        createTable(true);
        start(Set.of());
        String o = order("dup", 0);
        send("dup", o);
        send("dup", o);
        await(() -> processor.stats().processed() == 2, "both records processed");
        assertThat(rows()).isEqualTo(1);
        processor.stop();

        // The not_idempotent variant has no unique key and a plain insert.
        id = UUID.randomUUID().toString().replace("-", "");
        table = "lab_effects_" + id;
        createTable(false);
        processor = new OrderProcessor(OrderProcessor.Config.of(KAFKA.getBootstrapServers(), orders, dlq, "g2-" + id,
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), table,
                URI.create("http://127.0.0.1:" + pricing.port()), Set.of(SampleBug.NOT_IDEMPOTENT)));
        processor.start();
        await(() -> processor.stats().processed() == 2, "both records processed");
        assertThat(rows()).isEqualTo(2);
    }

    @Test
    void pauseStopsProcessingAndResumeContinues() throws Exception {
        createTable(true);
        start(Set.of());
        processor.pause();
        Thread.sleep(500);
        send("p", order("p", 0));
        Thread.sleep(1500);
        assertThat(rows()).isZero();
        processor.resume();
        await(() -> {
            try {
                return rows() == 1;
            } catch (SQLException e) {
                return false;
            }
        }, "effect after resume");
    }

    @Test
    void processingDelaySlowsEachRecord() throws Exception {
        createTable(true);
        start(Set.of());
        processor.setProcessingDelay(Duration.ofMillis(200));
        long t0 = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            send("s" + i, order("s" + i, 0));
        }
        await(() -> processor.stats().processed() == 5, "5 records");
        // 5 records x 200 ms; the floor allows timer slack (CI measured 0.8997 s once) and still proves the delay applies.
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThanOrEqualTo(Duration.ofMillis(800));
    }

    @Test
    void aFailedDependencyAfterFiveAttemptsSendsTheRecordToTheDlq() throws Exception {
        createTable(true);
        pricing.close();
        start(Set.of());
        send("d", order("d", 0));
        await(() -> processor.stats().dlq() == 1, "DLQ after retries");
        assertThat(rows()).isZero();
        assertThat(dlqKeys()).containsExactly("d");
        pricing = PricingService.start(InetAddress.getLoopbackAddress()); // for tearDown
    }

    @Test
    void crashStopsWithoutCommittingAndIsSurvivable() throws Exception {
        createTable(true);
        start(Set.of());
        processor.setProcessingDelay(Duration.ofMillis(100));
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            keys.add("c" + i);
            send("c" + i, order("c" + i, 0));
        }
        await(() -> processor.stats().processed() >= 3, "some processing");
        processor.crash();
        assertThat(processor.stats().alive()).isFalse();
        assertThat(rows()).isLessThan(30);

        // a new instance in the same group finishes the work, with no duplicates
        start(Set.of());
        await(() -> {
            try {
                return rows() == 30;
            } catch (SQLException e) {
                return false;
            }
        }, "all 30 effects after restart");
    }
}
