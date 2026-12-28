package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The tools of {@code POST /mcp} (ADR-0028). {@code minRole} is that of the matching REST operation; a test compares
 * them. Every argument is a string.
 */
public enum McpTool {
    LIST_CLUSTERS("list_clusters", Role.VIEWER, "List the registered Kafka clusters of the token's workspace.",
            Arg.cursor()),
    LIST_TOPICS("list_topics", Role.VIEWER, "List the topics of a cluster.", Arg.cluster(), Arg.cursor()),
    DESCRIBE_TOPIC("describe_topic", Role.VIEWER, "Describe one topic: partitions, leaders, replicas and offsets.",
            Arg.cluster(), new Arg("topic", "Topic name.", 249, true)),
    LIST_CONSUMER_GROUPS("list_consumer_groups", Role.VIEWER, "List the consumer groups of a cluster with their lag.",
            Arg.cluster(), Arg.cursor()),
    DESCRIBE_CONSUMER_GROUP("describe_consumer_group", Role.VIEWER,
            "Describe one consumer group: members, assignments and lag per partition.",
            Arg.cluster(), new Arg("group", "Consumer group id.", 255, true)),
    GET_LATEST_DIAGNOSIS("get_latest_diagnosis", Role.VIEWER, "Read the newest diagnostic report of a cluster.",
            Arg.cluster()),
    RUN_DIAGNOSIS("run_diagnosis", Role.OPERATOR,
            "Start a diagnostic report of a cluster. It runs in the background; read it with get_latest_diagnosis.",
            Arg.cluster());

    /** How a tool call ended; a fixed set, used as a metric tag and in the audit log. */
    public enum Outcome { OK, DENIED, ERROR, INVALID }

    record Arg(String name, String description, int maxLength, boolean required) {
        static Arg cluster() {
            return new Arg("cluster", "Cluster id, from list_clusters.", 36, true);
        }

        static Arg cursor() {
            return new Arg("cursor", "nextCursor of the previous page.", 512, false);
        }
    }

    private final String toolName;
    private final Role minRole;
    private final String description;
    private final List<Arg> args;

    McpTool(String toolName, Role minRole, String description, Arg... args) {
        this.toolName = toolName;
        this.minRole = minRole;
        this.description = description;
        this.args = List.of(args);
    }

    public String toolName() {
        return toolName;
    }

    Role minRole() {
        return minRole;
    }

    /** {@code run_diagnosis} stores a report in StreamCore; no tool changes a cluster. */
    boolean readOnly() {
        return this != RUN_DIAGNOSIS;
    }

    String description() {
        return description;
    }

    List<Arg> args() {
        return args;
    }

    static Optional<McpTool> named(Object name) {
        for (McpTool tool : values()) {
            if (tool.toolName.equals(name)) {
                return Optional.of(tool);
            }
        }
        return Optional.empty();
    }

    Map<String, Object> inputSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Arg a : args) {
            properties.put(a.name(), Map.of(
                    "type", "string", "minLength", 1, "maxLength", a.maxLength(), "description", a.description()));
            if (a.required()) {
                required.add(a.name());
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }
}
