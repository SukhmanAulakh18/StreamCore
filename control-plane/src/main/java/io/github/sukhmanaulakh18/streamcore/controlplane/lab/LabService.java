package io.github.sukhmanaulakh18.streamcore.controlplane.lab;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Catalogue;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Create;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabDtos.Run;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabRepository.Interrupted;
import io.github.sukhmanaulakh18.streamcore.controlplane.lab.LabRepository.Stored;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookEvents;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.lab.CancellationToken;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentCatalog;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentId;
import io.github.sukhmanaulakh18.streamcore.lab.LabException;
import io.github.sukhmanaulakh18.streamcore.lab.LabReport;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunRequest;
import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starts, tracks and cancels lab runs (ADR-0020). A run is a row in {@code lab_runs} plus a task on a bounded
 * executor; the library does the work and this class only records its progress and outcome and audits it.
 */
@Service
public class LabService {
    private static final Logger log = LoggerFactory.getLogger(LabService.class);
    private static final AuditActor RUNNER = AuditActor.system("lab-runner");
    private static final int MAX_PROGRESS_CHARS = 300;
    private static final int MAX_ERROR_CHARS = 500;
    static final String RESTART_ERROR = "control plane restarted";
    static final String TIMEOUT_ERROR = "The run exceeded its maximum duration.";
    private static final Duration HEARTBEAT_EVERY = Duration.ofSeconds(10);
    /** A run whose owner has not been heard of for this long is considered orphaned. */
    static final Duration STALE_AFTER = Duration.ofSeconds(60);
    private static final Duration SWEEP_EVERY = Duration.ofSeconds(30);
    /** Extra time past a run's own maximum duration before a new start may close it. */
    static final Duration DEADLINE_GRACE = Duration.ofMinutes(2);
    private static final int FINISH_ATTEMPTS = 4;

    private record Active(UUID workspaceId, CancellationToken token) {}

    private final LabGateway gateway;
    private final LabRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final WebhookEvents webhooks;
    private final JsonMapper json;
    private final Clock clock;
    private final Semaphore permits;
    private final ExecutorService executor;
    private final Map<UUID, Active> tokens = new ConcurrentHashMap<>();
    /** Test hook: base of the backoff between attempts to record a run's end. */
    long finishBackoffMillis = 200;
    private final String instanceId = UUID.randomUUID().toString();
    private final ScheduledExecutorService scheduler;

    public LabService(LabGateway gateway, LabRepository repository, WorkspaceTx tx, AuditLog audit, JsonMapper json,
            StreamcoreProperties properties, Clock clock, WebhookEvents webhooks) {
        this.webhooks = webhooks;
        this.gateway = gateway;
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
        int max = Math.max(1, properties.lab().maxConcurrentRuns());
        this.permits = new Semaphore(max);
        this.executor = Executors.newFixedThreadPool(max, r -> {
            Thread t = new Thread(r, "lab-run");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lab-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    @PostConstruct
    void startScheduler() {
        scheduler.scheduleWithFixedDelay(this::heartbeat, HEARTBEAT_EVERY.toSeconds(), HEARTBEAT_EVERY.toSeconds(),
                TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::sweep, SWEEP_EVERY.toSeconds(), SWEEP_EVERY.toSeconds(), TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
        tokens.values().forEach(a -> a.token().cancel());
        executor.shutdownNow();
    }

    /**
     * Tells the database this instance is alive for each run it executes, and stops the runs that were cancelled through
     * another instance or that this instance no longer owns (another instance closed them).
     */
    void heartbeat() {
        tokens.forEach((id, active) -> {
            try {
                Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
                Optional<Boolean> cancelRequested = tx.inWorkspace(active.workspaceId(),
                        () -> repository.heartbeat(active.workspaceId(), id, instanceId, now));
                if (cancelRequested.isEmpty() && !active.token().isCancelled()) {
                    log.warn("Lab run {} is no longer owned by this instance (it was closed elsewhere); stopping it", id);
                }
                if (cancelRequested.orElse(true)) {
                    active.token().cancel();
                }
            } catch (RuntimeException e) {
                log.warn("Lab heartbeat for run {} failed: {}", id, e.getClass().getName());
            }
        });
    }

    private void sweep() {
        try {
            recoverInterruptedRuns();
        } catch (RuntimeException e) {
            log.warn("Lab recovery sweep failed: {}", e.getClass().getName());
        }
    }

    // ---- reads ------------------------------------------------------------------------------------------------

    public Catalogue catalogue() {
        Map<String, String> unavailable = new LinkedHashMap<>();
        try {
            gateway.requireToxiproxy(); // the same check start() makes
        } catch (ApiException e) {
            unavailable.put(ExperimentId.DEPENDENCY_FAILURE.id(), e.getMessage());
        }
        return new Catalogue(ExperimentCatalog.experiments(), ExperimentCatalog.sampleBugs(), unavailable);
    }

    public Paging.Page<Run> list(UUID ws, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<Stored> rows = tx.inWorkspace(ws, () -> repository.page(
                ws, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1));
        List<Run> runs = rows.stream().map(s -> s.run().withoutReport()).toList();
        if (runs.size() <= limit) {
            return new Paging.Page<>(runs, null);
        }
        List<Run> items = new ArrayList<>(runs.subList(0, limit));
        Run last = items.get(limit - 1);
        return new Paging.Page<>(items, Cursors.encodeKeyset(last.startedAt(), last.id()));
    }

    public Run get(UUID ws, String runId) {
        return load(ws, runId).run();
    }

    private Stored load(UUID ws, String runId) {
        UUID id;
        try {
            id = UUID.fromString(runId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Lab run");
        }
        return tx.inWorkspace(ws, () -> repository.find(ws, id)).orElseThrow(() -> ApiException.notFound("Lab run"));
    }

    // ---- start ------------------------------------------------------------------------------------------------

    public Run start(WorkspaceContext ctx, Create body) {
        UUID ws = ctx.id();
        ExperimentId experiment = parseExperiment(body.experiment());
        UUID clusterId = parseCluster(body.clusterId());
        Set<SampleBug> bugs = parseBugs(body.sampleBugs());
        Map<String, Object> config = body.config() == null ? Map.of() : body.config();
        if (config.values().stream().anyMatch(Objects::isNull)) {
            throw ApiException.validation("config", "Values must not be null.");
        }

        closeRunsPastTheirDeadline(ws);
        gateway.requireSandbox(ws, clusterId);
        try {
            ExperimentCatalog.resolve(experiment, config);
        } catch (IllegalArgumentException e) {
            throw ApiException.unprocessable(e.getMessage());
        }
        if (experiment == ExperimentId.DEPENDENCY_FAILURE) {
            gateway.requireToxiproxy();
        }
        if (!permits.tryAcquire()) {
            throw ApiException.conflict("The lab is busy with another run (the control plane runs at most "
                    + "streamcore.lab.max-concurrent-runs at a time). Try again when it has finished.");
        }
        LabRunRequest request = LabRunRequest.of(experiment, config, bugs);
        UUID id = request.runId();
        Create stored = new Create(experiment.id(), clusterId.toString(), new LinkedHashMap<>(config),
                bugs.stream().map(SampleBug::id).sorted().toList());
        Run run;
        try {
            UUID requestedBy = requester(ws, ctx.caller());
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            run = tx.inWorkspace(ws, () -> {
                repository.insert(ws, id, experiment.id(), clusterId, stored, requestedBy, now, instanceId);
                audit.append(ws, "lab.run_started", id.toString(), Map.of("experiment", experiment.id(),
                        "clusterId", clusterId.toString(), "sampleBugs", stored.sampleBugs()));
                return repository.find(ws, id).orElseThrow().run();
            });
        } catch (DuplicateKeyException e) {
            permits.release();
            throw ApiException.conflict("Another lab run is active in this workspace. Wait for it to finish or cancel it.");
        } catch (RuntimeException e) {
            permits.release();
            throw e;
        }
        CancellationToken token = new CancellationToken();
        tokens.put(id, new Active(ws, token));
        try {
            executor.execute(() -> execute(ws, id, clusterId, request, token));
        } catch (RuntimeException e) {
            tokens.remove(id);
            permits.release();
            finish(ws, id, "error", null, "The run could not be scheduled.");
            throw e;
        }
        return run;
    }

    /**
     * A run still marked running well past its own maximum duration plus a grace period is dead whatever its owner says
     * (a lost final update, a stuck thread): close it as an error so it cannot block the workspace for ever.
     */
    private void closeRunsPastTheirDeadline(UUID ws) {
        Instant now = Instant.now(clock);
        for (LabRepository.RunningRun run : tx.inWorkspace(ws, () -> repository.running(ws))) {
            long seconds;
            try {
                seconds = ExperimentCatalog.resolve(ExperimentId.fromId(run.experiment()), run.config())
                        .longValue("maxDurationSeconds");
            } catch (RuntimeException e) {
                seconds = ExperimentCatalog.MAX_DURATION_SECONDS;
            }
            if (run.startedAt().plusSeconds(seconds).plus(DEADLINE_GRACE).isBefore(now)) {
                Active active = tokens.get(run.id());
                if (active != null) {
                    active.token().cancel();
                }
                log.warn("Lab run {} is past its maximum duration; closing it", run.id());
                finish(ws, run.id(), "error", null, TIMEOUT_ERROR);
            }
        }
    }

    private static ExperimentId parseExperiment(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation("experiment", "Is required.");
        }
        try {
            return ExperimentId.fromId(value);
        } catch (IllegalArgumentException e) {
            throw ApiException.validation("experiment", "Unknown experiment.");
        }
    }

    private static UUID parseCluster(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation("clusterId", "Is required.");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw ApiException.validation("clusterId", "Must be a UUID.");
        }
    }

    private static Set<SampleBug> parseBugs(List<String> ids) {
        Set<SampleBug> bugs = new LinkedHashSet<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids == null ? List.<String>of() : ids) {
            if (id == null || !seen.add(id)) {
                throw ApiException.validation("sampleBugs", "Must be unique sample bug ids.");
            }
            try {
                bugs.add(SampleBug.fromId(id));
            } catch (IllegalArgumentException e) {
                throw ApiException.validation("sampleBugs", "Unknown sample bug '" + id + "'.");
            }
        }
        return bugs;
    }

    private UUID requester(UUID ws, Caller caller) {
        return switch (caller) {
            case Caller.User u -> u.id();
            case Caller.Token t -> t.userId();
            case Caller.Key k -> tx.inWorkspace(ws, () -> repository.keyCreator(ws, k.id()))
                    .orElseThrow(ApiException::unauthorized);
        };
    }

    // ---- execution ----------------------------------------------------------------------------------------------

    private void execute(UUID ws, UUID id, UUID clusterId, LabRunRequest request, CancellationToken token) {
        try {
            LabReport report = gateway.run(ws, clusterId, request, (phase, message) -> progress(ws, id, phase, message),
                    token);
            finish(ws, id, report.status(), json.writeValueAsString(report), null);
        } catch (LabException.Cancelled e) {
            finish(ws, id, "cancelled", null, null);
        } catch (LabException | IllegalArgumentException | ApiException e) {
            finish(ws, id, "error", null, bounded(e.getMessage(), MAX_ERROR_CHARS));
        } catch (RuntimeException e) {
            log.warn("Lab run {} failed unexpectedly: {}", id, e.getClass().getName());
            finish(ws, id, "error", null, "The run failed unexpectedly.");
        } finally {
            tokens.remove(id);
            permits.release();
        }
    }

    private void progress(UUID ws, UUID id, String phase, String message) {
        try {
            String text = bounded(phase + ": " + message, MAX_PROGRESS_CHARS);
            tx.inWorkspace(ws, () -> repository.progress(ws, id, text));
        } catch (RuntimeException e) {
            log.debug("Could not record lab progress for {}", id);
        }
    }

    /** Records the end of a run; a failing update is retried a few times with a short backoff before giving up. */
    void finish(UUID ws, UUID id, String status, String reportJson, String error) {
        for (int attempt = 1; ; attempt++) {
            try {
                Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
                tx.inWorkspace(ws, () -> {
                    if (repository.finish(ws, id, status, reportJson, error, now)) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        details.put("status", status);
                        if (error != null) {
                            details.put("error", error);
                        }
                        audit.append(ws, RUNNER, "lab.run_finished", id.toString(), details);
                        webhooks.labRunFinished(ws, id, status);
                    }
                });
                return;
            } catch (RuntimeException e) {
                if (attempt >= FINISH_ATTEMPTS) {
                    log.error("Could not record the end of lab run {}: {}", id, e.getClass().getName());
                    return;
                }
                log.warn("Recording the end of lab run {} failed (attempt {}): {}", id, attempt, e.getClass().getName());
                try {
                    Thread.sleep(finishBackoffMillis * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.error("Could not record the end of lab run {}: interrupted", id);
                    return;
                }
            }
        }
    }

    private static String bounded(String s, int max) {
        String text = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    // ---- cancel -----------------------------------------------------------------------------------------------

    public Run cancel(WorkspaceContext ctx, String runId) {
        UUID ws = ctx.id();
        Stored stored = load(ws, runId);
        UUID id = stored.run().id();
        if (!"running".equals(stored.run().status())) {
            throw ApiException.conflict("The run has already finished (" + stored.run().status() + ").");
        }
        tx.inWorkspace(ws, () -> {
            repository.requestCancel(ws, id);
            audit.append(ws, "lab.run_cancelled", id.toString(), Map.of("experiment", stored.run().experiment()));
        });
        Active active = tokens.get(id);
        if (active != null) {
            active.token().cancel();
        } else if (!ownedByAnotherLiveInstance(ws, id)) {
            // Not running in any live process (recovery has not closed it yet): close it here.
            finish(ws, id, "cancelled", null, null);
        }
        // Otherwise the owning instance sees cancel_requested at its next heartbeat and stops the run.
        return get(ws, runId);
    }

    private boolean ownedByAnotherLiveInstance(UUID ws, UUID id) {
        Instant cutoff = Instant.now(clock).minus(STALE_AFTER);
        return tx.inWorkspace(ws, () -> repository.owner(ws, id))
                .filter(o -> o.owner() != null && !o.owner().equals(instanceId) && o.heartbeatAt() != null
                        && !o.heartbeatAt().isBefore(cutoff))
                .isPresent();
    }

    // ---- recovery ---------------------------------------------------------------------------------------------

    /**
     * Runs whose owner has gone (no heartbeat for {@link #STALE_AFTER}, or none recorded) cannot be running now: mark
     * them as errors ("control plane restarted") and remove what those runs, and no others, left on their clusters, in
     * the effects schema and in Toxiproxy. Runs of live instances are never touched. Called at startup and every 30
     * seconds. The cleanup is asynchronous so startup does not wait for Kafka.
     *
     * @return how many runs were closed
     */
    @EventListener(ApplicationReadyEvent.class)
    public int recoverInterruptedRuns() {
        List<Interrupted> interrupted;
        try {
            Instant cutoff = Instant.now(clock).minus(STALE_AFTER);
            interrupted = tx.asLabRecovery(() -> repository.findStale(cutoff));
        } catch (RuntimeException e) {
            log.warn("Could not look for interrupted lab runs: {}", e.getClass().getName());
            return 0;
        }
        for (Interrupted run : interrupted) {
            finish(run.workspaceId(), run.id(), "error", null, RESTART_ERROR);
        }
        for (Interrupted run : interrupted) {
            executor.execute(() -> {
                try {
                    gateway.cleanupRun(run.workspaceId(), run.clusterId(), run.id()).failures()
                            .forEach(f -> log.warn("Lab cleanup of interrupted run {} left something behind: {}", run.id(),
                                    f.substring(0, Math.max(0, f.indexOf(':')))));
                } catch (RuntimeException e) {
                    log.warn("Lab cleanup of interrupted run {} failed: {}", run.id(), e.getClass().getName());
                }
            });
        }
        if (!interrupted.isEmpty()) {
            log.warn("Marked {} lab run(s) from a previous process as error", interrupted.size());
        }
        return interrupted.size();
    }
}
