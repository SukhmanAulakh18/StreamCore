package io.github.sukhmanaulakh18.streamcore.loadgen;

import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;
import org.HdrHistogram.Recorder;

/**
 * Open-loop scheduler. Each connection owns one platform thread and a fixed schedule of <em>intended</em> start times
 * ({@code t0 + offset + k * interval}). The schedule never depends on how fast earlier requests finished: a late
 * request delays the following ones only because the thread is busy, and those are then sent back to back, but their
 * latency is still measured from their intended start (coordinated-omission correction).
 *
 * <p>Platform threads are used on purpose. The client is synchronous and blocks the thread for the round trip, the
 * connection count is small (single digits to dozens), and {@code LockSupport.parkNanos} on a platform thread gives
 * the most precise wake-ups; virtual threads would add scheduler jitter to the very timestamps being measured.
 */
public final class OpenLoopRunner {
    /** One request on one connection. Throw to signal failure; a {@link StreamCoreException} with OVERLOADED is a rejection. */
    @FunctionalInterface
    public interface Op {
        void run() throws Exception;

        /** False when the last {@link #run()} returned without doing useful work (e.g. a fetch that returned nothing). */
        default boolean productive() {
            return true;
        }
    }

    public static final long HIGHEST_TRACKABLE_US = 60_000_000L;
    public static final int SIGNIFICANT_DIGITS = 3;

    public record Params(int connections, double rate, Duration warmup, Duration duration, Duration grace) {}

    public record Result(
            Histogram corrected,
            Histogram uncorrected,
            long successes,
            long errors,
            long rejections,
            long emptyReads,
            long dropped,
            long completedInWindow,
            double targetRate,
            double achievedRate,
            double errorRate,
            boolean saturated,
            String firstError) {}

    private final Params p;
    private final Op[] ops;
    private final Recorder corrected = new Recorder(HIGHEST_TRACKABLE_US, SIGNIFICANT_DIGITS);
    private final Recorder uncorrected = new Recorder(HIGHEST_TRACKABLE_US, SIGNIFICANT_DIGITS);
    private final AtomicLong successes = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong rejections = new AtomicLong();
    private final AtomicLong emptyReads = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong completedInWindow = new AtomicLong();
    private final AtomicReference<String> firstError = new AtomicReference<>();

    /** @param ops one operation per connection; each is called only from that connection's thread */
    public OpenLoopRunner(Params p, Op[] ops) {
        if (ops.length != p.connections()) throw new IllegalArgumentException("one op per connection required");
        this.p = p;
        this.ops = ops;
    }

    /** Runs the schedule; writes interval logs into {@code outDir} when it is not null. */
    public Result run(Path outDir) throws IOException, InterruptedException {
        long t0 = System.nanoTime() + 50_000_000L; // let the threads start before the first intended time
        long measureStart = t0 + p.warmup().toNanos();
        long end = measureStart + p.duration().toNanos();
        long endHard = end + p.grace().toNanos();
        long joinDeadline = endHard + p.grace().toNanos();
        long intervalNs = Math.max(1, Math.round(1e9 * p.connections() / p.rate()));

        Thread[] workers = new Thread[p.connections()];
        for (int c = 0; c < workers.length; c++) {
            final int conn = c;
            long first = t0 + c * intervalNs / p.connections();
            workers[c] = new Thread(() -> work(ops[conn], first, intervalNs, measureStart, end, endHard), "loadgen-" + c);
            workers[c].setDaemon(true); // a worker stuck in a blocking call must not keep the JVM alive
            workers[c].start();
        }

        long wallAtT0 = System.currentTimeMillis() + (t0 - System.nanoTime()) / 1_000_000L;
        Histogram cumC = new Histogram(HIGHEST_TRACKABLE_US, SIGNIFICANT_DIGITS);
        Histogram cumU = new Histogram(HIGHEST_TRACKABLE_US, SIGNIFICANT_DIGITS);
        HistogramLogWriter wc = null;
        HistogramLogWriter wu = null;
        try {
            if (outDir != null) {
                Files.createDirectories(outDir);
                wc = new HistogramLogWriter(outDir.resolve("latency-corrected.hlog").toFile());
                wu = new HistogramLogWriter(outDir.resolve("latency-uncorrected.hlog").toFile());
                long startWall = wallAtT0 + p.warmup().toMillis();
                for (HistogramLogWriter w : new HistogramLogWriter[] {wc, wu}) {
                    w.outputComment("StreamCore loadgen; values are microseconds; warm-up excluded");
                    w.setBaseTime(startWall);
                    w.outputBaseTime(startWall);
                    w.outputLegend();
                }
            }
            // Sleep to the end of warm-up, discard anything recorded so far, then take one interval per second.
            sleepUntil(measureStart - 1_000_000L); // before any measured request can complete
            corrected.getIntervalHistogram().reset();
            uncorrected.getIntervalHistogram().reset();
            long nextTick = measureStart;
            boolean alive = true;
            while (alive && System.nanoTime() < joinDeadline) {
                nextTick += 1_000_000_000L;
                alive = sleepUntilOrDone(nextTick, workers);
                drain(corrected, cumC, wc);
                drain(uncorrected, cumU, wu);
            }
        } finally {
            if (wc != null) wc.close();
            if (wu != null) wu.close();
            // A stalled server must end the run with a report, not hang it: stop the workers and wait for a bounded time.
            for (Thread t : workers) t.interrupt();
        }
        for (Thread t : workers) {
            long left = joinDeadline - System.nanoTime();
            if (t.isAlive() && left > 0) t.join(Math.max(1, left / 1_000_000L));
            if (t.isAlive()) {
                errors.incrementAndGet();
                noteError(new IOException(t.getName() + " did not finish within the grace period (server not answering?)"));
            }
        }
        drainFinalRecorders(cumC, cumU);

        double achieved = completedInWindow.get() / (p.duration().toNanos() / 1e9);
        long attempts = successes.get() + errors.get() + rejections.get() + emptyReads.get();
        double errorRate = attempts == 0 ? 0 : (double) errors.get() / attempts;
        boolean saturated = achieved < 0.95 * p.rate() || errors.get() > 0 || rejections.get() > 0;
        return new Result(cumC, cumU, successes.get(), errors.get(), rejections.get(), emptyReads.get(), dropped.get(),
                completedInWindow.get(), p.rate(), achieved, errorRate, saturated, firstError.get());
    }

    private void drainFinalRecorders(Histogram cumC, Histogram cumU) {
        // Workers have stopped; anything recorded after the last tick is added so totals match the counters.
        cumC.add(corrected.getIntervalHistogram());
        cumU.add(uncorrected.getIntervalHistogram());
    }

    private static void drain(Recorder r, Histogram cum, HistogramLogWriter w) {
        Histogram h = r.getIntervalHistogram();
        cum.add(h);
        if (w != null) w.outputIntervalHistogram(h);
    }

    private static void sleepUntil(long deadline) throws InterruptedException {
        long now;
        while ((now = System.nanoTime()) < deadline) {
            LockSupport.parkNanos(deadline - now);
            if (Thread.interrupted()) throw new InterruptedException();
        }
    }

    /** Returns true while some worker is still running after the deadline. */
    private static boolean sleepUntilOrDone(long deadline, Thread[] workers) throws InterruptedException {
        long now;
        while ((now = System.nanoTime()) < deadline) {
            boolean any = false;
            for (Thread t : workers) any |= t.isAlive();
            if (!any) return false;
            LockSupport.parkNanos(Math.min(deadline - now, 20_000_000L));
            if (Thread.interrupted()) throw new InterruptedException();
        }
        for (Thread t : workers) if (t.isAlive()) return true;
        return false;
    }

    private void work(Op op, long first, long intervalNs, long measureStart, long end, long endHard) {
        boolean abandoned = false;
        for (long k = 0;; k++) {
            long intended = first + k * intervalNs;
            if (intended >= end) return;
            boolean measured = intended >= measureStart;
            long now = System.nanoTime();
            if (!abandoned && now >= endHard) abandoned = true;
            if (abandoned) {
                if (measured) dropped.incrementAndGet();
                continue;
            }
            while (now < intended) {
                LockSupport.parkNanos(intended - now);
                now = System.nanoTime();
            }
            long sent = System.nanoTime();
            boolean ok = false;
            boolean rejected = false;
            boolean productive = true;
            try {
                op.run();
                ok = true;
                productive = op.productive();
            } catch (StreamCoreException e) {
                if (e.code() == ErrorCode.OVERLOADED) rejected = true;
                else noteError(e);
            } catch (Exception e) {
                noteError(e);
            }
            long done = System.nanoTime();
            // Only requests that succeeded and did real work count toward the achieved rate.
            if (ok && productive && done >= measureStart && done <= end) completedInWindow.incrementAndGet();
            if (!measured) continue;
            if (ok && !productive) {
                emptyReads.incrementAndGet();
            } else if (ok) {
                successes.incrementAndGet();
                corrected.recordValue(micros(done - intended));
                uncorrected.recordValue(micros(done - sent));
            } else if (rejected) {
                rejections.incrementAndGet();
            } else {
                errors.incrementAndGet();
            }
        }
    }

    private void noteError(Exception e) {
        firstError.compareAndSet(null, e.toString());
    }

    private static long micros(long nanos) {
        return Math.max(0, Math.min(HIGHEST_TRACKABLE_US, nanos / 1000));
    }
}
