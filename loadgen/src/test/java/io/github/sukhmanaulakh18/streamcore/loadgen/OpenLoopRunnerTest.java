package io.github.sukhmanaulakh18.streamcore.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenLoopRunnerTest {
    @TempDir Path tmp;

    private static long countAtLeast(Histogram h, long micros) {
        return h.getCountBetweenValues(micros, h.getMaxValue());
    }

    @Test
    void stallIsVisibleOnlyInTheCorrectedHistogram() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        OpenLoopRunner.Op stalling = () -> {
            if (calls.incrementAndGet() == 50) Thread.sleep(1000); // one 1 s stall, at 100 req/s = 100 intended starts
        };
        var params = new OpenLoopRunner.Params(1, 100, Duration.ZERO, Duration.ofSeconds(4), Duration.ofSeconds(5));
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {stalling}).run(tmp);

        // Requests intended during the stall are sent late and back to back: latency = 1 s - n * 10 ms.
        assertThat(countAtLeast(r.corrected(), 50_000)).isBetween(85L, 105L);
        assertThat(r.corrected().getMaxValue()).isGreaterThan(950_000L);
        // Without correction only the stalled request itself is slow.
        assertThat(countAtLeast(r.uncorrected(), 50_000)).isBetween(1L, 2L);
        assertThat(r.successes()).isBetween(380L, 400L);
        assertThat(r.errors()).isZero();
        assertThat(tmp.resolve("latency-corrected.hlog")).exists();
        assertThat(tmp.resolve("latency-uncorrected.hlog")).exists();
    }

    @Test
    void errorsAndRejectionsAreCountedAndKeptOutOfTheLatencyHistograms() throws Exception {
        AtomicInteger n = new AtomicInteger();
        OpenLoopRunner.Op op = () -> {
            switch (n.incrementAndGet() % 3) {
                case 0 -> throw new StreamCoreException(ErrorCode.OVERLOADED, "full");
                case 1 -> throw new java.io.IOException("boom");
                default -> { }
            }
        };
        var params = new OpenLoopRunner.Params(2, 200, Duration.ofMillis(200), Duration.ofSeconds(1), Duration.ofSeconds(2));
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {op, op}).run(null);
        assertThat(r.rejections()).isPositive();
        assertThat(r.errors()).isPositive();
        assertThat(r.successes()).isPositive();
        assertThat(r.corrected().getTotalCount()).isEqualTo(r.successes());
        assertThat(r.uncorrected().getTotalCount()).isEqualTo(r.successes());
        assertThat(r.firstError()).contains("boom");
    }

    @Test
    void slowOpsMarkTheRunSaturated() throws Exception {
        OpenLoopRunner.Op slow = () -> Thread.sleep(50); // capacity 20 req/s on one connection
        var params = new OpenLoopRunner.Params(1, 100, Duration.ZERO, Duration.ofSeconds(2), Duration.ofSeconds(1));
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {slow}).run(null);
        assertThat(r.saturated()).isTrue();
        assertThat(r.achievedRate()).isLessThan(95);
    }

    @Test
    void failedRequestsDoNotCountTowardTheAchievedRate() throws Exception {
        OpenLoopRunner.Op failing = () -> {
            throw new java.io.IOException("down");
        };
        var params = new OpenLoopRunner.Params(1, 100, Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(2));
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {failing}).run(null);
        assertThat(r.errors()).isPositive();
        assertThat(r.errorRate()).isEqualTo(1.0);
        assertThat(r.completedInWindow()).isZero();
        assertThat(r.achievedRate()).isZero();
        assertThat(r.saturated()).isTrue();
    }

    @Test
    void emptyReadsAreNotSuccessfulRequests() throws Exception {
        OpenLoopRunner.Op empty = new OpenLoopRunner.Op() {
            @Override
            public void run() { }

            @Override
            public boolean productive() {
                return false;
            }
        };
        var params = new OpenLoopRunner.Params(1, 100, Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(2));
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {empty}).run(null);
        assertThat(r.emptyReads()).isPositive();
        assertThat(r.successes()).isZero();
        assertThat(r.achievedRate()).isZero();
        assertThat(r.saturated()).isTrue();
    }

    @Test
    void aWorkerStuckInABlockingCallDoesNotHangTheRun() throws Exception {
        OpenLoopRunner.Op stuck = () -> {
            long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < until) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    // an uninterruptible blocking socket read behaves like this
                }
            }
        };
        var params = new OpenLoopRunner.Params(1, 10, Duration.ZERO, Duration.ofSeconds(1), Duration.ofMillis(500));
        long start = System.nanoTime();
        var r = new OpenLoopRunner(params, new OpenLoopRunner.Op[] {stuck}).run(null);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
        assertThat(r.errors()).isPositive();
        assertThat(r.firstError()).contains("did not finish");
    }
}
