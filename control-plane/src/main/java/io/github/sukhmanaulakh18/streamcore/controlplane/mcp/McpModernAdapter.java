package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCNotification;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpFeature;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import jakarta.servlet.http.HttpServlet;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

/** MCP 2026-07-28 (no handshake) over the shared {@link McpTools}. */
final class McpModernAdapter {

    private McpModernAdapter() {}

    static HttpServlet servlet(McpTools tools, String version) {
        McpServer server = McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("streamcore", version).build())
                .instructions(McpController.INSTRUCTIONS)
                .feature(feature(tools))
                .build();
        return HttpServletMcpTransport.builder(limited(server, tools))
                .maxRequestSize(McpController.MAX_REQUEST_BYTES)
                .errorStatus(McpController.RATE_LIMITED, 429)
                .build();
    }

    /** Handlers run on the request thread (the transport blocks on it), so the security context is the caller's. */
    private static McpFeature feature(McpTools tools) {
        return new McpFeature() {
            @Override
            public Set<String> methods() {
                return Set.of(McpSchema.METHOD_TOOLS_LIST, McpSchema.METHOD_TOOLS_CALL);
            }

            @Override
            public void capabilities(McpSchema.ServerCapabilities.Builder builder) {
                builder.tools(false);
            }

            @Override
            public Mono<McpAsyncResponse<McpSchema.Result>> handle(McpRequestContext context, Object params) {
                return Mono.fromSupplier(() -> McpAsyncResponse.result(
                        McpSchema.METHOD_TOOLS_LIST.equals(context.method()) ? list() : call(tools, params)));
            }
        };
    }

    private static McpSchema.Result list() {
        return McpSchema.ListToolsResult.builder(Arrays.stream(McpTool.values())
                        .map(t -> McpSchema.Tool.builder(t.toolName(), t.inputSchema())
                                .description(t.description())
                                .annotations(McpSchema.ToolAnnotations.builder()
                                        .readOnlyHint(t.readOnly())
                                        .destructiveHint(false)
                                        .build())
                                .build())
                        .toList())
                .ttlMs(0L)
                .cacheScope(McpSchema.CacheScope.PRIVATE)
                .build();
    }

    private static McpSchema.Result call(McpTools tools, Object params) {
        McpTools.Answer answer;
        try {
            answer = tools.call(params);
        } catch (McpTools.InvalidCall e) {
            throw McpException.invalidParams(e.getMessage());
        }
        boolean failed = answer.failure() != null;
        McpSchema.CallToolResult.Builder result = McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(failed ? answer.failure() : answer.text()).build())
                .isError(failed);
        if (!failed) {
            result.structuredContent(answer.content());
        }
        return result.build();
    }

    private static McpRequestManager limited(McpRequestManager next, McpTools tools) {
        return new McpRequestManager() {
            @Override
            public Mono<McpTransportResponse> handle(McpTransportContext context, JSONRPCRequest request) {
                return handleBlocking(context, request);
            }

            @Override
            public Mono<McpTransportResponse> handleBlocking(McpTransportContext context, JSONRPCRequest request) {
                long wait = tools.admit(request.method(), request.params());
                if (wait == 0) {
                    return next.handleBlocking(context, request);
                }
                return Mono.just(McpTransportResponse.error(JSONRPCResponse.error(request.id(),
                        new JSONRPCResponse.JSONRPCError(McpController.RATE_LIMITED, McpController.RATE_MESSAGE,
                                Map.of("retryAfterSeconds", wait)))));
            }

            @Override
            public Mono<Void> handleNotification(McpTransportContext context, JSONRPCNotification notification) {
                return next.handleNotification(context, notification);
            }
        };
    }
}
