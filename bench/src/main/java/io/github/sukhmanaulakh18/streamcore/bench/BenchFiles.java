package io.github.sukhmanaulakh18.streamcore.bench;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Helpers shared by the benchmarks and their tests: temp directories and deterministic test data. */
public final class BenchFiles {

    /** Key bytes on every benchmark record. The "record size" of a suite is the value size. */
    public static final int KEY_BYTES = 8;

    private BenchFiles() {}

    /** Creates a fresh directory under {@code bench.dir} (system property) or the JVM temp directory. */
    public static Path tempDir(String prefix) throws IOException {
        String base = System.getProperty("bench.dir");
        return base == null ? Files.createTempDirectory(prefix) : Files.createTempDirectory(Path.of(base), prefix);
    }

    public static void deleteTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    public static LogConfig config(FlushPolicy policy, int segmentBytes, int indexIntervalBytes) {
        return LogConfig.defaults().withFlushPolicy(policy).withMaxRecordBytes(Math.min(1 << 20, segmentBytes))
                .withSegmentBytes(segmentBytes)
                .withIndexIntervalBytes(indexIntervalBytes);
    }

    /** {@code count} deterministic entries: an 8-byte key and a {@code valueBytes} value, never reused arrays between entries. */
    public static List<Log.Entry> entries(int count, int valueBytes, long seed) {
        List<Log.Entry> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] key = new byte[KEY_BYTES];
            byte[] value = new byte[valueBytes];
            long x = seed + i;
            for (int b = 0; b < KEY_BYTES; b++) key[b] = (byte) (x >>> (8 * b));
            for (int b = 0; b < valueBytes; b++) value[b] = (byte) (x * 31 + b);
            out.add(new Log.Entry(1_700_000_000_000L + i, key, value));
        }
        return out;
    }

    /** Writes about {@code totalBytes} of records into {@code dir}, closes the log (flushing it) and returns the record count. */
    public static long populate(Path dir, LogConfig config, int valueBytes, long totalBytes) throws IOException {
        long perRecord = (long) KEY_BYTES + valueBytes + 34; // 34 = fixed record overhead, see docs/engine/storage-format.md
        long count = Math.max(1, totalBytes / perRecord);
        int batch = 256;
        try (Log log = Log.open(dir, config)) {
            List<Log.Entry> entries = entries(batch, valueBytes, 7);
            for (long done = 0; done < count; done += batch) {
                int n = (int) Math.min(batch, count - done);
                log.append(n == batch ? entries : entries.subList(0, n));
            }
        }
        return count;
    }

    /** Sum of the sizes of all {@code .log} files in {@code dir}. */
    public static long logBytes(Path dir) throws IOException {
        return sumSize(dir, ".log");
    }

    public static long indexBytes(Path dir) throws IOException {
        return sumSize(dir, ".index");
    }

    private static long sumSize(Path dir, String suffix) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(suffix)).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).sum();
        }
    }
}
