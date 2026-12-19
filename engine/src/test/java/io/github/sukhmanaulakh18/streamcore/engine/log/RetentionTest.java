package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.files;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.small;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetentionTest {

    @TempDir
    Path dir;

    @Test
    void deletesOldestSegmentsUntilUnderTheSizeLimit() throws Exception {
        try (Log log = Log.open(dir, small().withRetentionBytes(2048))) {
            for (int i = 0; i < 300; i++) log.append(null, bytes("value-" + i));
            long before = log.sizeBytes();
            int deleted = log.enforceRetention(Instant.now());
            assertThat(deleted).isPositive();
            assertThat(log.sizeBytes()).isLessThanOrEqualTo(2048).isLessThan(before);
            assertThat(log.startOffset()).isPositive();
            assertThat(files(dir, ".log")).hasSize(log.segmentCount());
            assertThatThrownBy(() -> log.read(0, 100)).isInstanceOf(OffsetOutOfRangeException.class);
            assertThat(log.read(log.startOffset(), 1).getFirst().offset()).isEqualTo(log.startOffset());
        }
    }

    @Test
    void deletesSegmentsOlderThanTheTimeLimit() throws Exception {
        try (Log log = Log.open(dir, small().withRetentionTime(Duration.ofHours(1)))) {
            for (int i = 0; i < 300; i++) log.append(null, bytes("value-" + i));
            Path oldest = files(dir, ".log").getFirst();
            Files.setLastModifiedTime(oldest, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
            assertThat(log.enforceRetention(Instant.now())).isEqualTo(1);
            assertThat(Files.exists(oldest)).isFalse();
        }
    }

    @Test
    void neverDeletesTheActiveSegment() throws Exception {
        try (Log log = Log.open(dir, small().withRetentionBytes(0))) {
            for (int i = 0; i < 300; i++) log.append(null, bytes("value-" + i));
            log.enforceRetention(Instant.now());
            assertThat(log.segmentCount()).isEqualTo(1);
            assertThat(log.read(log.startOffset(), 1)).isNotEmpty();
        }
    }

    @Test
    void retentionSurvivesReopen() throws Exception {
        long start;
        try (Log log = Log.open(dir, small().withRetentionBytes(2048))) {
            for (int i = 0; i < 300; i++) log.append(null, bytes("value-" + i));
            log.enforceRetention(Instant.now());
            start = log.startOffset();
        }
        try (Log log = Log.open(dir, small())) {
            assertThat(log.startOffset()).isEqualTo(start);
            assertThat(log.endOffset()).isEqualTo(300);
        }
    }
}
