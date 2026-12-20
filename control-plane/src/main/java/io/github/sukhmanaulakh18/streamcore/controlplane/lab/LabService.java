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
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.lab.CancellationToken;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentCatalog;
import io.github.sukhmanaulakh18.streamcore.lab.ExperimentId;
import io.github.sukhmanaulakh18.streamcore.lab.LabException;
import io.github.sukhmanaulakh18.streamcore.lab.LabReport;
import io.github.sukhmanaulakh18.streamcore.lab.LabRunRequest;
import io.github.sukhmanaulakh18.streamcore.labsample.SampleBug;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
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

    private final LabGateway gateway;
    private final LabRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final JsonMapper json;
    private final Clock clock;
    private final Semaphore permits;
    private final ExecutorService executor;
    private final Map<UUID, CancellationToken> tokens = new ConcurrentHashMap<>();

    public LabService(LabGateway gateway, LabRepository repository, WorkspaceTx tx, AuditLog audit, JsonMapper json,
            StreamcoreProperties properties, Clock clock) {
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
    }

    @PreDestroy
    void shutdown() {
        tokens.values().forEach(CancellationToken::cancel);
        executor.shutdownNow();
    }

    // ---- reads ------------------------------------------------------------------------------------------------

    public Catalogue catalogue() {
        return new Catalogue(ExperimentCatalog.experiments(), ExperimentCatalog.sampleBugs());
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
                repository.insert(ws, id, experiment.id(), clusterId, stored, requestedBy, now);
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
        tokens.put(id, token);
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

    private void finish(UUID ws, UUID id, String status, String reportJson, String error) {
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
                }
            });
        } catch (RuntimeException e) {
            log.error("Could not record the end of lab run {}: {}", id, e.getClass().getName());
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
        CancellationToken token = tokens.get(id);
        if (token != null) {
            token.cancel();
        } else {
            // Not running in this process (startup recovery should have closed it): close it here.
            finish(ws, id, "cancelled", null, null);
        }
        return get(ws, runId);
    }

    // ---- recovery ---------------------------------------------------------------------------------------------

    /**
     * Runs a previous process left as running cannot be running now: mark them as errors ("control plane restarted")
     * and remove what they left on their clusters. The cleanup is asynchronous so startup does not wait for Kafka.
     *
     * @return how many runs were closed
     */
    @EventListener(ApplicationReadyEvent.class)
    public int recoverInterruptedRuns() {
        List<Interrupted> interrupted;
        try {
            interrupted = tx.asLabRecovery(repository::findRunning);
        } catch (RuntimeException e) {
            log.warn("Could not look for interrupted lab runs: {}", e.getClass().getName());
            return 0;
        }
        for (Interrupted run : interrupted) {
            finish(run.workspaceId(), run.id(), "error", null, RESTART_ERROR);
        }
        Set<List<UUID>> clusters = new LinkedHashSet<>();
        interrupted.forEach(r -> clusters.add(List.of(r.workspaceId(), r.clusterId())));
        for (List<UUID> c : clusters) {
            executor.execute(() -> {
                try {
                    gateway.cleanup(c.get(0), c.get(1), Duration.ZERO);
                } catch (RuntimeException e) {
                    log.warn("Lab cleanup after restart failed for a cluster: {}", e.getClass().getName());
                }
            });
        }
        if (!interrupted.isEmpty()) {
            log.warn("Marked {} lab run(s) from a previous process as error", interrupted.size());
        }
        return interrupted.size();
    }
}
