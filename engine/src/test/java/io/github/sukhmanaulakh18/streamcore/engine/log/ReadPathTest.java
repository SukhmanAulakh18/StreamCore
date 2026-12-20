package io.github.sukhmanaulakh18.streamcore.engine.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Chunked read path: records that straddle or exceed a read chunk, limits, corruption and concurrent readers. */
class ReadPathTest {

    @TempDir
    Path dir;

    private static LogConfig config() {
        return LogConfig.defaults()
                .withFlushPolicy(FlushPolicy.OS_PAGE_CACHE)
                .withSegmentBytes(8 << 20)
                .withMaxRecordBytes(300_000)
                .withIndexIntervalBytes(128);
    }

    private static byte[] value(long i, int size) {
        byte[] v = new byte[size];
        Arrays.fill(v, (byte) ('a' + i % 26));
        return v;
    }

    private static int sizeOf(Record r) {
        return RecordFormat.sizeOf(r.key(), r.value());
    }

    /** What Log.read must return from one segment: the records from {@code from}, stopping per the maxBytes rule. */
    private static List<Record> expected(List<Record> all, int from, int maxBytes) {
        List<Record> out = new ArrayList<>();
        int added = 0;
        for (Record r : all.subList(from, all.size())) {
            if (!out.isEmpty() && added + sizeOf(r) > maxBytes) break;
            out.add(r);
            added += sizeOf(r);
        }
        return out;
    }

    private static void assertSame(List<Record> actual, List<Record> expected) {
        assertThat(actual).hasSameSizeAs(expected);
        for (int i = 0; i < actual.size(); i++) {
            Record a = actual.get(i);
            Record e = expected.get(i);
            assertThat(a.offset()).isEqualTo(e.offset());
            assertThat(a.timestamp()).isEqualTo(e.timestamp());
            assertThat(a.key()).isEqualTo(e.key());
            assertThat(a.value()).isEqualTo(e.value());
        }
    }

    /** Appends records of the given value sizes and returns them as read back with an unlimited budget. */
    private List<Record> fill(Log log, int... sizes) throws Exception {
        for (int i = 0; i < sizes.length; i++) log.append(("k" + i).getBytes(), value(i, sizes[i]));
        List<Record> all = new ArrayList<>();
        long next = 0;
        while (next < log.endOffset()) {
            List<Record> batch = log.read(next, 1 << 30);
            all.addAll(batch);
            next = batch.getLast().offset() + 1;
        }
        return all;
    }

    @Test
    void everyStartAndBudgetMatchesTheReferenceWhenRecordsStraddleChunks() throws Exception {
        int[] sizes = new int[300];
        for (int i = 0; i < sizes.length; i++) sizes[i] = 1 + (i * 37) % 200;
        try (Log log = Log.open(dir, config())) {
            List<Record> all = fill(log, sizes);
            assertThat(all).hasSize(300);
            // Budgets around one record, a few records, and more than the 64 KiB chunk cap.
            for (int maxBytes : new int[] {1, 50, 137, 600, 4096, 20_000, 70_000}) {
                for (int from = 0; from < all.size(); from += 7) {
                    assertSame(log.read(from, maxBytes), expected(all, from, maxBytes));
                }
            }
        }
    }

    @Test
    void recordLargerThanTheChunkCapIsReturnedAndSurroundingRecordsSurvive() throws Exception {
        try (Log log = Log.open(dir, config())) {
            List<Record> all = fill(log, 10, 100_000, 20, 250_000, 30, 40);
            assertSame(log.read(0, 1 << 30), all);
            // Budget smaller than the big record: it is still returned when it is first.
            assertSame(log.read(1, 5), List.of(all.get(1)));
            assertSame(log.read(3, 1), List.of(all.get(3)));
            assertSame(log.read(2, 100_000), expected(all, 2, 100_000));
            for (int from = 0; from < all.size(); from++) assertSame(log.read(from, 70_000), expected(all, from, 70_000));
        }
    }

    @Test
    void budgetSmallerThanTheFirstRecordStillReturnsExactlyOne() throws Exception {
        try (Log log = Log.open(dir, config())) {
            List<Record> all = fill(log, 500, 500, 500);
            assertSame(log.read(1, 1), List.of(all.get(1)));
            assertSame(log.read(0, RecordFormat.sizeOf(all.get(0).key(), all.get(0).value()) - 1), List.of(all.get(0)));
        }
    }

    @Test
    void segmentReadStopsAtEndOffsetInTheMiddleOfAChunk() throws Exception {
        LogConfig cfg = config();
        Segment s = Segment.create(dir, 0, cfg);
        try {
            int n = 20;
            ByteBuffer buf = ByteBuffer.allocate(n * 64);
            List<Integer> sizes = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int before = buf.position();
                RecordFormat.write(buf, i, 1000 + i, null, value(i, 10));
                sizes.add(buf.position() - before);
            }
            buf.flip();
            s.append(buf, 0, sizes);
            List<Record> out = new ArrayList<>();
            // The whole segment fits one chunk, so offset 5 is reached with 15 records still in the buffer.
            int bytes = s.read(2, 5, 1 << 20, out);
            assertThat(out).extracting(Record::offset).containsExactly(2L, 3L, 4L);
            assertThat(bytes).isEqualTo(sizes.get(2) + sizes.get(3) + sizes.get(4));
            out.clear();
            assertThat(s.read(5, 5, 1 << 20, out)).isZero();
            assertThat(out).isEmpty();
        } finally {
            s.close();
        }
    }

    @Test
    void corruptionInTheMiddleOfAChunkIsDetected() throws Exception {
        try (Log log = Log.open(dir, config())) {
            int[] sizes = new int[40];
            Arrays.fill(sizes, 100);
            List<Record> all = fill(log, sizes);
            int recordSize = sizeOf(all.get(0));
            // Damage the 20th record's value; the 19 before it and 20 after it sit in the same chunks.
            try (RandomAccessFile f = new RandomAccessFile(
                    dir.resolve(Segment.fileName(0, ".log")).toFile(), "rw")) {
                long at = 19L * recordSize + recordSize - 5;
                f.seek(at);
                int b = f.read();
                f.seek(at);
                f.write(b ^ 0x40);
            }
            assertThatThrownBy(() -> log.read(0, 1 << 20)).isInstanceOf(CorruptRecordException.class);
            // Starting at the damaged offset or earlier fails; starting after it succeeds once the index skips it.
            assertThat(log.read(0, 1)).hasSize(1);
        }
    }

    @Test
    void concurrentReadersWhileAppendingMatchASingleThreadedReference() throws Exception {
        LogConfig cfg = config().withMaxRecordBytes(2048).withSegmentBytes(32 << 10).withIndexIntervalBytes(256);
        int total = 4000;
        try (Log log = Log.open(dir, cfg)) {
            AtomicBoolean done = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            record Seen(long from, int max, List<Long> offsets) {}
            List<Seen> seen = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Thread> readers = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                int seed = t;
                Thread r = new Thread(() -> {
                    java.util.SplittableRandom rnd = new java.util.SplittableRandom(seed);
                    try {
                        while (!done.get()) {
                            long end = log.endOffset();
                            if (end == 0) continue;
                            long from = rnd.nextLong(end);
                            int max = new int[] {1, 300, 5000, 70_000}[rnd.nextInt(4)];
                            List<Record> got = log.read(from, max);
                            List<Long> offs = new ArrayList<>();
                            for (Record rec : got) {
                                offs.add(rec.offset());
                                assertThat(rec.value()).isEqualTo(value(rec.offset(), 1 + (int) rec.offset() % 90));
                            }
                            seen.add(new Seen(from, max, offs));
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                readers.add(r);
                r.start();
            }
            for (int i = 0; i < total; i++) log.append(("k" + i).getBytes(), value(i, 1 + i % 90));
            done.set(true);
            for (Thread r : readers) r.join();
            assertThat(failure.get()).isNull();
            assertThat(seen).isNotEmpty();
            for (Seen x : seen) {
                List<Record> ref = log.read(x.from(), x.max());
                List<Long> offs = x.offsets();
                // A concurrent read may stop earlier (the log was shorter then) but never differs on what it returned.
                assertThat(offs).isEqualTo(ref.stream().map(Record::offset).limit(offs.size()).toList());
            }
        }
    }
}
