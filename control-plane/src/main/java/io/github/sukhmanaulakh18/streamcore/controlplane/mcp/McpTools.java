package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.Cluster;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterService;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticReport;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticsService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConsumerGroupService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicService;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tools themselves (ADR-0028), shared by both protocol adapters. Each tool calls the service behind the matching
 * REST operation with the token's workspace and role. Results are built field by field, so no record content,
 * credential or cluster config can appear, and text from the cluster is only ever a JSON string value. Every call is
 * audited and counted.
 */
@Component
class McpTools {

    private static final Logger log = LoggerFactory.getLogger(McpTools.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final ClusterService clusters;
    private final TopicService topics;
    private final ConsumerGroupService groups;
    private final DiagnosticsService diagnostics;
    private final WorkspaceRepository workspaces;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final StreamcoreMetrics metrics;
    private final McpRateLimiter limiter;
    private final JsonMapper mapper;

    McpTools(ClusterService clusters, TopicService topics, ConsumerGroupService groups,
            DiagnosticsService diagnostics, WorkspaceRepository workspaces, WorkspaceTx tx, AuditLog audit,
            StreamcoreMetrics metrics, McpRateLimiter limiter, JsonMapper mapper) {
        this.clusters = clusters;
        this.topics = topics;
        this.groups = groups;
        this.diagnostics = diagnostics;
        this.workspaces = workspaces;
        this.tx = tx;
        this.audit = audit;
        this.metrics = metrics;
        this.limiter = limiter;
        this.mapper = mapper;
    }

    /** Thrown for an unknown tool or bad arguments; the message is safe to show and is a JSON-RPC error. */
    static final class InvalidCall extends RuntimeException {
        InvalidCall(String message) {
            super(message, null, false, false);
        }
    }

    /** The outcome of a call that reached a tool: {@code content} on success, else {@code failure}. */
    record Answer(Map<String, Object> content, String text, String failure) {}

    /**
     * Counts one JSON-RPC request against the token's limit. Returns 0 if it may run, else the seconds to wait.
     * Both protocol adapters call this before anything else.
     */
    long admit(String method, Object params) {
        long wait = limiter.acquire(token().id());
        if (wait > 0 && "tools/call".equals(method)) {
            Object name = params instanceof Map<?, ?> m ? m.get("name") : null;
            metrics.mcpToolCall(McpTool.named(name).orElse(null), McpTool.Outcome.DENIED);
        }
        return wait;
    }

    /** {@code params} is that of a {@code tools/call} request, as parsed from JSON. */
    Answer call(Object params) {
        Caller.Token token = token();
        Map<?, ?> request = params instanceof Map<?, ?> m ? m : Map.of();
        McpTool tool = McpTool.named(request.get("name")).orElse(null);
        if (tool == null) {
            record(token, null, Map.of(), McpTool.Outcome.INVALID);
            throw new InvalidCall("Unknown tool");
        }
        Map<String, String> arguments;
        try {
            arguments = arguments(tool, request.get("arguments"));
        } catch (InvalidCall e) {
            record(token, tool, Map.of(), McpTool.Outcome.INVALID);
            throw e;
        }
        if (!token.role().atLeast(tool.minRole())) {
            record(token, tool, arguments, McpTool.Outcome.DENIED);
            return new Answer(null, null, "Your role (" + token.role().value() + ") is below the required "
                    + tool.minRole().value() + ".");
        }
        Map<String, Object> result;
        try {
            result = run(tool, token, arguments);
        } catch (ApiException e) {
            if (HttpStatus.BAD_REQUEST.isSameCodeAs(e.status())) {
                // The only validation left to the services is that of the cursor.
                record(token, tool, arguments, McpTool.Outcome.INVALID);
                throw new InvalidCall("Invalid arguments: cursor is not valid");
            }
            record(token, tool, arguments, HttpStatus.FORBIDDEN.isSameCodeAs(e.status())
                    ? McpTool.Outcome.DENIED : McpTool.Outcome.ERROR);
            return new Answer(null, null, e.getMessage());
        } catch (KafkaException e) {
            // Kafka messages can name hosts: only a fixed text goes to the assistant.
            log.warn("MCP tool {} failed: {}", tool.toolName(), e.getClass().getSimpleName());
            record(token, tool, arguments, McpTool.Outcome.ERROR);
            return new Answer(null, null, "Kafka request failed.");
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed: {}", tool.toolName(), e.getClass().getName());
            record(token, tool, arguments, McpTool.Outcome.ERROR);
            return new Answer(null, null, "Internal error.");
        }
        record(token, tool, arguments, McpTool.Outcome.OK);
        return new Answer(result, mapper.writeValueAsString(result), null);
    }

    private static Caller.Token token() {
        // SecurityConfig lets only access tokens reach /mcp.
        if (CallerAuthentication.current().orElse(null) instanceof Caller.Token token) {
            return token;
        }
        throw new IllegalStateException("No access token on an MCP request");
    }

    private static Map<String, String> arguments(McpTool tool, Object raw) {
        if (raw != null && !(raw instanceof Map<?, ?>)) {
            throw new InvalidCall("Invalid arguments: arguments must be an object");
        }
        Map<?, ?> given = raw == null ? Map.of() : (Map<?, ?>) raw;
        Map<String, String> out = new LinkedHashMap<>();
        for (McpTool.Arg a : tool.args()) {
            if (!given.containsKey(a.name())) {
                if (a.required()) {
                    throw new InvalidCall("Invalid arguments: " + a.name() + " is required");
                }
                continue;
            }
            if (!(given.get(a.name()) instanceof String value) || value.isEmpty() || value.length() > a.maxLength()
                    || value.indexOf('\0') >= 0) {
                throw new InvalidCall("Invalid arguments: " + a.name() + " must be a string of 1 to "
                        + a.maxLength() + " characters");
            }
            out.put(a.name(), value);
        }
        if (out.size() != given.size()) {
            throw new InvalidCall("Invalid arguments: unknown argument");
        }
        return out;
    }

    private Map<String, Object> run(McpTool tool, Caller.Token token, Map<String, String> args) {
        UUID ws = token.workspaceId();
        String cluster = args.get("cluster");
        String cursor = args.get("cursor");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "cluster");
        switch (tool) {
            case LIST_CLUSTERS -> {
                Paging.Page<Cluster> page = clusters.list(ws, null, cursor);
                out.put("clusters", page.items().stream().map(McpTools::cluster).toList());
                out.put("nextCursor", page.nextCursor());
            }
            case LIST_TOPICS -> {
                // The lookup refuses an id that is not this workspace's cluster before anything else uses it.
                var page = topics.list(ws, clusters.get(ws, cluster).id().toString(), null, cursor, null, null);
                out.put("topics", page.items());
                out.put("nextCursor", page.nextCursor());
            }
            case DESCRIBE_TOPIC -> {
                TopicDetail t = topics.get(ws, clusters.get(ws, cluster).id().toString(), args.get("topic"));
                // Not the TopicDetail itself: it holds the topic configs.
                Map<String, Object> topic = new LinkedHashMap<>();
                topic.put("name", t.name());
                topic.put("internal", t.internal());
                topic.put("dlq", t.dlq());
                topic.put("partitions", t.partitions());
                out.put("topic", topic);
            }
            case LIST_CONSUMER_GROUPS -> {
                var page = groups.list(ws, cluster, null, cursor);
                out.put("groups", page.items());
                out.put("nextCursor", page.nextCursor());
            }
            case DESCRIBE_CONSUMER_GROUP -> out.put("group", groups.get(ws, cluster, args.get("group")));
            case GET_LATEST_DIAGNOSIS -> {
                var latest = diagnostics.list(ws, cluster, 1, null).items();
                out.put("report", latest.isEmpty() ? null
                        : report(diagnostics.get(ws, cluster, latest.get(0).id().toString())));
            }
            case RUN_DIAGNOSIS -> {
                String slug = workspaces.findById(ws).orElseThrow(() -> ApiException.notFound("Workspace")).slug();
                var started = diagnostics.start(new WorkspaceContext(ws, slug, token.role(), token), cluster);
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("id", started.id());
                report.put("status", started.status());
                report.put("startedAt", started.startedAt());
                out.put("report", report);
            }
        }
        return mapper.convertValue(out, MAP);
    }

    /** Not the Cluster itself: it holds the bootstrap addresses and the credential summary. */
    private static Map<String, Object> cluster(Cluster c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", c.id());
        out.put("name", c.name());
        out.put("securityProtocol", c.securityProtocol());
        out.put("isSandbox", c.isSandbox());
        return out;
    }

    /** Without the snapshot and without who started it. */
    private static Map<String, Object> report(DiagnosticReport r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.id());
        out.put("status", r.status());
        out.put("startedAt", r.startedAt());
        out.put("finishedAt", r.finishedAt());
        out.put("findings", r.findings());
        DiagnosticReport.ModelSection model = r.model();
        if (model != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("used", model.used());
            m.put("reason", model.reason());
            // Model-generated and unverified.
            m.put("summary", model.summary());
            m.put("hypotheses", model.hypotheses());
            m.put("runbook", model.runbook());
            // Read-only: no tool plans it.
            m.put("proposal", model.proposal());
            out.put("model", m);
        }
        out.put("error", r.error());
        return out;
    }

    /** {@code tool} is null for a name that is not a tool; the name itself is the client's text and is not stored. */
    private void record(Caller.Token token, McpTool tool, Map<String, String> arguments, McpTool.Outcome outcome) {
        metrics.mcpToolCall(tool, outcome);
        String name = tool == null ? "unknown" : tool.toolName();
        Map<String, String> ids = new LinkedHashMap<>(arguments);
        ids.remove("cursor");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("tool", name);
        details.put("arguments", ids);
        details.put("tokenId", token.id().toString());
        details.put("outcome", outcome.name().toLowerCase(Locale.ROOT));
        tx.inWorkspace(token.workspaceId(), () -> {
            audit.append(token.workspaceId(), "mcp.tool_called", name, details);
            return null;
        });
    }
}
