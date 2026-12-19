package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordTooLargeException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class BrokerProduceTest {
    @TempDir
    Path dir;

    private static BrokerConfig config() {
        LogConfig lc = LogConfig.defaults()
                .withMaxRecordBytes(512)
                .withSegmentBytes(64 * 1024)
                .withFlushPolicy(FlushPolicy.EVERY_APPEND);
        return BrokerConfig.defaults().withLogConfig(lc);
    }

    private static byte[] value(int thread, int seq) {
        return ByteBuffer.allocate(8).putInt(thread).putInt(seq).array();
    }

    private static List<Record> readAll(Broker b, String topic, int partition) throws IOException {
        List<Record> all = new ArrayList<>();
        long off = 0;
        while (true) {
            List<Record> r = b.fetch(topic, partition, off, 1 << 16);
            if (r.isEmpty()) return all;
            all.addAll(r);
            off = r.getLast().offset() + 1;
        }
    }

    @Test
    void concurrentSyncProducersKeepPerThreadOrder() throws Exception {
        final int threads = 8;
        final int per = 300;
        TopicPartition tp = new TopicPartition("t", 0);
        try (Broker b = Broker.open(dir, config())) {
            b.createTopic("t", 1);
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
            List<Thread> ts = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int id = t;
                Thread th = new Thread(() -> {
                    try {
                        for (int i = 0; i < per; i++) {
                            while (true) {
                                try {
                                    b.produce("t", 0, null, value(id, i));
                                    break;
                                } catch (BrokerOverloadedException e) {
                                    Thread.yield();
                                }
                            }
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                });
                ts.add(th);
                th.start();
            }
            for (Thread th : ts) th.join();
            assertThat(errors).isEmpty();
            List<Record> all = readAll(b, "t", 0);
            assertThat(all).hasSize(threads * per);
            int[] next = new int[threads];
            for (Record r : all) {
                ByteBuffer bb = ByteBuffer.wrap(r.value());
                int id = bb.getInt();
                int seq = bb.getInt();
                assertThat(seq).isEqualTo(next[id]++);
            }
            long batches = b.writer(tp).batchesWritten();
            assertThat(batches).as("batches written for %d records: %d", threads * per, batches).isLessThanOrEqualTo(threads * per);
        }
    }

    @Test
    void oversizeRecordIsRejectedSynchronouslyAndPartitionStaysUsable() throws IOException {
        try (Broker b = Broker.open(dir, config())) {
            b.createTopic("t", 1);
            assertThatThrownBy(() -> b.produce("t", 0, null, new byte[1000])).isInstanceOf(RecordTooLargeException.class);
            assertThat(b.produce("t", 0, null, new byte[10]).offset()).isZero();
        }
    }

    @Test
    void produceAsyncAfterCloseThrows() throws IOException {
        Broker b = Broker.open(dir, config());
        b.createTopic("t", 1);
        b.close();
        assertThatThrownBy(() -> b.produceAsync("t", 0, null, new byte[1])).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void acknowledgedAsyncProducesSurviveReopen() throws Exception {
        try (Broker b = Broker.open(dir, config())) {
            b.createTopic("t", 1);
            List<CompletableFuture<ProduceResult>> fs = new ArrayList<>();
            for (int i = 0; i < 100; i++) fs.add(b.produceAsync("t", 0, null, value(0, i)));
            for (int i = 0; i < 100; i++) assertThat(fs.get(i).get().offset()).isEqualTo(i);
        }
        try (Broker b = Broker.open(dir, config())) {
            List<Record> all = readAll(b, "t", 0);
            assertThat(all).hasSize(100);
            for (int i = 0; i < 100; i++) assertThat(ByteBuffer.wrap(all.get(i).value()).getInt(4)).isEqualTo(i);
        }
    }
}
