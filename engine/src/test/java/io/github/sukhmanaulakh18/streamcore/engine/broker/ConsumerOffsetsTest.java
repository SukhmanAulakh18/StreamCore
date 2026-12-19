package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsumerOffsetsTest {
    @TempDir
    Path dir;

    private static BrokerConfig config() {
        LogConfig lc = LogConfig.defaults().withMaxRecordBytes(512).withSegmentBytes(1024).withIndexIntervalBytes(128);
        return BrokerConfig.defaults().withLogConfig(lc);
    }

    private static void produce(Broker broker, String topic, int partition, int n) throws IOException {
        for (int i = 0; i < n; i++) broker.produce(topic, partition, null, ("v" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static TopicPartition tp(String t, int p) {
        return new TopicPartition(t, p);
    }

    @Test
    void commitThenReadBackAndSurviveReopen() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            produce(broker, "t", 0, 5);
            produce(broker, "t", 1, 3);
            assertThat(broker.committedOffset("g", tp("t", 0))).isEmpty();
            assertThat(broker.committedOffsets("g")).isEmpty();
            broker.commitOffsets("g", Map.of(tp("t", 0), 4L, tp("t", 1), 2L));
            assertThat(broker.committedOffset("g", tp("t", 0))).hasValue(4);
            assertThat(broker.committedOffsets("g")).containsEntry(tp("t", 0), 4L).containsEntry(tp("t", 1), 2L);
        }
        try (Broker broker = Broker.open(dir, config())) {
            assertThat(broker.committedOffset("g", tp("t", 0))).hasValue(4);
            assertThat(broker.committedOffset("g", tp("t", 1))).hasValue(2);
        }
    }

    @Test
    void groupsAreIndependent() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 1);
            produce(broker, "t", 0, 10);
            broker.commitOffsets("a", Map.of(tp("t", 0), 3L));
            broker.commitOffsets("b", Map.of(tp("t", 0), 7L));
            assertThat(broker.committedOffset("a", tp("t", 0))).hasValue(3);
            assertThat(broker.committedOffset("b", tp("t", 0))).hasValue(7);
        }
    }

    @Test
    void laterCommitOverwritesAndOtherPartitionsMerge() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            produce(broker, "t", 0, 10);
            produce(broker, "t", 1, 10);
            broker.commitOffsets("g", Map.of(tp("t", 0), 2L));
            broker.commitOffsets("g", Map.of(tp("t", 0), 6L));
            assertThat(broker.committedOffset("g", tp("t", 0))).hasValue(6);
            broker.commitOffsets("g", Map.of(tp("t", 1), 1L));
            assertThat(broker.committedOffset("g", tp("t", 0))).hasValue(6);
            assertThat(broker.committedOffset("g", tp("t", 1))).hasValue(1);
        }
    }

    @Test
    void validation() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            produce(broker, "t", 0, 5);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of(tp("nope", 0), 0L)))
                    .isInstanceOf(UnknownTopicException.class);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of(tp("t", 9), 0L)))
                    .isInstanceOf(InvalidPartitionException.class);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of(tp("t", 0), -1L)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of(tp("t", 0), 6L)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("cannot commit offset 6 beyond end 5");
            assertThatThrownBy(() -> broker.commitOffsets("__x", Map.of(tp("t", 0), 1L)))
                    .isInstanceOf(InvalidNameException.class);
            assertThatThrownBy(() -> broker.commitOffsets("a/b", Map.of(tp("t", 0), 1L)))
                    .isInstanceOf(InvalidNameException.class);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> broker.committedOffset("a/b", tp("t", 0))).isInstanceOf(InvalidNameException.class);
        }
    }

    @Test
    void rejectedCallStoresNothing() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 2);
            produce(broker, "t", 0, 5);
            assertThatThrownBy(() -> broker.commitOffsets("g", Map.of(tp("t", 0), 2L, tp("t", 1), 1L)))
                    .isInstanceOf(IllegalArgumentException.class); // partition 1 is empty, so 1 > end 0
            assertThat(broker.committedOffsets("g")).isEmpty();
            assertThat(dir.resolve("offsets/g.offsets")).doesNotExist();
        }
    }

    @Test
    void committingEndOffsetIsAllowedAndLagIsCorrect() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 1);
            produce(broker, "t", 0, 10);
            TopicPartition p = tp("t", 0);
            assertThat(broker.lag("g", p)).isEqualTo(10); // no commit: end - start
            broker.commitOffsets("g", Map.of(p, 4L));
            assertThat(broker.lag("g", p)).isEqualTo(6);
            broker.commitOffsets("g", Map.of(p, 10L)); // exactly the end offset: caught up
            assertThat(broker.lag("g", p)).isZero();
        }
    }

    @Test
    void leftoverTempFileIsDeletedAndCommittedValuesIntact() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 1);
            produce(broker, "t", 0, 5);
            broker.commitOffsets("g", Map.of(tp("t", 0), 3L));
        }
        Path tmp = dir.resolve("offsets/g.offsets.tmp");
        Files.write(tmp, new byte[] {1, 2, 3, 4, 5});
        try (Broker broker = Broker.open(dir, config())) {
            assertThat(tmp).doesNotExist();
            assertThat(broker.committedOffset("g", tp("t", 0))).hasValue(3);
        }
    }

    @Test
    void corruptFileFailsOpen() throws IOException {
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", 1);
            produce(broker, "t", 0, 5);
            broker.commitOffsets("g", Map.of(tp("t", 0), 3L));
        }
        Path f = dir.resolve("offsets/g.offsets");
        byte[] data = Files.readAllBytes(f);
        data[data.length / 2] ^= 0x01;
        Files.write(f, data);
        assertThatThrownBy(() -> Broker.open(dir, config()))
                .isInstanceOf(CorruptLogException.class)
                .hasMessageContaining("g.offsets");
    }

    @Test
    void concurrentCommitsToDifferentPartitions() throws Exception {
        int threads = 8;
        int rounds = 200;
        try (Broker broker = Broker.open(dir, config())) {
            broker.createTopic("t", threads);
            for (int p = 0; p < threads; p++) produce(broker, "t", p, rounds);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            List<Thread> ts = new ArrayList<>();
            for (int p = 0; p < threads; p++) {
                TopicPartition part = tp("t", p);
                Thread th = new Thread(() -> {
                    try {
                        start.await();
                        for (long o = 1; o <= rounds; o++) broker.commitOffsets("g", Map.of(part, o));
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                ts.add(th);
                th.start();
            }
            start.countDown();
            for (Thread th : ts) th.join();
            assertThat(failure.get()).isNull();
            for (int p = 0; p < threads; p++) assertThat(broker.committedOffset("g", tp("t", p))).hasValue(rounds);
        }
        try (Broker broker = Broker.open(dir, config())) {
            for (int p = 0; p < threads; p++) assertThat(broker.committedOffset("g", tp("t", p))).hasValue(rounds);
        }
    }
}
