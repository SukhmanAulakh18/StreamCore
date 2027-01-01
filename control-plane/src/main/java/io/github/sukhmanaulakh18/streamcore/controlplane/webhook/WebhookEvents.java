package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes events to the outbox, inside the transaction of whatever caused them. Payloads hold ids, names, severities, a
 * summary and a console path: never record content, credentials, configs or tokens.
 */
@Component
public class WebhookEvents {

    public static final String DIAGNOSTICS_FINDING = "diagnostics.finding";
    public static final String LAB_RUN_FINISHED = "lab.run_finished";
    public static final String REPLAY_APPROVAL_NEEDED = "replay.approval_needed";
    public static final String OFFSET_RESET_APPROVAL_NEEDED = "offset_reset.approval_needed";
    static final String TEST = "webhook.test";
    /** What an endpoint can subscribe to. */
    static final List<String> ALL = List.of(DIAGNOSTICS_FINDING, LAB_RUN_FINISHED, REPLAY_APPROVAL_NEEDED,
            OFFSET_RESET_APPROVAL_NEEDED);

    private final WebhookRepository repository;
    private final JsonMapper json;
    private final Clock clock;

    public WebhookEvents(WebhookRepository repository, JsonMapper json, Clock clock) {
        this.repository = repository;
        this.json = json;
        this.clock = clock;
    }

    /** Nothing is sent for a report whose findings are all informational. */
    public void diagnosticsFinding(UUID ws, UUID clusterId, UUID reportId, List<Finding> findings) {
        List<Finding> serious = findings.stream().filter(f -> f.severity() != Finding.Severity.INFO).toList();
        if (serious.isEmpty()) {
            return;
        }
        boolean critical = serious.stream().anyMatch(f -> f.severity() == Finding.Severity.CRITICAL);
        String severity = critical ? "critical" : "warning";
        String cluster = repository.clusterName(ws, clusterId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("clusterId", clusterId);
        data.put("clusterName", cluster);
        data.put("reportId", reportId);
        data.put("findings", serious.stream()
                .map(f -> Map.of("ruleId", f.ruleId(), "severity", f.severity().name().toLowerCase(java.util.Locale.ROOT)))
                .toList());
        enqueue(ws, DIAGNOSTICS_FINDING, severity,
                "Diagnostics on cluster " + cluster + ": " + serious.size() + " finding(s), highest " + severity,
                "/clusters/" + clusterId + "/diagnostics/" + reportId,
                "streamcore:" + DIAGNOSTICS_FINDING + ":" + clusterId, data);
    }

    public void labRunFinished(UUID ws, UUID runId, String status) {
        String experiment = repository.labExperiment(ws, runId);
        String severity = status.equals("failed") || status.equals("error") ? "warning" : "info";
        enqueue(ws, LAB_RUN_FINISHED, severity, "Lab run " + experiment + " finished: " + status, "/lab/runs/" + runId,
                "streamcore:" + LAB_RUN_FINISHED + ":" + runId,
                Map.of("runId", runId, "experiment", experiment, "status", status));
    }

    public void replayApprovalNeeded(UUID ws, UUID replayId, UUID targetCluster, String sourceTopic,
            String targetTopic, long records) {
        String cluster = repository.clusterName(ws, targetCluster);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("replayId", replayId);
        data.put("sourceTopic", sourceTopic);
        data.put("targetClusterId", targetCluster);
        data.put("targetClusterName", cluster);
        data.put("targetTopic", targetTopic);
        data.put("plannedRecords", records);
        enqueue(ws, REPLAY_APPROVAL_NEEDED, "warning",
                "A replay into " + targetTopic + " on cluster " + cluster + " needs a second approver",
                "/replays/" + replayId, "streamcore:" + REPLAY_APPROVAL_NEEDED + ":" + replayId, data);
    }

    public void offsetResetApprovalNeeded(UUID ws, UUID resetId, UUID clusterId, String group, String topic) {
        String cluster = repository.clusterName(ws, clusterId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("offsetResetId", resetId);
        data.put("group", group);
        data.put("topic", topic);
        data.put("clusterId", clusterId);
        data.put("clusterName", cluster);
        enqueue(ws, OFFSET_RESET_APPROVAL_NEEDED, "warning",
                "An offset reset of group " + group + " on cluster " + cluster + " needs a second approver",
                "/offset-resets/" + resetId, "streamcore:" + OFFSET_RESET_APPROVAL_NEEDED + ":" + resetId, data);
    }

    private void enqueue(UUID ws, String event, String severity, String summary, String path, String dedupKey,
            Map<String, Object> data) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Webhook events must be enqueued inside the caller's transaction");
        }
        repository.enqueue(ws, event, payload(ws, event, severity, summary, path, dedupKey, data), now());
    }

    /** The stored form of an event; {@code path} is relative to the workspace's console root. */
    String payload(UUID ws, String event, String severity, String summary, String path, String dedupKey,
            Map<String, Object> data) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("event", event);
        p.put("workspaceId", ws);
        p.put("occurredAt", now().toString());
        p.put("severity", severity);
        p.put("summary", summary);
        p.put("url", "/w/" + repository.slug(ws) + path);
        p.put("dedupKey", dedupKey);
        p.put("data", data);
        return json.writeValueAsString(p);
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
