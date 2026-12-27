package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A local stand-in for the Messages API: scripted responses, recorded requests. No test calls the real API. */
public final class FakeMessagesApi implements AutoCloseable {

    public static final String KEY = "sk-ant-test-DO-NOT-LEAK-5b1e";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record Request(String path, Map<String, List<String>> headers, JsonNode body) {
        public String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> String.join(",", e.getValue())).findFirst().orElse(null);
        }
    }

    private record Scripted(int status, String body) {}

    private final HttpServer server;
    private final ConcurrentLinkedDeque<Scripted> script = new ConcurrentLinkedDeque<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile Scripted fallback = new Scripted(500, "{}");

    public FakeMessagesApi() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            requests.add(new Request(exchange.getRequestURI().getPath(), Map.copyOf(exchange.getRequestHeaders()),
                    JSON.readTree(new String(in, StandardCharsets.UTF_8))));
            Scripted next = script.poll();
            Scripted reply = next == null ? fallback : next;
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<Request> requests() {
        return requests;
    }

    public void reset() {
        script.clear();
        requests.clear();
        fallback = new Scripted(500, "{}");
    }

    public void reply(int status, String body) {
        script.add(new Scripted(status, body));
    }

    public void reply(String body) {
        reply(200, body);
    }

    /** Answers every request that has no scripted reply. */
    public void always(String body) {
        fallback = new Scripted(200, body);
    }

    public static String message(String stopReason, Object... content) {
        return message("claude-opus-5-6", Map.of("input_tokens", 100, "output_tokens", 20), stopReason, content);
    }

    public static String message(String model, Map<String, Object> usage, String stopReason, Object... content) {
        return JSON.writeValueAsString(Map.of("id", "msg_test", "type", "message", "role", "assistant",
                "model", model, "content", List.of(content), "stop_reason", stopReason, "usage", usage));
    }

    public static Object thinking() {
        return Map.of("type", "thinking", "thinking", "", "signature", "sig-abc");
    }

    public static Object toolUse(String id, String name, Map<String, Object> input) {
        return Map.of("type", "tool_use", "id", id, "name", name, "input", input);
    }

    public static Object text(String text) {
        return Map.of("type", "text", "text", text);
    }

    public static String answer(Object diagnosis) {
        return message("end_turn", thinking(), text(JSON.writeValueAsString(diagnosis)));
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
