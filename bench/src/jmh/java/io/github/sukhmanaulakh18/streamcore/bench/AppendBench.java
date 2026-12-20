package io.github.sukhmanaulakh18.streamcore.bench;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Append throughput with OS_PAGE_CACHE (no fsync).
 * One operation is one {@code Log.append(List)} call of {@code batch} records; {@code recordSize} is the value size and
 * keys are 8 bytes. A fresh log per iteration bounds the disk footprint. JMH also reports {@code records} and
 * {@code bytes} (key + value) per second as secondary results.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 2, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Thread)
public class AppendBench {

    @Param({"100", "1024", "16384"})
    public int recordSize;

    @Param({"1", "16", "256"})
    public int batch;

    @Param({"OS_PAGE_CACHE"})
    public FlushPolicy flushPolicy;

    private Path dir;
    private Log log;
    private List<Log.Entry> entries;

    @Setup(Level.Trial)
    public void trial() {
        entries = BenchFiles.entries(batch, recordSize, 1);
    }

    @Setup(Level.Iteration)
    public void iteration() throws IOException {
        dir = BenchFiles.tempDir("AppendBench");
        log = Log.open(dir, BenchFiles.config(flushPolicy, 64 << 20, 4096));
    }

    @TearDown(Level.Iteration)
    public void tearDownIteration() throws IOException {
        log.close();
        BenchFiles.deleteTree(dir);
    }

    @Benchmark
    public void append(Counters c, Blackhole bh) throws IOException {
        bh.consume(log.append(entries));
        c.records += batch;
        c.bytes += (long) batch * (BenchFiles.KEY_BYTES + recordSize);
    }
}
