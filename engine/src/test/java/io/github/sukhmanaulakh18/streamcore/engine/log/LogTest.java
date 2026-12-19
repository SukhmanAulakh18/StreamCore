package io.github.sukhmanaulakh18.streamcore.engine.log;

import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.bytes;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.files;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.small;
import static io.github.sukhmanaulakh18.streamcore.engine.log.TestLogs.str;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogTest {

    @TempDir
    Path dir;

    @Test
    void newLogIsEmpty() throws Exception {
        try (Log log = Log.open(dir, small())) {
            assertThat(log.startOffset()).isZero();
            assertThat(log.endOffset()).isZero();
            assertThat(log.read(0, 1024)).isEmpty();
        }
    }

    @Test
    void offsetsStartAtZeroAndIncreaseByOne() throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < 10; i++) {
                assertThat(log.append(null, bytes("v" + i))).isEqualTo(i);
            }
            assertThat(log.endOffset()).isEqualTo(10);
        }
    }

    @Test
    void batchAppendReturnsFirstOffsetAndKeepsOrder() throws Exception {
        try (Log log = Log.open(dir, small())) {
            log.append(null, bytes("first"));
            long first = log.append(List.of(
                    Log.Entry.of(bytes("a"), bytes("1")),
                    Log.Entry.of(bytes("b"), bytes("2")),
                    Log.Entry.of(bytes("c"), bytes("3"))));
            assertThat(first).isEqualTo(1);
            List<Record> read = log.read(1, 1 << 20);
            assertThat(read).extracting(r -> str(r.key())).containsExactly("a", "b", "c");
            assertThat(read).extracting(Record::offset).containsExactly(1L, 2L, 3L);
        }
    }

    @Test
    void rollsSegmentsAndReadsAcrossThem() throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < 200; i++) log.append(bytes("k" + i), bytes("value-" + i));
            assertThat(log.segmentCount()).isGreaterThan(3);
            assertThat(files(dir, ".log")).hasSize(log.segmentCount());

            List<Record> all = readAll(log, 0);
            assertThat(all).hasSize(200);
            for (int i = 0; i < 200; i++) {
                assertThat(all.get(i).offset()).isEqualTo(i);
                assertThat(str(all.get(i).value())).isEqualTo("value-" + i);
            }
        }
    }

    @Test
    void readFromAnyOffsetUsesTheSparseIndexCorrectly() throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < 300; i++) log.append(null, bytes("value-" + i));
            for (int offset = 0; offset < 300; offset++) {
                List<Record> r = log.read(offset, 1);
                assertThat(r).hasSize(1);
                assertThat(r.getFirst().offset()).isEqualTo(offset);
                assertThat(str(r.getFirst().value())).isEqualTo("value-" + offset);
            }
        }
    }

    @Test
    void maxBytesLimitsTheBatchButAlwaysReturnsOneRecord() throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < 20; i++) log.append(null, new byte[100]);
            int recordSize = RecordFormat.sizeOf(null, new byte[100]);
            assertThat(log.read(0, recordSize * 3)).hasSize(3);
            assertThat(log.read(0, 1)).hasSize(1);
        }
    }

    @Test
    void readThatFillsUpInsideASegmentDoesNotSkipToTheNextSegment() throws Exception {
        // Regression: found by LogPropertyTest. A big record ended the budget mid-segment,
        // and small records from the next segment were then added, skipping offsets.
        try (Log log = Log.open(dir, small())) {
            log.append(null, new byte[478]);
            log.append(null, new byte[478]); // two 512-byte records fill segment 1 exactly
            log.append(null, new byte[1]); // does not fit: starts segment 2
            assertThat(log.segmentCount()).isEqualTo(2);
            int budget = RecordFormat.sizeOf(null, new byte[478]) + 60;
            assertThat(log.read(0, budget)).extracting(Record::offset).containsExactly(0L);
        }
    }

    @Test
    void readingOutsideTheLogFails() throws Exception {
        try (Log log = Log.open(dir, small())) {
            log.append(null, bytes("x"));
            assertThatThrownBy(() -> log.read(2, 100)).isInstanceOf(OffsetOutOfRangeException.class);
            assertThatThrownBy(() -> log.read(-1, 100)).isInstanceOf(OffsetOutOfRangeException.class);
            assertThat(log.read(1, 100)).isEmpty();
        }
    }

    @Test
    void rejectsOversizedRecordsWithoutWritingAnything() throws Exception {
        try (Log log = Log.open(dir, small())) {
            log.append(null, bytes("ok"));
            List<Log.Entry> batch = List.of(Log.Entry.of(null, bytes("fine")), Log.Entry.of(null, new byte[600]));
            assertThatThrownBy(() -> log.append(batch)).isInstanceOf(RecordTooLargeException.class);
            assertThat(log.endOffset()).isEqualTo(1);
        }
    }

    @Test
    void reopenPreservesRecordsAndContinuesOffsets() throws Exception {
        try (Log log = Log.open(dir, small())) {
            for (int i = 0; i < 100; i++) log.append(null, bytes("v" + i));
        }
        try (Log log = Log.open(dir, small())) {
            assertThat(log.endOffset()).isEqualTo(100);
            assertThat(log.append(null, bytes("after"))).isEqualTo(100);
            assertThat(readAll(log, 0)).hasSize(101);
            log.verify();
        }
    }

    @Test
    void worksWithPageCacheFlushPolicy() throws Exception {
        LogConfig config = small().withFlushPolicy(FlushPolicy.OS_PAGE_CACHE);
        try (Log log = Log.open(dir, config)) {
            for (int i = 0; i < 50; i++) log.append(null, bytes("v" + i));
            log.flush();
        }
        try (Log log = Log.open(dir, config)) {
            assertThat(log.endOffset()).isEqualTo(50);
        }
    }

    @Test
    void closedLogRejectsUse() throws Exception {
        Log log = Log.open(dir, small());
        log.close();
        assertThatThrownBy(() -> log.append(null, bytes("x"))).isInstanceOf(IllegalStateException.class);
        log.close(); // idempotent
    }

    static List<Record> readAll(Log log, long from) throws Exception {
        List<Record> all = new ArrayList<>();
        long offset = from;
        while (offset < log.endOffset()) {
            List<Record> batch = log.read(offset, 700);
            all.addAll(batch);
            offset = batch.getLast().offset() + 1;
        }
        return all;
    }
}
