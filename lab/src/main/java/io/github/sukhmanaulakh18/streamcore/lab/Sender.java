package io.github.sukhmanaulakh18.streamcore.lab;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;

/** Produces a generated workload on its schedule, with delayed records, and records what was sent. */
final class Sender {

    record Result(long sent, long errors, long startMs, long endMs, boolean stoppedByDeadline) {}

    private record Pending(long dueMs, long order, Planned p) {}

    private final KafkaProducer<byte[], byte[]> producer;
    private final String topic;
    private final long deadlineNanos;
    private final CancellationToken cancel;

    Sender(KafkaProducer<byte[], byte[]> producer, String topic, long deadlineNanos, CancellationToken cancel) {
        this.producer = producer;
        this.topic = topic;
        this.deadlineNanos = deadlineNanos;
        this.cancel = cancel;
    }

    Result run(Iterator<Planned> events, Expected expected) {
        long startMs = System.currentTimeMillis();
        long startNanos = System.nanoTime();
        AtomicLong errors = new AtomicLong();
        long sent = 0;
        long order = 0;
        boolean stopped = false;
        PriorityQueue<Pending> pending = new PriorityQueue<>(
                (a, b) -> a.dueMs != b.dueMs ? Long.compare(a.dueMs, b.dueMs) : Long.compare(a.order, b.order));
        outer:
        while (events.hasNext() || !pending.isEmpty()) {
            Planned next = events.hasNext() ? events.next() : null;
            long nextDue = next == null ? Long.MAX_VALUE : next.dueMs();
            while (!pending.isEmpty() && pending.peek().dueMs <= nextDue) {
                Pending p = pending.poll();
                if (!waitUntil(startNanos, p.dueMs)) {
                    stopped = true;
                    break outer;
                }
                send(p.p, startMs, errors);
                expected.recordSent(p.p);
                sent++;
            }
            if (next == null) {
                continue;
            }
            if (next.delayMs() > 0) {
                pending.add(new Pending(next.dueMs() + next.delayMs(), order++, next));
            } else {
                if (!waitUntil(startNanos, next.dueMs())) {
                    stopped = true;
                    break;
                }
                send(next, startMs, errors);
                expected.recordSent(next);
                sent++;
            }
        }
        producer.flush();
        return new Result(sent, errors.get(), startMs, System.currentTimeMillis(), stopped);
    }

    private boolean waitUntil(long startNanos, long dueMs) {
        long target = startNanos + dueMs * 1_000_000L;
        while (true) {
            if (cancel.isCancelled()) {
                throw new LabException.Cancelled();
            }
            long now = System.nanoTime();
            if (now >= deadlineNanos) {
                return false;
            }
            long wait = target - now;
            if (wait <= 0) {
                return true;
            }
            LockSupport.parkNanos(Math.min(wait, 20_000_000L));
        }
    }

    private void send(Planned p, long startMs, AtomicLong errors) {
        byte[] value = p.valid()
                ? p.event().withProducedAt(System.currentTimeMillis()).toJson().getBytes(StandardCharsets.UTF_8)
                : p.raw();
        Long ts = p.outOfBandTs() ? startMs + p.dueMs() : null;
        producer.send(new ProducerRecord<>(topic, p.partition(), ts, p.key().getBytes(StandardCharsets.UTF_8), value),
                (md, ex) -> {
                    if (ex != null) {
                        errors.incrementAndGet();
                    }
                });
    }
}
