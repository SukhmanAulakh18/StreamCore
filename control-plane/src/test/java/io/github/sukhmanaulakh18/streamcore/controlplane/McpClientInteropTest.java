package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * The MCP Java SDK's own clients against {@code POST /mcp}: one per protocol revision the endpoint serves. They stand
 * for assistants; no third-party assistant runs here.
 */
class McpClientInteropTest extends IntegrationTestBase {

    private static final List<String> TOOLS = List.of("list_clusters", "list_topics", "describe_topic",
            "list_consumer_groups", "describe_consumer_group", "get_latest_diagnosis", "run_diagnosis");

    private String bearer;
    private String cluster;
    private String topic;

    @BeforeEach
    void viewerTokenAndATopic() {
        Response r = userIn("local", "viewer").post("/api/v1/workspaces/local/tokens",
                JSON.writeValueAsString(Map.of("name", "assistant", "role", "viewer")));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        bearer = "Bearer " + r.json().get("token").asString();
        cluster = registerKafka();
        // Sorts before other tests' topics, so it is on the first page.
        topic = "0-interop-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(topic, 1);
    }

    @Test
    void theModernClientListsAndCallsTools() {
        var transport = HttpClientMcpTransport.builder(url("/mcp"))
                .requestCustomizer((McpHttpRequestCustomizer) (request, headers, context) ->
                        Mono.fromRunnable(() -> headers.set("Authorization", bearer)))
                .build();
        // Neither the client nor its transport holds anything to close.
        var client = io.modelcontextprotocol.modern.client.McpClient.sync(transport).build();
        assertThat(client.discover().supportedVersions()).containsExactly("2026-07-28");
        assertThat(client.listTools().list().tools()).extracting(t -> t.name())
                .containsExactlyInAnyOrderElementsOf(TOOLS);

        var topics = client.tool("list_topics").arguments(Map.of("cluster", cluster)).call();
        assertThat(topics.isError()).isFalse();
        assertThat(JSON.writeValueAsString(topics.structuredContent())).contains(topic);

        var denied = client.tool("run_diagnosis").arguments(Map.of("cluster", cluster)).call();
        assertThat(denied.isError()).isTrue();
        assertThat(JSON.writeValueAsString(denied.content())).contains("below the required operator");
    }

    @Test
    void theInitializeBasedClientListsAndCallsTools() {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint("/mcp")
                .addHttpRequestCustomizer((request, method, endpoint, body, context) ->
                        request.setHeader("Authorization", bearer))
                .build();
        // No tool declares an output schema, so there is nothing to check; the build leaves the schema library out.
        JsonSchemaValidator unused = (schema, content) -> JsonSchemaValidator.ValidationResponse.asValid(null);
        try (var client = io.modelcontextprotocol.client.McpClient.sync(transport).jsonSchemaValidator(unused).build()) {
            McpSchema.InitializeResult initialized = client.initialize();
            assertThat(initialized.protocolVersion()).isEqualTo("2025-11-25");
            assertThat(initialized.serverInfo().name()).isEqualTo("streamcore");
            assertThat(initialized.capabilities().tools()).isNotNull();
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                    .containsExactlyInAnyOrderElementsOf(TOOLS);

            var topics = client.callTool(McpSchema.CallToolRequest.builder("list_topics")
                    .arguments(Map.of("cluster", cluster)).build());
            assertThat(topics.isError()).isFalse();
            assertThat(JSON.writeValueAsString(topics.structuredContent())).contains(topic);

            var denied = client.callTool(McpSchema.CallToolRequest.builder("run_diagnosis")
                    .arguments(Map.of("cluster", cluster)).build());
            assertThat(denied.isError()).isTrue();
            assertThat(JSON.writeValueAsString(denied.content())).contains("below the required operator");
        }
    }
}
