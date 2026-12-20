package io.github.sukhmanaulakh18.streamcore.labsample;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The dependency of the order processor: a tiny in-process HTTP pricing service. {@code GET /price?key=k&seq=n}
 * answers {@code {"price":12.34}}. The price and a small latency (1 to 6 ms) are deterministic functions of the
 * request, so runs are repeatable.
 */
public final class PricingService implements AutoCloseable {

    static {
        // Without TCP_NODELAY the response headers and body, written separately, hit Nagle plus delayed ACK: 40 ms per call.
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final HttpServer server;
    private final AtomicLong requests = new AtomicLong();

    private PricingService(HttpServer server) {
        this.server = server;
    }

    /** Starts on an ephemeral port of {@code bindAddress} (use 127.0.0.1, or 0.0.0.0 when a proxy in a container must reach it). */
    public static PricingService start(InetAddress bindAddress) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindAddress, 0), 128);
        PricingService s = new PricingService(server);
        server.createContext("/price", exchange -> {
            s.requests.incrementAndGet();
            String q = exchange.getRequestURI().getRawQuery();
            int h = (q == null ? 0 : q).hashCode();
            try {
                Thread.sleep(1 + Math.floorMod(h, 6));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"price\":" + (Math.floorMod(h, 10_000) / 100.0) + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return s;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public long requestCount() {
        return requests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
