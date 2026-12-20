package io.github.sukhmanaulakh18.streamcore.bench;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Engine reads over a 64 MiB log (16 MiB segments, 100-byte values) for three index intervals: a full sequential scan
 * in 64 KiB chunks, and single-record reads at random offsets (index lookup plus a forward scan of up to one index
 * interval). The data is in the OS page cache, so this measures CPU and syscall cost, not the disk.
 * The setup prints the index size per interval ({@code INDEXSIZE} lines).
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Thread)
public class ReadBench {

    private static final int VALUE_BYTES = 100;
    private static final long LOG_BYTES = 64L << 20;

    @Param({"1024", "4096", "65536"})
    public int indexInterval;

    private Path dir;
    private Log log;
    private long records;
    private long userBytes;
    private SplittableRandom random;

    @Setup(Level.Trial)
    public void trial() throws IOException {
        dir = BenchFiles.tempDir("ReadBench");
        var cfg = BenchFiles.config(FlushPolicy.OS_PAGE_CACHE, 16 << 20, indexInterval);
        records = BenchFiles.populate(dir, cfg, VALUE_BYTES, LOG_BYTES);
        userBytes = records * (BenchFiles.KEY_BYTES + VALUE_BYTES);
        System.out.println("INDEXSIZE indexInterval=" + indexInterval + " indexBytes=" + BenchFiles.indexBytes(dir)
                + " logBytes=" + BenchFiles.logBytes(dir) + " records=" + records);
        log = Log.open(dir, cfg);
        random = new SplittableRandom(42);
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        log.close();
        BenchFiles.deleteTree(dir);
    }

    /** One operation = one full scan of the log. */
    @Benchmark
    public void sequentialScan(Counters c, Blackhole bh) throws IOException {
        long offset = log.startOffset();
        while (true) {
            List<Record> batch = log.read(offset, 64 * 1024);
            if (batch.isEmpty()) break;
            for (Record r : batch) bh.consume(r);
            offset = batch.getLast().offset() + 1;
        }
        c.records += records;
        c.bytes += userBytes;
    }

    /** One operation = one record read at a uniformly random offset. */
    @Benchmark
    public void randomRead(Counters c, Blackhole bh) throws IOException {
        long offset = random.nextLong(records);
        bh.consume(log.read(offset, 1));
        c.records += 1;
        c.bytes += BenchFiles.KEY_BYTES + VALUE_BYTES;
    }
}
