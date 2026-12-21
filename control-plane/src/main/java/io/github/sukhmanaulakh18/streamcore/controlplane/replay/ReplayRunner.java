package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.EventMapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawHeader;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.RawRecord;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaModels.ScanResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaSession;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Job;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Status;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Stored;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one claimed replay job (ADR-0019): reads the planned source range, writes each matching record to the target
 * with an idempotent {@code acks=all} producer, and saves progress after {@code checkpointRecords} records or
 * {@code checkpointInterval}, always after a flush, so a checkpoint never claims more than Kafka has acknowledged.
 * A heartbeat renews the database lease and reads the cancel flag. If the lease is lost the runner stops and writes
 * nothing more to the job; if the worker is halted it stops as a crash would, leaving the job running with its lease
 * to run out. A job resumed after either starts at {@code last_source_offset + 1}, so delivery is at least once.
 */
final class ReplayRunner {

    static final String H_ID = "streamcore-replay-id";
    static final String H_SOURCE = "streamcore-source";
    static final String H_AT = "streamcore-replayed-at";
    private static final Set<String> OWN_HEADERS = Set.of(H_ID, H_SOURCE, H_AT);
    private static final int CYCLE_RECORDS = 50_000;
    private static final long CYCLE_DEADLINE_MS = 60_000;
    private static final int MAX_STALLS = 5;
    private static final int MAX_ERROR = 300;
    private static final Logger log = LoggerFactory.getLogger(ReplayRunner.class);

    /** Thrown inside the run to unwind like a crash: nothing is written to the job. */
    private static final class Halted extends RuntimeException {
        Halted() {
            super(null, null, false, false);
        }
    }

    private enum Stop { DONE, CANCEL, LOST }

    /** What the runner needs from the worker. */
    record Env(ClusterService clusters, KafkaGateway gateway, ReplayRepository repository, WorkspaceTx tx, AuditLog audit,
            StreamcoreProperties properties, EventMapper mapper, Clock clock, ScheduledExecutorService heartbeats,
            BooleanSupplier halted) {}

    private final Env env;
    private final String owner;
    private final UUID ws;
    private final UUID id;
    private final Job job;
    private final Boolean approvedTargetSandbox;
    private final String approvedTargetBootstrap;
    private final String needle;
    private final double leaseSeconds;
    private final AuditActor actor = AuditActor.system("replay-worker");

    private volatile boolean cancel;
    private volatile boolean lost;
    private volatile long lastRenewNanos = System.nanoTime();

    private long written;
    private Long lastOffset;
    private long checkpointedWritten;
    private Long checkpointedOffset;
    private long checkpointNanos = System.nanoTime();
    private Stop stop;
    private ReplayProducer producer;

    ReplayRunner(Env env, String owner, Stored claimed) {
        this.env = env;
        this.owner = owner;
        this.ws = claimed.workspaceId();
        this.job = claimed.job();
        this.id = job.id();
        this.approvedTargetSandbox = claimed.approvedTargetSandbox();
        this.approvedTargetBootstrap = claimed.approvedTargetBootstrap();
        this.cancel = claimed.cancelRequested();
        this.written = job.recordsDone();
        this.checkpointedWritten = job.recordsDone();
        this.lastOffset = job.lastSourceOffset();
        this.checkpointedOffset = job.lastSourceOffset();
        this.needle = EventMapper.needle(job.source().filter());
        this.leaseSeconds = env.properties().replay().lease().toMillis() / 1000.0;
    }

    void run() {
        ScheduledFuture<?> beat = null;
        try {
            long period = Math.max(50, Math.min(env.properties().replay().cancelPoll().toMillis(),
                    env.properties().replay().renewEvery().toMillis()));
            beat = env.heartbeats().scheduleWithFixedDelay(this::tick, period, period, TimeUnit.MILLISECONDS);
            execute();
        } catch (Halted h) {
            log.warn("Replay {} stopped without finishing (worker halted)", id);
        } catch (RuntimeException e) {
            if (env.halted().getAsBoolean()) {
                // Stopping interrupts the threads, which surfaces as all kinds of client errors; it is not a failure.
                log.warn("Replay {} stopped without finishing (worker halted)", id);
            } else {
                fail(e);
            }
        } finally {
            if (beat != null) {
                beat.cancel(false);
            }
        }
    }

    private void execute() {
        requireTargetUnchanged();
        ClusterConnection source = env.clusters().connection(ws, job.source().clusterId().toString());
        ClusterConnection target = env.clusters().connection(ws, job.target().clusterId().toString());
        // A producer asks the broker for the topic's metadata, and a broker may create an unknown topic on that request;
        // a replay never creates topics, so look first (the topic was also checked at plan and at approval).
        try (KafkaSession targetSession = env.gateway().open(target)) {
            if (targetSession.describeTopics(List.of(job.target().topic())).isEmpty()) {
                throw new IllegalStateException("The target topic does not exist; a replay never creates topics.");
            }
        }
        boolean clean = false;
        try (KafkaSession session = env.gateway().open(source)) {
            producer = new ReplayProducer(target, env.properties());
            stopIfRequested();
            long next = lastOffset == null ? job.plan().firstOffset() : lastOffset + 1;
            long end = job.plan().lastOffset() + 1;
            TokenBucket bucket = new TokenBucket(job.options().recordsPerSecond(),
                    Math.max(1, job.options().recordsPerSecond() / 10.0), System::nanoTime);
            int stalls = 0;
            while (stop == null && next < end) {
                long before = next;
                ScanResult r = session.scan(job.source().topic(), job.source().partition(), next, end, CYCLE_RECORDS,
                        CYCLE_DEADLINE_MS, record -> onRecord(record, bucket));
                if (stop != null || r.nextOffset() == null) {
                    break;
                }
                next = r.nextOffset();
                stalls = next == before && r.scanned() == 0 ? stalls + 1 : 0;
                if (stalls >= MAX_STALLS) {
                    throw new IllegalStateException("The source stopped returning records at offset " + next + ".");
                }
            }
            checkHalted();
            if (stop == Stop.LOST) {
                return;
            }
            producer.flush();
            clean = true;
        } finally {
            closeProducer(clean);
        }
        switch (stop == null ? Stop.DONE : stop) {
            case CANCEL -> finish(Status.CANCELLED, null, "replay.cancelled");
            case DONE -> {
                if (written == job.plan().records()) {
                    finish(Status.SUCCEEDED, null, "replay.succeeded");
                } else {
                    finish(Status.FAILED, "The source range changed while replaying: wrote " + written + " of "
                            + job.plan().records() + " planned records.", "replay.failed");
                }
            }
            case LOST -> { }
        }
    }

    /** The approval covered the target cluster as it was then; a changed sandbox flag or bootstrap list voids it. */
    private void requireTargetUnchanged() {
        if (approvedTargetSandbox == null || approvedTargetBootstrap == null) {
            return; // approved before the target was recorded
        }
        var target = env.clusters().get(ws, job.target().clusterId().toString());
        if (target.isSandbox() != approvedTargetSandbox || !target.bootstrapServers().equals(approvedTargetBootstrap)) {
            throw new IllegalStateException("The target cluster's sandbox flag or bootstrap servers changed after approval; "
                    + "nothing was written. Plan and approve the replay again.");
        }
    }

    /** Called by the scan for every record in offset order. Returns true to stop scanning. */
    private boolean onRecord(RawRecord r, TokenBucket bucket) {
        checkHalted();
        if (stopIfRequested()) {
            return true;
        }
        if (written >= job.plan().records() || r.offset() > job.plan().lastOffset()) {
            stop = Stop.DONE;
            return true;
        }
        if (!env.mapper().matches(r, needle)) {
            return false;
        }
        long wait;
        while ((wait = bucket.tryAcquire()) > 0) {
            LockSupport.parkNanos(Math.min(wait, 20_000_000L));
            checkHalted();
            if (stopIfRequested()) {
                return true;
            }
        }
        producer.send(build(r));
        written++;
        lastOffset = r.offset();
        if (written - checkpointedWritten >= env.properties().replay().checkpointRecords()
                || System.nanoTime() - checkpointNanos >= env.properties().replay().checkpointInterval().toNanos()) {
            producer.flush();
            checkpoint();
        }
        if (written >= job.plan().records()) {
            stop = Stop.DONE;
            return true;
        }
        return stop != null;
    }

    private ProducerRecord<byte[], byte[]> build(RawRecord r) {
        var o = job.options();
        List<Header> headers = new ArrayList<>();
        if (o.keepHeaders()) {
            for (RawHeader h : r.headers()) {
                if (!OWN_HEADERS.contains(h.key())) {
                    headers.add(new RecordHeader(h.key(), h.value()));
                }
            }
        }
        headers.add(new RecordHeader(H_ID, id.toString().getBytes(StandardCharsets.UTF_8)));
        headers.add(new RecordHeader(H_SOURCE,
                (job.source().topic() + "/" + r.partition() + "/" + r.offset()).getBytes(StandardCharsets.UTF_8)));
        headers.add(new RecordHeader(H_AT, env.clock().instant().toString().getBytes(StandardCharsets.UTF_8)));
        Long timestamp = o.keepTimestamps() && r.timestampMs() >= 0 ? r.timestampMs() : null;
        return new ProducerRecord<>(job.target().topic(), job.target().partition(), timestamp,
                o.keepKeys() ? r.key() : null, r.value(), headers);
    }

    // ---- progress, lease, cancel ------------------------------------------------------------------------------

    private void checkpoint() {
        boolean held = env.tx().inWorkspace(ws, () -> env.repository().checkpoint(ws, id, owner, written, lastOffset,
                leaseSeconds));
        checkpointedWritten = written;
        checkpointedOffset = lastOffset;
        checkpointNanos = System.nanoTime();
        if (held) {
            lastRenewNanos = System.nanoTime();
        } else {
            lost = true;
        }
    }

    private void tick() {
        if (env.halted().getAsBoolean()) {
            return;
        }
        try {
            boolean renew = System.nanoTime() - lastRenewNanos >= env.properties().replay().renewEvery().toNanos();
            Optional<Boolean> cancelRequested = env.tx().inWorkspace(ws,
                    () -> env.repository().heartbeat(ws, id, owner, leaseSeconds, renew));
            if (cancelRequested.isEmpty()) {
                lost = true;
                return;
            }
            if (renew) {
                lastRenewNanos = System.nanoTime();
            }
            if (cancelRequested.get()) {
                cancel = true;
            }
        } catch (RuntimeException e) {
            log.warn("Replay {}: heartbeat failed: {}", id, shortError(e));
            // Do not keep writing after our lease may have been given to another worker.
            if (System.nanoTime() - lastRenewNanos > Duration.ofMillis((long) (leaseSeconds * 800)).toNanos()) {
                lost = true;
            }
        }
    }

    private void checkHalted() {
        if (env.halted().getAsBoolean()) {
            throw new Halted();
        }
    }

    /** True (and {@code stop} set) when the job was cancelled or its lease is gone. */
    private boolean stopIfRequested() {
        if (lost) {
            stop = Stop.LOST;
        } else if (cancel && stop == null) {
            stop = Stop.CANCEL;
        }
        return stop != null;
    }

    private void closeProducer(boolean clean) {
        if (producer == null) {
            return;
        }
        try {
            if (clean) {
                producer.close();
            } else {
                producer.abort();
            }
        } catch (RuntimeException e) {
            log.warn("Replay {}: closing the producer failed: {}", id, shortError(e));
        }
    }

    // ---- ending -----------------------------------------------------------------------------------------------

    private void finish(String status, String error, String action) {
        Boolean held = env.tx().inWorkspace(ws, () -> {
            if (!env.repository().finish(ws, id, owner, status, written, lastOffset, error)) {
                return false;
            }
            Job updated = env.repository().find(ws, id).orElseThrow().job();
            env.audit().append(ws, actor, action, id.toString(), ReplayService.details(updated));
            return true;
        });
        if (held) {
            log.info("Replay {} {} after {} records", id, status, written);
        } else {
            log.warn("Replay {} finished as {} but its lease was lost; leaving the job to its new owner", id, status);
        }
    }

    private void fail(RuntimeException e) {
        // Only what a checkpoint confirmed is recorded as done; anything written after it may be repeated by a new plan.
        closeProducer(false);
        written = checkpointedWritten;
        lastOffset = checkpointedOffset;
        String message = shortError(e);
        log.warn("Replay {} failed: {}", id, message);
        try {
            finish(Status.FAILED, message, "replay.failed");
        } catch (RuntimeException again) {
            log.error("Replay {}: could not record the failure: {}", id, shortError(again));
        }
    }

    static String shortError(Throwable e) {
        String text = e instanceof ApiException
                ? e.getMessage()
                : e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        text = text.replaceAll("[\\r\\n\\t]+", " ");
        return text.length() > MAX_ERROR ? text.substring(0, MAX_ERROR) : text;
    }
}
