package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;

/** A send counts only once Kafka acknowledges it, and a producer failure fails the run. No Docker. */
class SenderTest {
    private static final int EVENTS = 5;

    /** Acknowledges the first {@code okSends} sends and fails the rest. */
    private static MockProducer<byte[], byte[]> producer(int okSends) {
        AtomicInteger n = new AtomicInteger();
        return new MockProducer<byte[], byte[]>(true, null, new ByteArraySerializer(), new ByteArraySerializer()) {
            @Override
            public synchronized Future<RecordMetadata> send(ProducerRecord<byte[], byte[]> record, Callback callback) {
                if (n.incrementAndGet() <= okSends) return super.send(record, callback);
                KafkaException e = new KafkaException("broker down");
                callback.onCompletion(null, e);
                return CompletableFuture.failedFuture(e);
            }
        };
    }

    private static Sender sender(MockProducer<byte[], byte[]> p) {
        return new Sender(p, "orders", System.nanoTime() + 30_000_000_000L, CancellationToken.NONE);
    }

    private static EventGenerator events() {
        return new EventGenerator("duplicate", "", 3, 1, 1, Schedule.constant(EVENTS, 1000), EventGenerator.Faults.NONE);
    }

    @Test
    void everyAcknowledgedEventIsRecordedAsSent() {
        Expected exp = new Expected();
        Sender.Result r = sender(producer(EVENTS)).run(events(), exp);
        assertThat(r.sent()).isEqualTo(EVENTS);
        assertThat(exp.validCount()).isEqualTo(EVENTS);
    }

    @Test
    void failedSendsAreNotRecordedAsSentAndFailTheRun() {
        Expected exp = new Expected();
        assertThatThrownBy(() -> sender(producer(2)).run(events(), exp))
                .isInstanceOf(LabException.class)
                .hasMessageContaining("3 send(s) were not acknowledged")
                .hasMessageContaining("not consumer loss");
        assertThat(exp.validCount()).isEqualTo(2);
    }
}
