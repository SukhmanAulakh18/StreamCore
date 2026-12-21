package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for audit findings #7 (batch produce had no timeout) and #20c (no broker-wide partition cap). */
@Timeout(30)
class BrokerHardeningTest {

    @TempDir
    Path dir;

    @Test
    void produceBatchTimesOutWhenTheWriterIsStalled() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (Broker broker = Broker.open(dir, BrokerConfig.defaults())) {
            broker.setAppenderDecorator(real -> entries -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return real.append(entries);
            });
            broker.createTopic("t", 1);
            long start = System.nanoTime();
            try {
                assertThatThrownBy(() -> broker.produceBatch("t", 0, List.of(Log.Entry.of(null, new byte[] {1})), Duration.ofMillis(200)))
                        .isInstanceOf(TimeoutException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            } finally {
                release.countDown(); // lets close() drain the stalled request
            }
        }
    }

    @Test
    void createTopicIsRejectedBeyondTheBrokerWidePartitionCap() throws Exception {
        try (Broker broker = Broker.open(dir, BrokerConfig.defaults().withMaxTotalPartitions(5))) {
            broker.createTopic("a", 3);
            broker.createTopic("b", 2);
            assertThatThrownBy(() -> broker.createTopic("c", 1))
                    .isInstanceOf(InvalidPartitionException.class)
                    .hasMessageContaining("broker-wide limit");
            assertThat(broker.hasTopic("c")).isFalse();
        }
    }
}
