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
}
