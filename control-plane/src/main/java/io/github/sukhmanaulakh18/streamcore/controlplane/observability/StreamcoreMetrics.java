package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticReport;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import io.github.sukhmanaulakh18.streamcore.controlplane.mcp.McpTool;
import io.github.sukhmanaulakh18.streamcore.controlplane.offsetreset.OffsetResetDtos;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayDtos;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The domain metrics (ADR-0024). Every tag value comes from a fixed set in this class: never a topic name, group id,
 * cluster name, email, workspace id or other free text. A value outside its set is dropped, not recorded. Counters are
 * registered at zero at startup, so an alert can see the first increase.
 */
@Component
public class StreamcoreMetrics {

    public static final String REPLAY_JOBS = "streamcore.replay.jobs";
    public static final String OFFSET_RESETS = "streamcore.offset.resets";
    public static final String LAB_RUNS = "streamcore.lab.runs";
    public static final String DIAGNOSTICS_REPORTS = "streamcore.diagnostics.reports";
    public static final String REPORTS_DELETED = "streamcore.diagnostics.reports.deleted";
    public static final String MODEL_CALLS = "streamcore.diagnostics.model.calls";
    public static final String MODEL_RUNS = "streamcore.diagnostics.model.runs";
    public static final String MODEL_COST = "streamcore.diagnostics.model.cost.usd";
    public static final String KAFKA_ADMIN = "streamcore.kafka.admin";
    public static final String AUDIT_VERIFY = "streamcore.audit.verify";
    public static final String MCP_TOOL_CALLS = "streamcore.mcp.tool.calls";
    public static final String WEBHOOK_DELIVERIES = "streamcore.webhook.deliveries";
    public static final String WEBHOOK_PENDING = "streamcore.webhook.pending";

    private static final List<String> LAB_RESULTS = List.of("passed", "failed", "error");
    private static final List<String> REPORT_STATUSES = List.of(DiagnosticReport.DONE, DiagnosticReport.FAILED);

    /** The Kafka operations that are timed. */
    public enum Operation {
        OPEN, DESCRIBE_CLUSTER, LIST_TOPICS, DESCRIBE_TOPICS, TOPIC_CONFIGS, LIST_GROUPS, DESCRIBE_GROUPS,
        COMMITTED_OFFSETS, END_OFFSETS, OFFSETS_FOR_TIME, SCAN,
        ALTER_GROUP_OFFSETS
    }

    /** How a Kafka operation ended. */
    public enum Outcome { SUCCESS, TIMEOUT, AUTHENTICATION, AUTHORIZATION, NOT_FOUND, ERROR }

    private final MeterRegistry registry;

    public StreamcoreMetrics(MeterRegistry registry) {
        this.registry = registry;
        ReplayDtos.Status.ALL.forEach(v -> counter(REPLAY_JOBS, "state", v));
        OffsetResetDtos.Status.ALL.forEach(v -> counter(OFFSET_RESETS, "state", v));
        LAB_RESULTS.forEach(v -> counter(LAB_RUNS, "result", v));
        REPORT_STATUSES.forEach(v -> counter(DIAGNOSTICS_REPORTS, "status", v));
        for (ModelResult.Status s : ModelResult.Status.values()) {
            counter(MODEL_CALLS, "status", s.name());
        }
        for (ModelResult.Outcome o : ModelResult.Outcome.values()) {
            counter(MODEL_RUNS, "outcome", tag(o));
        }
        registry.counter(MODEL_COST);
        counter(AUDIT_VERIFY, "result", "ok");
        counter(AUDIT_VERIFY, "result", "broken");
        for (McpTool.Outcome o : McpTool.Outcome.values()) {
            for (McpTool tool : McpTool.values()) {
                mcpCounter(tool, o);
            }
            mcpCounter(null, o);
        }
        List.of("delivered", "retry", "failed").forEach(v -> counter(WEBHOOK_DELIVERIES, "outcome", v));
    }

    /** One delivery attempt ended: {@code delivered}, {@code retry} or {@code failed} (given up). */
    public void webhookDelivery(String outcome) {
        counter(WEBHOOK_DELIVERIES, "outcome", outcome).increment();
    }

    /** Deliveries waiting in the outbox, as the worker last counted them. */
    public void webhookPending(AtomicLong pending) {
        registry.gauge(WEBHOOK_PENDING, pending);
    }

    /** A replay job entered {@code state}. Counted when the surrounding transaction commits. */
    public void replayJob(String state) {
        count(ReplayDtos.Status.ALL, REPLAY_JOBS, "state", state, 1);
    }

    /** An offset reset request entered {@code state}. Counted when the surrounding transaction commits. */
    public void offsetReset(String state) {
        count(OffsetResetDtos.Status.ALL, OFFSET_RESETS, "state", state, 1);
    }

    /** A lab run ended. Cancelled runs have no result and are not counted. */
    public void labRun(String result) {
        count(LAB_RESULTS, LAB_RUNS, "result", result, 1);
    }

    public void diagnosticReports(String status, int amount) {
        count(REPORT_STATUSES, DIAGNOSTICS_REPORTS, "status", status, amount);
    }

    /** Reports removed by retention. */
    public void diagnosticReportsDeleted(int amount) {
        registry.counter(REPORTS_DELETED).increment(amount);
    }

    public void modelCall(ModelResult.Status status) {
        counter(MODEL_CALLS, "status", status.name()).increment();
    }

    /** A model run ended or was skipped for its budget. Both arguments may be null: no model, or no known price. */
    public void modelRun(ModelResult.Outcome outcome, BigDecimal estimatedCostUsd) {
        if (outcome != null) {
            counter(MODEL_RUNS, "outcome", tag(outcome)).increment();
        }
        if (estimatedCostUsd != null) {
            registry.counter(MODEL_COST).increment(estimatedCostUsd.doubleValue());
        }
    }

    private static String tag(ModelResult.Outcome outcome) {
        return outcome.name().toLowerCase(Locale.ROOT);
    }

    public void auditVerified(boolean ok) {
        counter(AUDIT_VERIFY, "result", ok ? "ok" : "broken").increment();
    }

    /** An MCP tool call ended. {@code tool} is null for a name that is not a tool. */
    public void mcpToolCall(McpTool tool, McpTool.Outcome outcome) {
        mcpCounter(tool, outcome).increment();
    }

    private Counter mcpCounter(McpTool tool, McpTool.Outcome outcome) {
        return registry.counter(MCP_TOOL_CALLS, "tool", tool == null ? "unknown" : tool.toolName(),
                "outcome", outcome.name().toLowerCase(Locale.ROOT));
    }

    public void kafkaAdmin(Operation operation, Outcome outcome, long nanos) {
        Timer.builder(KAFKA_ADMIN)
                .tag("operation", operation.name().toLowerCase(Locale.ROOT))
                .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    private Counter counter(String name, String tag, String value) {
        return registry.counter(name, tag, value);
    }

    private void count(List<String> allowed, String name, String tag, String value, int amount) {
        if (amount <= 0 || !allowed.contains(value)) {
            return;
        }
        Counter counter = counter(name, tag, value);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    counter.increment(amount);
                }
            });
        } else {
            counter.increment(amount);
        }
    }
}
