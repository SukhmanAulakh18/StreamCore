package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.NoModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConnectionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.SessionRunner;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicSettingsRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookEvents;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Starts and reads diagnostic reports (ADR-0023). A report is a row in {@code diagnostic_reports} plus a task on a
 * bounded executor that collects a snapshot, runs the rules and the optional model, and records the outcome.
 */
@Service
public class DiagnosticsService {

    private static final Logger log = LoggerFactory.getLogger(DiagnosticsService.class);
    private static final AuditActor RUNNER = AuditActor.system("diagnostics");
    static final int MAX_RUNNING_PER_WORKSPACE = 2;
    private static final int MAX_RUNNING_PER_PROCESS = 8;
    /** A report still running this long after its start has lost its process and no longer counts. */
    private static final Duration STALE_AFTER = Duration.ofMinutes(10);
    static final String UNFINISHED_ERROR = "The collection did not finish.";
    static final String FAILED_ERROR = "The collection failed unexpectedly.";

    private final SessionRunner runner;
    private final ClusterService clusters;
    private final TopicSettingsRepository settings;
    private final DiagnosticsRepository repository;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;
    private final Thresholds thresholds;
    private final SnapshotCollector collector;
    private final DiagnosisModel model;
    private final StreamcoreMetrics metrics;
    private final WebhookEvents webhooks;
    private final WorkspaceSettingsService guardrails;
    private final long dailyTokenBudget;
    private final Semaphore permits = new Semaphore(MAX_RUNNING_PER_PROCESS);
    private final ExecutorService executor = Executors.newFixedThreadPool(MAX_RUNNING_PER_PROCESS, r -> {
        Thread t = new Thread(r, "diagnostics");
        t.setDaemon(true);
        return t;
    });

    public DiagnosticsService(SessionRunner runner, ClusterService clusters, TopicSettingsRepository settings,
            DiagnosticsRepository repository, WorkspaceTx tx, AuditLog audit, StreamcoreProperties properties,
            Clock clock, DiagnosisModel model,
            StreamcoreMetrics metrics, WebhookEvents webhooks, WorkspaceSettingsService guardrails) {
        this.guardrails = guardrails;
        this.webhooks = webhooks;
        this.metrics = metrics;
        this.model = model;
        this.runner = runner;
        this.clusters = clusters;
        this.settings = settings;
        this.repository = repository;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
        StreamcoreProperties.Diagnostics config = properties.diagnostics();
        this.thresholds = config.thresholds();
        this.dailyTokenBudget = config.model().dailyTokenBudget();
        this.collector = new SnapshotCollector(config.window(), config.maxTopics(), config.maxGroups(),
                properties.kafka().connectionTestTimeoutMs(), clock, Thread::sleep);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    public DiagnosticReport.Summary start(WorkspaceContext ctx, String clusterId) {
        UUID ws = ctx.id();
        UUID cluster = clusters.get(ws, clusterId).id();
        if (!permits.tryAcquire()) {
            throw ApiException.conflict("Too many diagnostic reports are being collected. Try again shortly.");
        }
        UUID id = UUID.randomUUID();
        Instant now = now();
        String startedBy = ctx.caller().actorLabel();
        boolean scheduled = false;
        try {
            tx.inWorkspace(ws, () -> {
                repository.lockWorkspace(ws);
                repository.failStale(ws, now.minus(STALE_AFTER), now, UNFINISHED_ERROR);
                if (repository.running(ws) >= MAX_RUNNING_PER_WORKSPACE) {
                    throw ApiException.conflict("This workspace already has " + MAX_RUNNING_PER_WORKSPACE
                            + " diagnostic reports running. Wait for one to finish.");
                }
                repository.insert(ws, id, cluster, startedBy, now, DiagnosticReport.ModelSection.skipped(
                        model instanceof NoModel ? "no model configured" : "the model was not run"));
                audit.append(ws, "diagnostics.started", id.toString(), Map.of("clusterId", cluster.toString()));
            });
            executor.execute(() -> execute(ws, id, cluster));
            scheduled = true;
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("A diagnostic report is already running for this cluster.");
        } finally {
            if (!scheduled) {
                permits.release();
            }
        }
        return new DiagnosticReport.Summary(id, cluster, DiagnosticReport.RUNNING, now, null, startedBy,
                DiagnosticReport.count(List.of()), null);
    }

    public Paging.Page<DiagnosticReport.Summary> list(UUID ws, String clusterId, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        UUID cluster = clusters.get(ws, clusterId).id();
        List<DiagnosticReport> rows = tx.inWorkspace(ws, () -> repository.page(
                ws, cluster, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1));
        boolean more = rows.size() > limit;
        List<DiagnosticReport.Summary> items =
                rows.stream().limit(limit).map(DiagnosticReport::summary).toList();
        return new Paging.Page<>(items,
                more ? Cursors.encodeKeyset(items.get(limit - 1).startedAt(), items.get(limit - 1).id()) : null);
    }

    public DiagnosticReport get(UUID ws, String clusterId, String reportId) {
        UUID cluster = clusters.get(ws, clusterId).id();
        UUID id;
        try {
            id = UUID.fromString(reportId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Diagnostic report");
        }
        return tx.inWorkspace(ws, () -> repository.find(ws, cluster, id))
                .orElseThrow(() -> ApiException.notFound("Diagnostic report"));
    }

    private void execute(UUID ws, UUID id, UUID cluster) {
        try {
            Map<String, Boolean> marks = tx.inWorkspace(ws, () -> settings.marks(ws, cluster));
            DiagnosticSnapshot snapshot = runner.run(ws, cluster.toString(), session -> {
                try {
                    return collector.collect(session, cluster.toString(), marks);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            });
            if (snapshot == null) {
                // Shutting down: clear the flag so the outcome can still be written.
                Thread.interrupted();
                finish(ws, id, cluster, DiagnosticReport.FAILED, null, List.of(), UNFINISHED_ERROR, null);
            } else {
                List<Finding> findings = Rules.evaluate(snapshot, thresholds);
                DiagnosticReport.ModelSection section = underPolicy(ws, cluster, runModel(ws, snapshot, findings));
                // The model call may have been interrupted by a shutdown: the findings are still written.
                Thread.interrupted();
                finish(ws, id, cluster, DiagnosticReport.DONE, snapshot, findings, null, section);
            }
        } catch (RuntimeException e) {
            // Exception messages can name hosts and internals (T-3): store and log no more than a fixed text and type.
            log.warn("Diagnostic report {} failed: {}", id, e.getClass().getName());
            String error = e instanceof KafkaException ? ConnectionService.publicMessage(e) : FAILED_ERROR;
            finish(ws, id, cluster, DiagnosticReport.FAILED, null, List.of(), error, null);
        } finally {
            permits.release();
        }
    }

    /** A model failure never fails the report: the rule findings are the result. */
    private DiagnosticReport.ModelSection runModel(UUID ws, DiagnosticSnapshot snapshot, List<Finding> findings) {
        try {
            if (overBudget(ws)) {
                metrics.modelCall(ModelResult.Status.SKIPPED_BUDGET);
                metrics.modelRun(ModelResult.Outcome.SKIPPED_BUDGET, null);
                return DiagnosticReport.ModelSection.overBudget();
            }
            ModelResult result = model.diagnose(snapshot, findings);
            metrics.modelCall(result.status());
            metrics.modelRun(result.outcome(), result.estimatedCostUsd());
            return DiagnosticReport.ModelSection.of(result);
        } catch (RuntimeException e) {
            log.warn("Diagnosis model failed: {}", e.getClass().getName());
            metrics.modelCall(ModelResult.Status.FAILED);
            metrics.modelRun(ModelResult.Outcome.ERROR, null);
            return DiagnosticReport.ModelSection.failed("model request failed (unexpected failure)");
        }
    }

    private DiagnosticReport.ModelSection underPolicy(UUID ws, UUID cluster, DiagnosticReport.ModelSection section) {
        if (section.proposal() == null && section.proposalDropped() == null) {
            return section;
        }
        return section.underPolicy(guardrails.modelProposals(ws),
                clusters.get(ws, cluster.toString()).isSandbox(), guardrails.requiresSecondApprover(ws));
    }

    /**
     * Whether the workspace has used its tokens for this UTC day. A soft limit: the reports being collected right now
     * are not in the sum.
     */
    private boolean overBudget(UUID ws) {
        if (dailyTokenBudget == 0 || model instanceof NoModel) {
            return false;
        }
        Instant today = now().truncatedTo(ChronoUnit.DAYS);
        return tx.inWorkspace(ws, () -> repository.modelTokensSince(ws, today)) >= dailyTokenBudget;
    }

    private void finish(UUID ws, UUID id, UUID cluster, String status, DiagnosticSnapshot snapshot, List<Finding> findings,
            String error, DiagnosticReport.ModelSection section) {
        try {
            Instant now = now();
            tx.inWorkspace(ws, () -> {
                if (repository.finish(ws, id, status, snapshot, findings, error, section, now)) {
                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("status", status);
                    details.put("findings", findings.size());
                    if (error != null) {
                        details.put("error", error);
                    }
                    details.put("model_used", section != null && section.used());
                    details.put("model_status",
                            (section == null ? ModelResult.Status.SKIPPED : section.status()).name());
                    audit.append(ws, RUNNER, "diagnostics.finished", id.toString(), details);
                    webhooks.diagnosticsFinding(ws, cluster, id, findings);
                }
            });
        } catch (RuntimeException e) {
            // The row stays RUNNING until a later start closes it as stale.
            log.error("Could not record the end of diagnostic report {}: {}", id, e.getClass().getName());
        }
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
