package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The lz4 and snappy libraries are forced above the versions kafka-clients brings (gradle/libs.versions.toml); this
 * checks that records still survive a compressed round trip through a real broker.
 */
class CompressionCodecTest extends IntegrationTestBase {

    @ParameterizedTest
    @ValueSource(strings = {"lz4", "snappy"})
    void compressedRecordsRoundTrip(String codec) throws Exception {
        String topic = "codec-" + codec;
        KafkaFixture.createTopic(topic, 1);
        Properties p = KafkaFixture.props();
        p.put("key.serializer", ByteArraySerializer.class.getName());
        p.put("value.serializer", ByteArraySerializer.class.getName());
        p.put("compression.type", codec);
        List<String> sent = new ArrayList<>();
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(p)) {
            for (int i = 0; i < 50; i++) {
                String value = i + "-" + "compressible ".repeat(100);
                sent.add(value);
                producer.send(new ProducerRecord<>(topic, value.getBytes(StandardCharsets.UTF_8))).get();
            }
        }
        List<String> received = new ArrayList<>();
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaFixture.consumer("codec-" + codec)) {
            TopicPartition tp = new TopicPartition(topic, 0);
            consumer.assign(List.of(tp));
            consumer.seekToBeginning(List.of(tp));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (received.size() < sent.size() && System.nanoTime() < deadline) {
                for (ConsumerRecord<byte[], byte[]> r : consumer.poll(Duration.ofMillis(500))) {
                    received.add(new String(r.value(), StandardCharsets.UTF_8));
                }
            }
        }
        assertThat(received).isEqualTo(sent);
    }
}
