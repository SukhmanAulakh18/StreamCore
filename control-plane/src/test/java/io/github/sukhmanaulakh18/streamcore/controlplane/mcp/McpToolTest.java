package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ClusterController;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.DiagnosticsController;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.InspectController;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Each tool needs exactly the role of the REST operation it mirrors. */
class McpToolTest {

    private record Rest(Class<?> controller, String method) {}

    @Test
    void everyToolHasTheMinimumRoleOfItsRestOperation() {
        Map<McpTool, Rest> mirrored = Map.of(
                McpTool.LIST_CLUSTERS, new Rest(ClusterController.class, "list"),
                McpTool.LIST_TOPICS, new Rest(InspectController.class, "listTopics"),
                McpTool.DESCRIBE_TOPIC, new Rest(InspectController.class, "getTopic"),
                McpTool.LIST_CONSUMER_GROUPS, new Rest(InspectController.class, "listGroups"),
                McpTool.DESCRIBE_CONSUMER_GROUP, new Rest(InspectController.class, "getGroup"),
                McpTool.GET_LATEST_DIAGNOSIS, new Rest(DiagnosticsController.class, "get"),
                McpTool.RUN_DIAGNOSIS, new Rest(DiagnosticsController.class, "start"));
        assertThat(mirrored).hasSize(McpTool.values().length);
        mirrored.forEach((tool, rest) -> {
            Method handler = Arrays.stream(rest.controller().getDeclaredMethods())
                    .filter(m -> m.getName().equals(rest.method()))
                    .collect(Collectors.toList()).get(0);
            assertThat(tool.minRole()).as(tool.toolName()).isEqualTo(handler.getAnnotation(MinRole.class).value());
        });
    }
}
