package io.github.sukhmanaulakh18.streamcore.lab;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** A minimal client of the Toxiproxy HTTP API: one proxy and its toxics. */
final class ToxiproxyClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final URI api;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    ToxiproxyClient(URI api) {
        this.api = api;
    }

    String version() {
        return send("GET", "/version", null).strip();
    }

    void createProxy(String name, String listen, String upstream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("listen", listen);
        body.put("upstream", upstream);
        body.put("enabled", true);
        send("POST", "/proxies", body);
    }

    /** Adds a toxic on the response direction of the proxy. */
    void addToxic(String proxy, String name, String type, Map<String, Object> attributes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", type);
        body.put("stream", "downstream");
        body.put("toxicity", 1.0);
        body.put("attributes", attributes);
        send("POST", "/proxies/" + proxy + "/toxics", body);
    }

    void removeToxic(String proxy, String name) {
        send("DELETE", "/proxies/" + proxy + "/toxics/" + name, null);
    }

    java.util.List<String> proxyNames() {
        var node = JSON.readTree(send("GET", "/proxies", null));
        java.util.List<String> names = new java.util.ArrayList<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    void deleteProxy(String name) {
        send("DELETE", "/proxies/" + name, null);
    }

    private String send(String method, String path, Object body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(api.toString().replaceAll("/+$", "") + path))
                .timeout(Duration.ofSeconds(10));
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                throw new LabException("Toxiproxy " + method + " " + path + " answered " + r.statusCode() + ": "
                        + r.body());
            }
            return r.body();
        } catch (IOException e) {
            throw new LabException("Cannot reach Toxiproxy at " + api + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LabException("Interrupted while calling Toxiproxy", e);
        }
    }
}
