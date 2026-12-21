package io.github.sukhmanaulakh18.streamcore.engine.broker;

import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded write queue for one partition, drained by a single writer thread that appends many queued
 * requests with one {@link Appender#append} call (group commit: one fsync covers many producers).
 *
 * <p>Ordering: requests are appended in the order {@link #submit} accepted them (one FIFO queue, one
 * writer), so offsets increase in acceptance order.
 *
 * <p>Memory is bounded by {@code maxQueuedBytes}: a request that does not fit is rejected immediately
 * with {@link BrokerOverloadedException}. Bytes stay counted until the request's append has finished.
 */
final class PartitionWriter implements AutoCloseable {
    /** Appends entries in order and returns the offset of the first one. */
    @FunctionalInterface
    interface Appender {
        long append(List<Log.Entry> entries) throws IOException;
    }

    private record Pending(List<Log.Entry> entries, int encodedBytes, CompletableFuture<Long> future) {}

    private static final Pending POISON = new Pending(List.of(), 0, null);

    private final String name;
    private final Appender appender;
    private final long maxQueuedBytes;
    private final int maxBatchBytes;
    private final Semaphore permits;
    private final LinkedBlockingQueue<Pending> queue = new LinkedBlockingQueue<>();
    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong records = new AtomicLong();
    private final Thread thread;
    private boolean closed; // guarded by this
    private volatile Throwable failure;

    PartitionWriter(String name, Appender appender, long maxQueuedBytes, int maxBatchBytes) {
        if (maxQueuedBytes < 1 || maxQueuedBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("maxQueuedBytes must be in [1, " + Integer.MAX_VALUE + "]");
        }
        if (maxBatchBytes < 1) throw new IllegalArgumentException("maxBatchBytes must be positive");
        this.name = name;
        this.appender = appender;
        this.maxQueuedBytes = maxQueuedBytes;
        this.maxBatchBytes = maxBatchBytes;
        this.permits = new Semaphore((int) maxQueuedBytes);
        // Not a daemon. Never interrupt this thread: an interrupt closes the FileChannel being written
        // (ClosedByInterruptException). It is stopped with a poison pill instead.
        this.thread = Thread.ofPlatform().name("streamcore-writer-" + name).start(this::run);
    }

    /** The returned future completes with the offset of the first entry of this request. */
    /**
     * Queues a request. The returned future is completed on the writer thread, so dependent
     * stages added with non-async methods run there too: they must never block, and must never
     * wait on another produce to this partition (that would deadlock the writer). Use the
     * {@code ...Async} variants with an executor for any real work.
     */
    CompletableFuture<Long> submit(List<Log.Entry> entries, int encodedBytes) {
        if (encodedBytes < 1 || encodedBytes > maxQueuedBytes) {
            throw new IllegalArgumentException(
                    "encodedBytes " + encodedBytes + " must be in [1, maxQueuedBytes " + maxQueuedBytes + "]");
        }
        synchronized (this) {
            Throwable f = failure;
            if (f != null) return CompletableFuture.failedFuture(new PartitionUnavailableException(name, f));
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("writer is closed"));
            if (!permits.tryAcquire(encodedBytes)) {
                return CompletableFuture.failedFuture(new BrokerOverloadedException(name));
            }
            CompletableFuture<Long> future = new CompletableFuture<>();
            queue.add(new Pending(entries, encodedBytes, future));
            return future;
        }
    }

    private void run() {
        boolean stop = false;
        while (!stop) {
            Pending first;
            try {
                first = queue.take();
            } catch (InterruptedException e) {
                // Nobody should interrupt us; if it happens, fail everything rather than lose requests silently.
                fail(e, List.of());
                return;
            }
            if (first == POISON) break;
            List<Pending> batch = new ArrayList<>();
            batch.add(first);
            long bytes = first.encodedBytes;
            Pending next;
            while ((next = queue.peek()) != null) {
                if (next == POISON) {
                    queue.poll();
                    stop = true;
                    break;
                }
                if (bytes + next.encodedBytes > maxBatchBytes) break;
                queue.poll();
                batch.add(next);
                bytes += next.encodedBytes;
            }
            if (!write(batch)) return;
        }
    }

    /** @return false if the writer failed and must stop */
    private boolean write(List<Pending> batch) {
        List<Log.Entry> all = new ArrayList<>();
        long first;
        try {
            for (Pending p : batch) all.addAll(p.entries);
            first = appender.append(all);
        } catch (Throwable t) {
            // Any Throwable, Errors included: if this thread died silently, every pending future would hang.
            fail(t, batch);
            if (t instanceof VirtualMachineError vme) throw vme; // after failing, so nobody waits on a dead JVM
            return false;
        }
        long next = first;
        for (Pending p : batch) {
            // Release before completing: a caller woken by the future must see the capacity it just freed.
            permits.release(p.encodedBytes);
            p.future.complete(next);
            next += p.entries.size();
        }
        batches.incrementAndGet();
        records.addAndGet(all.size());
        return true;
    }

    /**
     * Fail-stop. After a failed fsync the page cache state is unknown (PostgreSQL "fsyncgate", 2018), so
     * carrying on could acknowledge data that is not durable. The partition stays failed until the broker
     * restarts and runs recovery.
     */
    private void fail(Throwable cause, List<Pending> batch) {
        List<Pending> rest = new ArrayList<>();
        synchronized (this) {
            failure = cause;
            queue.drainTo(rest);
        }
        PartitionUnavailableException ex = new PartitionUnavailableException(name, cause);
        for (Pending p : batch) {
            permits.release(p.encodedBytes);
            p.future.completeExceptionally(ex);
        }
        for (Pending p : rest) {
            if (p == POISON) continue;
            permits.release(p.encodedBytes);
            p.future.completeExceptionally(ex);
        }
    }

    /** Drains accepted requests, then stops the writer thread. Idempotent. */
    @Override
    public void close() {
        synchronized (this) {
            if (!closed) {
                closed = true;
                queue.add(POISON);
            }
        }
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    long batchesWritten() {
        return batches.get();
    }

    long recordsWritten() {
        return records.get();
    }

    long availableBytes() {
        return permits.availablePermits();
    }
}
