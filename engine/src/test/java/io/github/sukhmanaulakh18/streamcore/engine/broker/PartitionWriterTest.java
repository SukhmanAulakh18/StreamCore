package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class PartitionWriterTest {
    private static final byte[] V = new byte[] {1};

    private static List<Log.Entry> entries(int n) {
        List<Log.Entry> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(Log.Entry.of(null, V));
        return l;
    }

    /** Fake appender whose first call blocks until released; records every batch size (in entries). */
    private static final class BlockingAppender implements PartitionWriter.Appender {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
        private long next;
        private boolean first = true;

        @Override
        public synchronized long append(List<Log.Entry> entries) throws IOException {
            if (first) {
                first = false;
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            sizes.add(entries.size());
            long f = next;
            next += entries.size();
            return f;
        }
    }

    @Test
    void overloadIsDeterministic() throws Exception {
        BlockingAppender app = new BlockingAppender();
        try (PartitionWriter w = new PartitionWriter("t-0", app, 400, 400)) {
            List<CompletableFuture<Long>> accepted = new ArrayList<>();
            accepted.add(w.submit(entries(1), 100));
            app.entered.await();
            int rejected = 0;
            for (int i = 0; i < 9; i++) {
                CompletableFuture<Long> f = w.submit(entries(1), 100);
                if (f.isCompletedExceptionally()) {
                    rejected++;
                    assertThatThrownBy(f::get).hasRootCauseInstanceOf(BrokerOverloadedException.class);
                } else {
                    accepted.add(f);
                }
            }
            assertThat(rejected).isEqualTo(6);
            assertThat(accepted).hasSize(4);
            app.release.countDown();
            for (int i = 0; i < 4; i++) assertThat(accepted.get(i).get()).isEqualTo(i);
            assertThat(w.submit(entries(1), 100).get()).isEqualTo(4);
        }
    }

    @Test
    void groupCommitCoalescesQueuedRequests() throws Exception {
        BlockingAppender app = new BlockingAppender();
        try (PartitionWriter w = new PartitionWriter("t-0", app, 1 << 20, 1 << 20)) {
            List<CompletableFuture<Long>> fs = new ArrayList<>();
            fs.add(w.submit(entries(1), 100));
            app.entered.await();
            for (int i = 0; i < 100; i++) fs.add(w.submit(entries(1), 100));
            app.release.countDown();
            for (int i = 0; i < fs.size(); i++) assertThat(fs.get(i).get()).isEqualTo(i);
            assertThat(app.sizes).containsExactly(1, 100);
            assertThat(w.batchesWritten()).isEqualTo(2);
            assertThat(w.recordsWritten()).isEqualTo(101);
        }
    }

    @Test
    void maxBatchBytesSplitsBatches() throws Exception {
        BlockingAppender app = new BlockingAppender();
        try (PartitionWriter w = new PartitionWriter("t-0", app, 1 << 20, 250)) {
            List<CompletableFuture<Long>> fs = new ArrayList<>();
            fs.add(w.submit(entries(1), 100));
            app.entered.await();
            for (int i = 0; i < 9; i++) fs.add(w.submit(entries(1), 100));
            app.release.countDown();
            for (int i = 0; i < fs.size(); i++) assertThat(fs.get(i).get()).isEqualTo(i);
            assertThat(app.sizes).allMatch(n -> n <= 2);
            assertThat(app.sizes.stream().mapToInt(Integer::intValue).sum()).isEqualTo(10);
        }
    }

    @Test
    void multiEntryRequestsGetTheRightFirstOffset() throws Exception {
        BlockingAppender app = new BlockingAppender();
        try (PartitionWriter w = new PartitionWriter("t-0", app, 1 << 20, 1 << 20)) {
            CompletableFuture<Long> a = w.submit(entries(3), 100);
            app.entered.await();
            CompletableFuture<Long> b = w.submit(entries(2), 100);
            app.release.countDown();
            assertThat(a.get()).isZero();
            assertThat(b.get()).isEqualTo(3);
        }
    }

    @Test
    void failStopRejectsEverythingAfterAnAppendFailure() throws Exception {
        IOException boom = new IOException("fsync failed");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        PartitionWriter.Appender app = es -> {
            int n = calls.incrementAndGet();
            if (n == 1) return 0;
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            throw boom;
        };
        try (PartitionWriter w = new PartitionWriter("t-0", app, 1000, 1000)) {
            assertThat(w.submit(entries(1), 100).get()).isZero();
            CompletableFuture<Long> failing = w.submit(entries(1), 100);
            entered.await();
            CompletableFuture<Long> queued = w.submit(entries(1), 100);
            release.countDown();
            for (CompletableFuture<Long> f : List.of(failing, queued)) {
                assertThatThrownBy(f::get)
                        .isInstanceOf(ExecutionException.class)
                        .cause()
                        .isInstanceOf(PartitionUnavailableException.class)
                        .hasCause(boom);
            }
            CompletableFuture<Long> later = w.submit(entries(1), 100);
            assertThat(later.isCompletedExceptionally()).isTrue();
            assertThatThrownBy(later::get).hasCauseInstanceOf(PartitionUnavailableException.class);
            assertThat(w.availableBytes()).isEqualTo(1000);
        }
    }

    @Test
    void capacityIsReleasedBeforeTheFutureCompletes() throws Exception {
        // Dependent stages run on the writer thread at completion, so they see the permits at the moment of completion.
        for (boolean fail : new boolean[] {false, true}) {
            PartitionWriter.Appender app = es -> {
                if (fail) throw new IOException("fsync failed");
                return 0;
            };
            try (PartitionWriter w = new PartitionWriter("t-0", app, 1000, 1000)) {
                CompletableFuture<Long> observed = new CompletableFuture<>();
                w.submit(entries(1), 100).whenComplete((r, e) -> observed.complete(w.availableBytes()));
                assertThat(observed.get(5, TimeUnit.SECONDS)).as("fail=%s", fail).isEqualTo(1000);
            }
        }
    }

    @Test
    void closeDrainsAcceptedRequests() throws Exception {
        BlockingAppender app = new BlockingAppender();
        PartitionWriter w = new PartitionWriter("t-0", app, 1 << 20, 1 << 20);
        List<CompletableFuture<Long>> fs = new ArrayList<>();
        for (int i = 0; i < 5; i++) fs.add(w.submit(entries(1), 100));
        app.entered.await();
        Thread closer = new Thread(w::close);
        closer.start();
        while (closer.getState() != Thread.State.WAITING && closer.getState() != Thread.State.TERMINATED) {
            Thread.onSpinWait();
        }
        app.release.countDown();
        closer.join();
        for (int i = 0; i < 5; i++) assertThat(fs.get(i).get(5, TimeUnit.SECONDS)).isEqualTo(i);
        CompletableFuture<Long> after = w.submit(entries(1), 100);
        assertThatThrownBy(after::get).hasRootCauseInstanceOf(IllegalStateException.class);
        w.close(); // idempotent
    }

    @Test
    void concurrentSubmittersGetUniqueContiguousOrderedOffsets() throws Exception {
        final int threads = 8;
        final int per = 1000;
        PartitionWriter.Appender app = new PartitionWriter.Appender() {
            private long next;

            @Override
            public synchronized long append(List<Log.Entry> es) {
                long f = next;
                next += es.size();
                return f;
            }
        };
        long[][] offsets = new long[threads][per];
        try (PartitionWriter w = new PartitionWriter("t-0", app, 1 << 20, 1 << 16)) {
            List<Thread> ts = new ArrayList<>();
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
            for (int t = 0; t < threads; t++) {
                final int id = t;
                Thread th = new Thread(() -> {
                    try {
                        for (int i = 0; i < per; i++) {
                            CompletableFuture<Long> f;
                            while ((f = w.submit(entries(1), 100)).isCompletedExceptionally()) Thread.yield(); // overload: retry
                            offsets[id][i] = f.get();
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                });
                ts.add(th);
                th.start();
            }
            for (Thread th : ts) th.join();
            assertThat(errors).isEmpty();
        }
        boolean[] seen = new boolean[threads * per];
        for (long[] row : offsets) {
            for (int i = 0; i < per; i++) {
                assertThat(seen[(int) row[i]]).isFalse();
                seen[(int) row[i]] = true;
                if (i > 0) assertThat(row[i]).isGreaterThan(row[i - 1]);
            }
        }
    }

    /** Audit #6: an Error from the append path used to kill the writer thread and leave every future hanging. */
    @Test
    void errorFromAppenderFailsPendingAndRejectsLaterRequests() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PartitionWriter.Appender boom = e -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException ie) {
                throw new IOException(ie);
            }
            throw new AssertionError("injected error");
        };
        try (PartitionWriter w = new PartitionWriter("t-0", boom, 1000, 1000)) {
            CompletableFuture<Long> inFlight = w.submit(entries(1), 10);
            entered.await();
            CompletableFuture<Long> queued = w.submit(entries(1), 10);
            release.countDown();
            assertThatThrownBy(() -> inFlight.get(5, TimeUnit.SECONDS)).hasRootCauseInstanceOf(AssertionError.class);
            assertThatThrownBy(() -> queued.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(PartitionUnavailableException.class);
            assertThatThrownBy(() -> w.submit(entries(1), 10).get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(PartitionUnavailableException.class);
            assertThat(w.availableBytes()).isEqualTo(1000);
        }
    }
}
