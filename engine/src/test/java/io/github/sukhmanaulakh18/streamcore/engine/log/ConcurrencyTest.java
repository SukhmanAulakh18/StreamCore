package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.small;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class ConcurrencyTest {

    @TempDir
    Path dir;

    @Test
    @Timeout(60)
    void concurrentWritersGetUniqueContiguousOffsetsAndReadersNeverSeePartialRecords() throws Exception {
        int writers = 4;
        int perWriter = 500;
        LogConfig config = small().withFlushPolicy(FlushPolicy.OS_PAGE_CACHE);
        try (Log log = Log.open(dir, config)) {
            ExecutorService pool = Executors.newFixedThreadPool(writers + 2);
            Set<Long> offsets = ConcurrentHashMap.newKeySet();
            AtomicBoolean done = new AtomicBoolean();
            List<Future<?>> writes = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int writer = w;
                writes.add(pool.submit(() -> {
                    for (int i = 0; i < perWriter; i++) {
                        // value = writer id + sequence, so readers can check per-writer order
                        byte[] value = ByteBuffer.allocate(8).putInt(writer).putInt(i).array();
                        assertThat(offsets.add(log.append(null, value))).isTrue();
                    }
                    return null;
                }));
            }
            List<Future<?>> reads = new ArrayList<>();
            for (int r = 0; r < 2; r++) {
                reads.add(pool.submit(() -> {
                    long offset = 0;
                    int[] lastSeq = new int[writers];
                    java.util.Arrays.fill(lastSeq, -1);
                    while (!done.get() || offset < log.endOffset()) {
                        for (Record rec : log.read(offset, 4096)) {
                            assertThat(rec.offset()).isEqualTo(offset);
                            ByteBuffer v = ByteBuffer.wrap(rec.value());
                            int writer = v.getInt();
                            int seq = v.getInt();
                            assertThat(seq).isEqualTo(lastSeq[writer] + 1);
                            lastSeq[writer] = seq;
                            offset++;
                        }
                    }
                    return offset;
                }));
            }
            for (Future<?> f : writes) f.get();
            done.set(true);
            for (Future<?> f : reads) assertThat(f.get()).isEqualTo((long) writers * perWriter);
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            assertThat(offsets).hasSize(writers * perWriter);
            assertThat(offsets.stream().mapToLong(Long::longValue).max().orElseThrow()).isEqualTo(writers * perWriter - 1L);
            log.verify();
        }
    }
}
