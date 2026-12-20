package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.SecurityConfigs;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * The only class in the control plane that writes records to a user's Kafka cluster (ADR-0014, ADR-0019; a source
 * scan test enforces that nothing outside this package uses a producer). Idempotent, {@code acks=all}. A failed send
 * is remembered and thrown by the next {@link #send} or {@link #flush}.
 */
final class ReplayProducer implements AutoCloseable {

    private final KafkaProducer<byte[], byte[]> producer;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    ReplayProducer(ClusterConnection target, StreamcoreProperties properties) {
        Properties p = new Properties();
        p.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, target.bootstrapServers());
        p.put(CommonClientConfigs.CLIENT_ID_CONFIG, "streamcore-replay");
        p.put(CommonClientConfigs.REQUEST_TIMEOUT_MS_CONFIG, properties.kafka().requestTimeoutMs());
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, Math.max(30_000, properties.kafka().requestTimeoutMs() * 3));
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, properties.kafka().defaultApiTimeoutMs());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        p.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        p.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        p.putAll(SecurityConfigs.build(target));
        p.put("enable.metrics.push", false);
        this.producer = new KafkaProducer<>(p);
    }

    void send(ProducerRecord<byte[], byte[]> record) {
        throwIfFailed();
        producer.send(record, (metadata, error) -> {
            if (error != null) {
                failure.compareAndSet(null, error);
            }
        });
    }

    /** Waits until every record sent so far is acknowledged by all in-sync replicas, or throws. */
    void flush() {
        producer.flush();
        throwIfFailed();
    }

    void throwIfFailed() {
        Throwable t = failure.get();
        if (t != null) {
            throw t instanceof KafkaException k ? k : new KafkaException(t);
        }
    }

    /** Closes after flushing what is already sent. */
    @Override
    public void close() {
        producer.close(Duration.ofSeconds(5));
    }

    /** Closes at once and drops anything not yet sent (a worker that is being stopped like a crash). */
    void abort() {
        producer.close(Duration.ZERO);
    }
}
