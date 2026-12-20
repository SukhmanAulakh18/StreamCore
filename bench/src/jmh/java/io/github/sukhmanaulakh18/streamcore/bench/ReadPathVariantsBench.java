package io.github.sukhmanaulakh18.streamcore.bench;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Three ways to scan the same 64 MiB sealed log in the page cache: the engine's {@code Log.read}, a benchmark-only
 * {@code FileChannel} reader with one reused 64 KiB buffer and one CRC32C instance, and a benchmark-only mmap reader.
 * All return equal {@code Record}s (checked by {@code SegmentScannerTest}). One operation = one full scan.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Thread)
public class ReadPathVariantsBench {

    @Param({"100", "1024"})
    public int recordSize;

    private Path dir;
    private Log log;
    private SegmentScanner engine;
    private SegmentScanner channel;
    private SegmentScanner mapped;
    private long records;
    private long userBytes;

    @Setup(Level.Trial)
    public void trial() throws IOException {
        dir = BenchFiles.tempDir("ReadPathVariantsBench");
        var cfg = BenchFiles.config(FlushPolicy.OS_PAGE_CACHE, 16 << 20, 4096);
        records = BenchFiles.populate(dir, cfg, recordSize, 64L << 20);
        userBytes = records * (BenchFiles.KEY_BYTES + recordSize);
        log = Log.open(dir, cfg);
        engine = new SegmentScanner.Engine(log, 64 * 1024);
        channel = new SegmentScanner.ChannelReused(dir, 64 * 1024);
        mapped = new SegmentScanner.Mapped(dir);
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        channel.close();
        mapped.close();
        log.close();
        BenchFiles.deleteTree(dir);
    }

    @Benchmark
    public void engineLogRead(Counters c, Blackhole bh) throws IOException {
        engine.scan(bh::consume);
        c.records += records;
        c.bytes += userBytes;
    }

    @Benchmark
    public void channelReusedBuffer(Counters c, Blackhole bh) throws IOException {
        channel.scan(bh::consume);
        c.records += records;
        c.bytes += userBytes;
    }

    @Benchmark
    public void mmap(Counters c, Blackhole bh) throws IOException {
        mapped.scan(bh::consume);
        c.records += records;
        c.bytes += userBytes;
    }
}
