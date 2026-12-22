package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.EventMapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.KafkaGateway;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos.Status;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Candidate;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Stored;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Finds approved replay jobs and runs them (ADR-0019). A small pool of threads polls the database; a job is claimed
 * by a conditional update inside its own workspace's scope that takes a lease of {@code replay.lease}, and only when no
 * other job of the same target cluster holds a live lease (one running job per target cluster; claims for one target
 * are serialised by an advisory lock). A running job whose lease has run out, because its worker died, is claimed
 * again and resumed from its last checkpoint.
 *
 * <p>Row-level security hides other workspaces' jobs, so finding work uses a transaction-local setting
 * ({@code streamcore.replay_worker}) that opens {@code replay_jobs} for SELECT only (V4). The worker learns the id and
 * the workspace of a job that way and does everything else in that workspace's own scope.
 */
@Component
public class ReplayWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReplayWorker.class);

    private final ReplayRepository repository;
    private final ReplayService service;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final StreamcoreProperties properties;
    private final ClusterService clusters;
    private final KafkaGateway gateway;
    private final EventMapper mapper;
    private final Clock clock;

    private final Set<UUID> active = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private volatile boolean halted;
    private volatile String owner = "worker-" + UUID.randomUUID();
    private volatile long lastSweepNanos;
    private ScheduledExecutorService poller;
    private ScheduledExecutorService heartbeats;
    private ExecutorService pool;

    private final StreamcoreMetrics metrics;

    public ReplayWorker(ReplayRepository repository, ReplayService service, WorkspaceTx tx, AuditLog audit,
            StreamcoreProperties properties, ClusterService clusters, KafkaGateway gateway, EventMapper mapper,
            Clock clock, StreamcoreMetrics metrics) {
        this.metrics = metrics;
        this.repository = repository;
        this.service = service;
        this.tx = tx;
        this.audit = audit;
        this.properties = properties;
        this.clusters = clusters;
        this.gateway = gateway;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.replay().workerEnabled()) {
            return;
        }
        halted = false;
        owner = "worker-" + UUID.randomUUID();
        AtomicInteger n = new AtomicInteger();
        pool = Executors.newFixedThreadPool(properties.replay().workers(), r -> thread(r, "replay-run-" + n.incrementAndGet()));
        heartbeats = Executors.newScheduledThreadPool(1, r -> thread(r, "replay-heartbeat"));
        poller = Executors.newSingleThreadScheduledExecutor(r -> thread(r, "replay-poller"));
        long every = Math.max(50, properties.replay().pollInterval().toMillis());
        poller.scheduleWithFixedDelay(this::poll, every, every, TimeUnit.MILLISECONDS);
        running = true;
        log.info("Replay worker {} started ({} threads, lease {})", owner, properties.replay().workers(),
                properties.replay().lease());
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        // A job that is still running is left running: its lease runs out and a worker resumes it from its checkpoint.
        halt();
    }

    /**
     * Stops polling and makes every job this worker is running stop as if the process had died: no status change, no
     * checkpoint, no lease release, in-flight records dropped. Used on shutdown and by the crash and resume tests.
     * {@link #start()} starts a fresh worker identity.
     */
    public synchronized void halt() {
        halted = true;
        running = false;
        if (poller != null) {
            poller.shutdownNow();
            pool.shutdownNow();
            try {
                pool.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            heartbeats.shutdownNow();
        }
        log.info("Replay worker {} halted", owner);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** The jobs this worker is running now. */
    public Set<UUID> activeJobs() {
        return Set.copyOf(active);
    }

    private static Thread thread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** One polling round: expire overdue plans now and then, claim jobs while there are free threads. */
    void poll() {
        try {
            if (halted) {
                return;
            }
            long now = System.nanoTime();
            if (lastSweepNanos == 0 || now - lastSweepNanos >= properties.replay().sweepInterval().toNanos()) {
                lastSweepNanos = now;
                service.expireStale();
            }
            int free = properties.replay().workers() - active.size();
            if (free <= 0) {
                return;
            }
            int want = Math.max(10, free * 5);
            List<Candidate> candidates = tx.asReplayWorker(() -> repository.claimable(want));
            for (Candidate c : candidates) {
                if (free <= 0 || halted) {
                    return;
                }
                if (active.contains(c.id())) {
                    continue;
                }
                Optional<Stored> claimed = claim(c);
                if (claimed.isPresent()) {
                    start(claimed.get());
                    free--;
                }
            }
        } catch (RuntimeException e) {
            log.warn("Replay worker poll failed: {}", ReplayRunner.shortError(e));
        }
    }

    private void start(Stored claimed) {
        UUID id = claimed.job().id();
        active.add(id);
        String me = owner;
        ReplayRunner runner = new ReplayRunner(
                new ReplayRunner.Env(clusters, gateway, repository, tx, audit, properties, mapper, clock, heartbeats,
                        () -> halted), me, claimed);
        try {
            pool.execute(() -> {
                try {
                    runner.run();
                } finally {
                    active.remove(id);
                }
            });
        } catch (RuntimeException e) {
            active.remove(id);
            throw e;
        }
    }

    /** Takes the lease of a job if it can run now; audits the start or the resumption. */
    Optional<Stored> claim(Candidate c) {
        UUID ws = c.workspaceId();
        double leaseSeconds = properties.replay().lease().toMillis() / 1000.0;
        return tx.inWorkspace(ws, () -> {
            Optional<Stored> peek = repository.find(ws, c.id());
            if (peek.isEmpty()) {
                return Optional.empty();
            }
            repository.lockTarget(peek.get().targetClusterId());
            Optional<Stored> locked = repository.lockClaimable(ws, c.id());
            if (locked.isEmpty()) {
                return Optional.empty();
            }
            boolean resumed = Status.RUNNING.equals(locked.get().job().status());
            repository.claim(ws, c.id(), owner, leaseSeconds);
            Stored claimed = repository.find(ws, c.id()).orElseThrow();
            if (!resumed) {
                metrics.replayJob(Status.RUNNING);
            }
            audit.append(ws, AuditActor.system("replay-worker"), resumed ? "replay.resumed" : "replay.started",
                    c.id().toString(), ReplayService.details(claimed.job()));
            return Optional.of(claimed);
        });
    }
}
