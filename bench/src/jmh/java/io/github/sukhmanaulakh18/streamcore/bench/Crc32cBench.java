package io.github.sukhmanaulakh18.streamcore.bench;

import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/**
 * CRC32C over {@code size} bytes: a new instance per call (what the engine does per record) versus a reused one.
 * Sizes are the CRC range of a record with an 8-byte key and a 100 B / 1 KiB / 16 KiB value (26 B of header after the
 * crc field + 8 B key) plus 64 KiB.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Thread)
public class Crc32cBench {

    @Param({"134", "1058", "16418", "65536"})
    public int size;

    private byte[] data;
    private CRC32C reused;

    @Setup(Level.Trial)
    public void setup() {
        data = new byte[size];
        for (int i = 0; i < size; i++) data[i] = (byte) (i * 131 + 17);
        reused = new CRC32C();
    }

    @Benchmark
    public void newInstance(Blackhole bh) {
        CRC32C crc = new CRC32C();
        crc.update(data, 0, data.length);
        bh.consume(crc.getValue());
    }

    @Benchmark
    public void reusedInstance(Blackhole bh) {
        reused.reset();
        reused.update(data, 0, data.length);
        bh.consume(reused.getValue());
    }
}
