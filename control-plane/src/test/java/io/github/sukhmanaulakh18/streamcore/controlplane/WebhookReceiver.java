package io.github.sukhmanaulakh18.streamcore.controlplane;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** A local webhook receiver. The path picks the behaviour; {@code receiver.test} resolves to it in the tests. */
final class WebhookReceiver implements AutoCloseable {

    record Request(String path, com.sun.net.httpserver.Headers headers, byte[] body) {
        String header(String name) {
            return headers.getFirst(name);
        }
    }

    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    WebhookReceiver() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().toString();
            requests.add(new Request(path, exchange.getRequestHeaders(), body));
            int status = 200;
            if (path.startsWith("/fail")) {
                status = 500;
            } else if (path.startsWith("/redirect")) {
                exchange.getResponseHeaders().add("Location", "/ok");
                status = 302;
            } else if (path.startsWith("/slow") || path.startsWith("/pause")) {
                try {
                    Thread.sleep(path.startsWith("/slow") ? 10_000 : 100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    String url(String path) {
        return "http://receiver.test:" + server.getAddress().getPort() + path;
    }

    List<Request> requests() {
        return requests;
    }

    void reset() {
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
