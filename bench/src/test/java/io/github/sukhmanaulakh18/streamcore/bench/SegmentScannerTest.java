package io.github.sukhmanaulakh18.streamcore.bench;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.log.FlushPolicy;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentScannerTest {

    private static List<Record> scan(SegmentScanner s) throws IOException {
        List<Record> out = new ArrayList<>();
        s.scan(out::add);
        return out;
    }

    private void check(Path dir, int valueBytes, long totalBytes, int segmentBytes, int window) throws IOException {
        LogConfig cfg = BenchFiles.config(FlushPolicy.OS_PAGE_CACHE, segmentBytes, 1024);
        long count = BenchFiles.populate(dir, cfg, valueBytes, totalBytes);
        try (Log log = Log.open(dir, cfg);
                SegmentScanner engine = new SegmentScanner.Engine(log, 64 * 1024);
                SegmentScanner channel = new SegmentScanner.ChannelReused(dir, window);
                SegmentScanner mapped = new SegmentScanner.Mapped(dir)) {
            List<Record> expected = scan(engine);
            assertThat(expected).hasSize((int) count);
            assertThat(scan(channel)).isEqualTo(expected);
            assertThat(scan(mapped)).isEqualTo(expected);
            // scanning twice gives the same answer (readers hold no state between scans)
            assertThat(scan(channel)).isEqualTo(expected);
        }
    }

    @Test
    void smallRecordsAcrossSeveralSegments(@TempDir Path dir) throws IOException {
        check(dir, 100, 600_000, 100_000, 64 * 1024);
    }

    @Test
    void recordsStraddlingTheReadWindow(@TempDir Path dir) throws IOException {
        check(dir, 1000, 300_000, 120_000, 4 * 1024 + 7);
    }

    @Test
    void recordLargerThanTheWindowGrowsIt(@TempDir Path dir) throws IOException {
        check(dir, 16 * 1024, 200_000, 100_000, 1024);
    }
}
