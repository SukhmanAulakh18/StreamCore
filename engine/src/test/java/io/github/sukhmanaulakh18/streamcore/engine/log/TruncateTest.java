package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TruncateTest {

    @TempDir
    Path dir;

    private Log filled(int n) throws IOException {
        Log log = Log.open(dir, TestLogs.small());
        for (int i = 0; i < n; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i + "-" + "x".repeat(60)));
        return log;
    }

    private static void assertContiguous(Log log, long from, long to) throws IOException {
        List<Record> all = new ArrayList<>();
        long next = from;
        while (next < to) {
            List<Record> got = log.read(next, 300);
            assertThat(got).isNotEmpty();
            all.addAll(got);
            next = got.getLast().offset() + 1;
        }
        for (int i = 0; i < all.size(); i++) {
            assertThat(all.get(i).offset()).isEqualTo(from + i);
            assertThat(TestLogs.str(all.get(i).key())).isEqualTo("k" + (from + i));
        }
        assertThat(all).hasSize((int) (to - from));
    }

    @Test
    void noOpAtOrAboveEnd() throws IOException {
        try (Log log = filled(10)) {
            log.truncateTo(10);
            log.truncateTo(99);
            assertThat(log.endOffset()).isEqualTo(10);
            assertContiguous(log, 0, 10);
        }
    }

    @Test
    void belowStartIsRejected() throws IOException {
        try (Log log = filled(60)) {
            log.enforceRetention(java.time.Instant.now().plus(java.time.Duration.ofDays(1))); // no retention configured: nothing
            assertThatThrownBy(() -> log.truncateTo(-1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void truncatesAcrossManySegmentsAndKeepsAppending() throws IOException {
        try (Log log = filled(80)) {
            assertThat(log.segmentCount()).isGreaterThan(5);
            log.truncateTo(23);
            assertThat(log.endOffset()).isEqualTo(23);
            assertContiguous(log, 0, 23);
            assertThatThrownBy(() -> log.read(23 + 1, 100)).isInstanceOf(OffsetOutOfRangeException.class);
            assertThat(log.read(23, 100)).isEmpty();
            // new appends continue at 23 and the old tail is gone
            long first = log.append(TestLogs.bytes("k23"), TestLogs.bytes("new"));
            assertThat(first).isEqualTo(23);
            assertThat(TestLogs.str(log.read(23, 1000).getFirst().value())).isEqualTo("new");
            log.verify();
        }
        try (Log reopened = Log.open(dir, TestLogs.small())) {
            assertThat(reopened.endOffset()).isEqualTo(24);
            reopened.verify();
        }
    }

    @Test
    void truncateExactlyAtSegmentBaseLeavesEmptyActiveSegment() throws IOException {
        try (Log log = filled(80)) {
            long base = Long.parseLong(TestLogs.files(dir, ".log").get(3).getFileName().toString().substring(0, 20));
            log.truncateTo(base);
            assertThat(log.endOffset()).isEqualTo(base);
            assertThat(log.segmentCount()).isEqualTo(4);
            assertContiguous(log, 0, base);
            log.append(TestLogs.bytes("k" + base), TestLogs.bytes("v"));
            log.verify();
        }
    }

    @Test
    void truncateToStartOffsetEmptiesTheLog() throws IOException {
        try (Log log = filled(30)) {
            log.truncateTo(0);
            assertThat(log.endOffset()).isEqualTo(0);
            assertThat(log.read(0, 100)).isEmpty();
            assertThat(log.append(TestLogs.bytes("a"), TestLogs.bytes("b"))).isEqualTo(0);
        }
    }

    @Test
    void everyOffsetTruncatesConsistentlyIncludingIndexBoundaries() throws IOException {
        // sweep all targets so mid-segment and exact index-entry offsets are all hit; index interval is 128 bytes
        for (int target = 0; target <= 40; target++) {
            Path d = Files.createDirectory(dir.resolve("t" + target));
            try (Log log = Log.open(d, TestLogs.small())) {
                for (int i = 0; i < 40; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i + "-" + "x".repeat(60)));
                log.truncateTo(target);
                assertThat(log.endOffset()).isEqualTo(target);
                if (target > 0) assertContiguous(log, 0, target);
                log.append(TestLogs.bytes("k" + target), TestLogs.bytes("again"));
                log.flush();
            }
            try (Log reopened = Log.open(d, TestLogs.small())) {
                assertThat(reopened.endOffset()).isEqualTo(target + 1L);
                reopened.verify();
                // index lookups after reopen must land on the right records
                assertThat(reopened.read(target, 1000).getFirst().offset()).isEqualTo(target);
            }
        }
    }

    @Test
    void readersNeverSeeATornState() throws Exception {
        try (Log log = filled(60)) {
            AtomicBoolean stop = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            List<Thread> readers = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                Thread th = Thread.ofPlatform().start(() -> {
                    try {
                        while (!stop.get()) {
                            long end = log.endOffset();
                            long from = Math.max(log.startOffset(), end - 25);
                            List<Record> got;
                            try {
                                got = log.read(from, 4096);
                            } catch (OffsetOutOfRangeException e) {
                                continue; // the end moved below us: legal
                            }
                            long expected = from;
                            for (Record r : got) {
                                if (r.offset() != expected) throw new AssertionError("gap at " + expected + " saw " + r.offset());
                                expected++;
                            }
                        }
                    } catch (Throwable e) {
                        failure.set(e);
                    }
                });
                readers.add(th);
            }
            for (int round = 0; round < 30; round++) {
                log.truncateTo(Math.max(log.startOffset(), log.endOffset() - 15));
                for (int i = 0; i < 20; i++) log.append(TestLogs.bytes("k"), TestLogs.bytes("v" + "y".repeat(50)));
            }
            stop.set(true);
            for (Thread th : readers) th.join();
            assertThat(failure.get()).isNull();
            log.verify();
        }
    }

    /** Simulates a crash at each numbered step by throwing, abandoning the Log, and reopening the directory. */
    @Test
    void crashAtAnyStepRecoversToAValidLogBetweenTargetAndOldEnd() throws IOException {
        for (int step = 1; step <= 3; step++) {
            Path d = Files.createDirectory(dir.resolve("crash" + step));
            Log log = Log.open(d, TestLogs.small());
            for (int i = 0; i < 60; i++) log.append(TestLogs.bytes("k" + i), TestLogs.bytes("value-" + i + "-" + "x".repeat(60)));
            log.flush();
            long oldEnd = log.endOffset();
            int crashStep = step;
            int[] hits = {0};
            log.setCrashHook(s -> {
                if (s == crashStep && hits[0]++ == 0) throw new IllegalStateException("simulated crash at " + s);
            });
            assertThatThrownBy(() -> log.truncateTo(17)).hasMessageContaining("simulated crash");
            // process "dies": nothing is closed or flushed
            try (Log recovered = Log.open(d, TestLogs.small())) {
                assertThat(recovered.endOffset()).isBetween(17L, oldEnd);
                recovered.verify();
                assertContiguous(recovered, 0, recovered.endOffset());
                recovered.truncateTo(17); // the caller simply repeats the truncate
                assertThat(recovered.endOffset()).isEqualTo(17);
                recovered.append(TestLogs.bytes("k17"), TestLogs.bytes("z"));
                recovered.verify();
            }
        }
    }

    @Test
    void crashLeavingTruncatedLogButStaleIndexIsRepaired() throws IOException {
        Log log = filled(40);
        log.flush();
        // truncate the newest .log file mid-record the way a crash between file truncate and index truncate would
        Path newest = TestLogs.files(dir, ".log").getLast();
        long size = Files.size(newest);
        try (FileChannel ch = FileChannel.open(newest, StandardOpenOption.WRITE)) {
            ch.truncate(size / 2);
        }
        try (Log recovered = Log.open(dir, TestLogs.small())) {
            recovered.verify();
            assertContiguous(recovered, 0, recovered.endOffset());
        }
    }

    @Test
    void orphanIndexFromHalfDeletedSegmentIsIgnored() throws IOException {
        try (Log log = filled(40)) {
            log.truncateTo(10);
        }
        // a crash after the index was written but before... simulate a stray index for a base that has no log
        Files.write(dir.resolve("00000000000000000999.index"), new byte[16]);
        try (Log log = Log.open(dir, TestLogs.small())) {
            assertThat(log.endOffset()).isEqualTo(10);
        }
        assertThat(Files.exists(dir.resolve("00000000000000000999.index"))).isFalse();
    }
}
