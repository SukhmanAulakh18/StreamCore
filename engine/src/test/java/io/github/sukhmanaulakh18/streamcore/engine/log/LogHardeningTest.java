package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for audit findings #1 (lowered maxRecordBytes), #3 (mid-file corruption) and truncate fail-stop. */
class LogHardeningTest {

    @TempDir
    Path dir;

    @Test
    void loweringMaxRecordBytesNeverDropsAcknowledgedRecords() throws IOException {
        byte[] big = new byte[600 * 1024];
        java.util.Arrays.fill(big, (byte) 7);
        long end;
        try (Log log = Log.open(dir, LogConfig.defaults())) {
            log.append(TestLogs.bytes("small"), TestLogs.bytes("a"));
            log.append(TestLogs.bytes("big"), big);
            log.append(TestLogs.bytes("after"), TestLogs.bytes("b"));
            end = log.endOffset();
        }
        LogConfig lowered = LogConfig.defaults().withMaxRecordBytes(512 * 1024);
        try (Log log = Log.open(dir, lowered)) {
            assertThat(log.endOffset()).isEqualTo(end);
            List<Record> got = log.read(1, 2 << 20);
            assertThat(got.getFirst().value()).isEqualTo(big);
            log.verify();
            assertThatThrownBy(() -> log.append(TestLogs.bytes("k"), big)).isInstanceOf(RecordTooLargeException.class);
        }
    }

    @Test
    void midFileCorruptionInActiveSegmentIsReportedNotTruncated() throws IOException {
        LogConfig cfg = LogConfig.defaults().withFlushPolicy(FlushPolicy.OS_PAGE_CACHE);
        try (Log log = Log.open(dir, cfg)) {
            for (int i = 0; i < 5000; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i));
        }
        Path file = TestLogs.files(dir, ".log").getLast();
        long pos = 0;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            for (int i = 0; i < 10; i++) {
                raf.seek(pos);
                pos += RecordFormat.LENGTH_FIELD + raf.readInt();
            }
            long flip = pos + RecordFormat.MIN_RECORD_SIZE; // inside record 10's key/value bytes
            raf.seek(flip);
            int b = raf.read();
            raf.seek(flip);
            raf.write(b ^ 0xFF);
        }
        long size = file.toFile().length();
        assertThatThrownBy(() -> Log.open(dir, cfg)).isInstanceOf(CorruptLogException.class);
        assertThat(file.toFile().length()).as("file must be left untouched").isEqualTo(size);
    }

    @Test
    void failedTruncateStopsTheLog() throws IOException {
        Log log = Log.open(dir, TestLogs.small());
        try {
            for (int i = 0; i < 60; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i + "-" + "x".repeat(60)));
            log.setCrashHook(s -> {
                if (s == 2) throw new IllegalStateException("simulated failure");
            });
            assertThatThrownBy(() -> log.truncateTo(17)).hasMessageContaining("simulated failure");
            assertThatThrownBy(() -> log.append(TestLogs.bytes("k"), TestLogs.bytes("v"))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> log.read(0, 100)).isInstanceOf(IllegalStateException.class);
        } finally {
            log.close();
        }
    }

    /** Audit #12: retention was implemented but never invoked; it now runs when a segment is sealed. */
    @Test
    void retentionBytesDeletesOldSegmentsAfterRolls() throws IOException {
        LogConfig cfg = TestLogs.small().withRetentionBytes(3000);
        try (Log log = Log.open(dir, cfg)) {
            for (int i = 0; i < 200; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i + "-" + "x".repeat(60)));
            assertThat(log.startOffset()).isGreaterThan(0);
            assertThat(log.sizeBytes()).isLessThanOrEqualTo(3000 + 1024);
            assertThat(log.endOffset()).isEqualTo(200);
            assertThatThrownBy(() -> log.read(0, 100)).isInstanceOf(OffsetOutOfRangeException.class);
            assertThat(log.read(log.startOffset(), 100)).isNotEmpty();
            assertThat(TestLogs.files(dir, ".log")).hasSize(log.segmentCount());
        }
    }
}
