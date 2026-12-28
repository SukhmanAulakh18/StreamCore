package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import jakarta.servlet.http.HttpServlet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * The older Streamable HTTP revisions (2025-03-26 to 2025-11-25, which start with {@code initialize}), stateless, over
 * the shared {@link McpTools}. The SDK's stateless server answers {@code initialize} and {@code ping}. {@code
 * tools/list} and {@code tools/call} are answered here, so that unknown tools and bad arguments are audited and
 * counted exactly as on the modern path.
 */
final class McpLegacyAdapter {

    private static final Logger log = LoggerFactory.getLogger(McpLegacyAdapter.class);

    private McpLegacyAdapter() {}

    /** The servlet and the protocol versions it serves. */
    record Endpoint(HttpServlet servlet, List<String> versions) {}

    static Endpoint endpoint(McpTools tools, String version) {
        HttpServletStatelessServerTransport http = HttpServletStatelessServerTransport.builder()
                // Unlike the modern transport, this one checks no Origin unless told to.
                .httpHeaderValidator(DefaultServerTransportSecurityValidator.builder().build())
                .maxRequestSize(McpController.MAX_REQUEST_BYTES)
                .build();
        AtomicReference<McpStatelessServerHandler> sdk = new AtomicReference<>();
        McpServer.sync(capture(http, sdk))
                .serverInfo("streamcore", version)
                .instructions(McpController.INSTRUCTIONS)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                // No tool is registered with the SDK, so it never has a schema to check. Without this it would look
                // for the schema library that the build leaves out.
                .jsonSchemaValidator(noSchemas())
                .build();
        http.setMcpHandler(handler(tools, sdk.get()));
        return new Endpoint(http, http.protocolVersions());
    }

    private static JsonSchemaValidator noSchemas() {
        return (schema, content) -> JsonSchemaValidator.ValidationResponse.asInvalid("No schema validation");
    }

    /** A transport that only hands us the SDK server's handler, so that ours can delegate to it. */
    private static McpStatelessServerTransport capture(
            McpStatelessServerTransport http, AtomicReference<McpStatelessServerHandler> into) {
        return new McpStatelessServerTransport() {
            @Override
            public void setMcpHandler(McpStatelessServerHandler handler) {
                into.set(handler);
            }

            @Override
            public Mono<Void> closeGracefully() {
                return http.closeGracefully();
            }

            @Override
            public List<String> protocolVersions() {
                return http.protocolVersions();
            }
        };
    }

    private static McpStatelessServerHandler handler(McpTools tools, McpStatelessServerHandler sdk) {
        return new McpStatelessServerHandler() {
            @Override
            public Mono<McpSchema.JSONRPCResponse> handleRequest(McpTransportContext context,
                    McpSchema.JSONRPCRequest request) {
                // fromSupplier runs on the request thread, which holds the caller's security context.
                return Mono.defer(() -> {
                    long wait = tools.admit(request.method(), request.params());
                    if (wait > 0) {
                        return error(request, McpController.RATE_LIMITED, McpController.RATE_MESSAGE,
                                Map.of("retryAfterSeconds", wait));
                    }
                    return switch (request.method()) {
                        case McpSchema.METHOD_TOOLS_LIST -> result(request, list());
                        case McpSchema.METHOD_TOOLS_CALL -> call(tools, request);
                        default -> sdk.handleRequest(context, request);
                    };
                }).onErrorResume(e -> {
                    // The transport would put the exception message in its answer.
                    log.warn("MCP request failed: {}", e.getClass().getName());
                    return error(request, McpSchema.ErrorCodes.INTERNAL_ERROR, "Internal error", null);
                });
            }

            @Override
            public Mono<Void> handleNotification(McpTransportContext context,
                    McpSchema.JSONRPCNotification notification) {
                // Without a session there is nothing for a notification to change.
                return Mono.empty();
            }
        };
    }

    private static McpSchema.ListToolsResult list() {
        return McpSchema.ListToolsResult.builder(Arrays.stream(McpTool.values())
                        .map(t -> McpSchema.Tool.builder(t.toolName(), t.inputSchema())
                                .description(t.description())
                                .annotations(McpSchema.ToolAnnotations.builder()
                                        .readOnlyHint(t.readOnly())
                                        .destructiveHint(false)
                                        .build())
                                .build())
                        .toList())
                .build();
    }

    private static Mono<McpSchema.JSONRPCResponse> call(McpTools tools, McpSchema.JSONRPCRequest request) {
        McpTools.Answer answer;
        try {
            answer = tools.call(request.params());
        } catch (McpTools.InvalidCall e) {
            return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null);
        }
        boolean failed = answer.failure() != null;
        McpSchema.CallToolResult.Builder built = McpSchema.CallToolResult.builder()
                .addTextContent(failed ? answer.failure() : answer.text())
                .isError(failed);
        if (!failed) {
            built.structuredContent(answer.content());
        }
        return result(request, built.build());
    }

    private static Mono<McpSchema.JSONRPCResponse> result(McpSchema.JSONRPCRequest request, Object result) {
        return Mono.just(McpSchema.JSONRPCResponse.result(request.id(), result));
    }

    private static Mono<McpSchema.JSONRPCResponse> error(McpSchema.JSONRPCRequest request, int code, String message,
            Object data) {
        return Mono.just(McpSchema.JSONRPCResponse.error(request.id(),
                new McpSchema.JSONRPCResponse.JSONRPCError(code, message, data)));
    }
}
