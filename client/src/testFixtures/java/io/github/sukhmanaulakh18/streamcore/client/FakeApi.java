package io.github.sukhmanaulakh18.streamcore.client;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A loopback stand-in for the control plane. It serves JSON recorded from a real control plane (resources under
 * {@code fake/}) and keeps every request it got.
 */
public final class FakeApi implements AutoCloseable {

    public static final String TOKEN = "sct_" + "t".repeat(43);
    public static final String WS = "local";
    public static final String CLUSTER = "11111111-1111-4111-8111-111111111111";
    public static final String REPORT = "22222222-2222-4222-8222-222222222222";
    public static final String REPLAY = "33333333-3333-4333-8333-333333333333";

    public record Request(String method, String path, String query, Map<String, String> headers, String body) {}

    private record Canned(int status, String body) {}

    private final HttpServer server;
    private final Map<String, List<Canned>> routes = new HashMap<>();
    public final List<Request> requests = new CopyOnWriteArrayList<>();

    public FakeApi() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            Map<String, String> headers = new HashMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(java.util.Locale.ROOT), v.get(0)));
            String path = exchange.getRequestURI().getRawPath();
            requests.add(new Request(exchange.getRequestMethod(), path, exchange.getRequestURI().getRawQuery(), headers,
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Canned canned = next(exchange.getRequestMethod() + " " + path);
            byte[] bytes = canned.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type",
                    canned.status() < 300 ? "application/json" : "application/problem+json");
            exchange.sendResponseHeaders(canned.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        String base = "/api/v1/workspaces/" + WS;
        String cluster = base + "/clusters/" + CLUSTER;
        on("GET", "/api/v1/workspaces", 200, recorded("workspaces"));
        on("GET", base + "/clusters", 200, recorded("clusters"));
        on("GET", cluster + "/topics", 200, recorded("topics"));
        on("GET", cluster + "/topics/orders", 200, recorded("topic"));
        on("POST", cluster + "/topics", 201, """
                {"name":"copies","partitionCount":3,"replicationFactor":1,"internal":false,"messageCount":0,"dlq":"no"}""");
        on("GET", cluster + "/consumer-groups", 200, recorded("groups"));
        on("GET", cluster + "/consumer-groups/billing", 200, recorded("group"));
        on("POST", cluster + "/diagnostics", 202, recorded("report-started"));
        on("GET", cluster + "/diagnostics", 200, recorded("reports"));
        on("GET", cluster + "/diagnostics/" + REPORT, 200, recorded("report"));
        on("POST", base + "/replays", 201, recorded("replay"));
        on("GET", base + "/replays/" + REPLAY, 200, recorded("replay"));
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Replaces the answers for a route. With several calls to {@link #then} they are served in order, the last repeating. */
    public FakeApi on(String method, String path, int status, String body) {
        synchronized (routes) {
            routes.put(method + " " + path, new ArrayList<>(List.of(new Canned(status, body))));
        }
        return this;
    }

    public FakeApi then(String method, String path, int status, String body) {
        synchronized (routes) {
            routes.get(method + " " + path).add(new Canned(status, body));
        }
        return this;
    }

    private Canned next(String route) {
        synchronized (routes) {
            List<Canned> queue = routes.get(route);
            if (queue == null) {
                return new Canned(404, problem(404, "not-found", "Not found", "No such resource."));
            }
            return queue.size() > 1 ? queue.remove(0) : queue.get(0);
        }
    }

    public static String problem(int status, String code, String title, String detail) {
        return "{\"type\":\"https://streamcore.dev/problems/" + code + "\",\"title\":\"" + title + "\",\"status\":"
                + status + ",\"detail\":\"" + detail + "\",\"instance\":\"/x\"}";
    }

    public static String recorded(String name) {
        try (InputStream in = FakeApi.class.getResourceAsStream("/fake/" + name + ".json")) {
            if (in == null) {
                throw new IllegalStateException("No recorded response " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
