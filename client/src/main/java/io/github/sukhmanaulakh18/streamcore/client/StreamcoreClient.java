package io.github.sukhmanaulakh18.streamcore.client;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A client for the StreamCore control plane API, authenticated with a personal access token (ADR-0024). HTTPS
 * certificates and host names are always verified and there is no switch to turn that off; plain HTTP is accepted only
 * for a loopback address. Redirects are not followed, so the token is never sent anywhere but the configured server. It
 * approves a replay only where the server lets a token do so: a production replay is approved by a person in the console.
 */
public final class StreamcoreClient {

    private static final int MAX_PAGES = 1000;
    private static final int PAGE_SIZE = 200;
    private static final Pattern WHITESPACE_OR_CONTROL = Pattern.compile("[\\s\\p{Cntrl}]");

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .changeDefaultPropertyInclusion(v -> v.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();
    /** For output: nulls stay, so a script sees the same fields as in the API. */
    private static final JsonMapper OUTPUT = JsonMapper.builder().build();

    private final HttpClient http;
    private final String base;
    private final String token;
    private final Duration requestTimeout;
    private final Consumer<String> debug;

    private StreamcoreClient(Builder b) {
        this.base = baseUrl(b.url);
        this.token = token(b.token);
        this.requestTimeout = b.requestTimeout;
        this.debug = b.debug;
        this.http = HttpClient.newBuilder().connectTimeout(b.connectTimeout).followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static Builder builder(String url, String token) {
        return new Builder(url, token);
    }

    public static final class Builder {
        private final String url;
        private final String token;
        private Duration connectTimeout = Duration.ofSeconds(10);
        private Duration requestTimeout = Duration.ofSeconds(60);
        private Consumer<String> debug = line -> {};

        private Builder(String url, String token) {
            this.url = url;
            this.token = token;
        }

        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = timeout;
            return this;
        }

        public Builder requestTimeout(Duration timeout) {
            this.requestTimeout = timeout;
            return this;
        }

        /** Receives one line per request and response. The Authorization header is always shown redacted. */
        public Builder debug(Consumer<String> sink) {
            this.debug = Objects.requireNonNull(sink);
            return this;
        }

        public StreamcoreClient build() {
            return new StreamcoreClient(this);
        }
    }

    private static String baseUrl(String url) {
        URI uri;
        try {
            uri = URI.create(Objects.requireNonNull(url, "url").strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The server URL is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(scheme.equals("https") || scheme.equals("http"))) {
            throw new IllegalArgumentException("The server URL must be https://host[:port][/path], without credentials.");
        }
        if (scheme.equals("http") && !isLoopback(uri.getHost())) {
            throw new IllegalArgumentException(
                    "Plain http is only accepted for localhost; use https so that the token is not sent in clear.");
        }
        String s = uri.toString();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean isLoopback(String host) {
        if (host.equalsIgnoreCase("localhost")) {
            return true;
        }
        if (!host.startsWith("[") && !host.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) {
            return false;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    private static String token(String token) {
        String value = Objects.requireNonNull(token, "token").strip();
        // Checked here so that a bad value never reaches the HTTP library, whose error message would repeat it.
        if (value.isEmpty() || WHITESPACE_OR_CONTROL.matcher(value).find()) {
            throw new IllegalArgumentException("The access token is empty or contains spaces or line breaks.");
        }
        return value;
    }

    // ---- operations ----------------------------------------------------------------------------------------------

    /** The workspaces the credential can see; an access token sees exactly its own. */
    public List<Models.Membership> workspaces() {
        return all("/api/v1/workspaces", new TypeReference<Models.Page<Models.Membership>>() {});
    }

    public List<Models.Cluster> clusters(String ws) {
        return all(ws(ws) + "/clusters", new TypeReference<Models.Page<Models.Cluster>>() {});
    }

    public List<Models.TopicSummary> topics(String ws, String clusterId) {
        return all(cluster(ws, clusterId) + "/topics", new TypeReference<Models.Page<Models.TopicSummary>>() {});
    }

    /** A cluster that is not a sandbox refuses this to access tokens and API keys (403). */
    public Models.TopicSummary createTopic(String ws, String clusterId, Models.TopicCreate topic) {
        return read(send("POST", cluster(ws, clusterId) + "/topics", MAPPER.writeValueAsString(topic), null),
                Models.TopicSummary.class);
    }

    public Models.TopicDetail topic(String ws, String clusterId, String topic) {
        return get(cluster(ws, clusterId) + "/topics/" + segment(topic), Models.TopicDetail.class);
    }

    public List<Models.GroupSummary> consumerGroups(String ws, String clusterId) {
        return all(cluster(ws, clusterId) + "/consumer-groups",
                new TypeReference<Models.Page<Models.GroupSummary>>() {});
    }

    /** One group with its lag per partition. */
    public Models.GroupDetail consumerGroup(String ws, String clusterId, String groupId) {
        return get(cluster(ws, clusterId) + "/consumer-groups/" + segment(groupId), Models.GroupDetail.class);
    }

    public Models.DiagnosticSummary startDiagnostics(String ws, String clusterId) {
        return read(send("POST", cluster(ws, clusterId) + "/diagnostics", null, null), Models.DiagnosticSummary.class);
    }

    public List<Models.DiagnosticSummary> diagnostics(String ws, String clusterId) {
        return all(cluster(ws, clusterId) + "/diagnostics",
                new TypeReference<Models.Page<Models.DiagnosticSummary>>() {});
    }

    public Models.DiagnosticReport diagnosticReport(String ws, String clusterId, String reportId) {
        return get(cluster(ws, clusterId) + "/diagnostics/" + segment(reportId), Models.DiagnosticReport.class);
    }

    /**
     * Plans a replay: a dry run that writes nothing to Kafka. A repeated {@code idempotencyKey} returns the job it
     * created; null generates one.
     */
    public Models.ReplayJob planReplay(String ws, Models.ReplayCreate plan, String idempotencyKey) {
        String key = idempotencyKey != null ? idempotencyKey : UUID.randomUUID().toString();
        return read(send("POST", ws(ws) + "/replays", MAPPER.writeValueAsString(plan), key), Models.ReplayJob.class);
    }

    public Models.ReplayJob replay(String ws, String replayId) {
        return get(ws(ws) + "/replays/" + segment(replayId), Models.ReplayJob.class);
    }

    /** Replays, newest first; a null {@code status} means every status. */
    public List<Models.ReplayJob> replays(String ws, String status) {
        return all(ws(ws) + "/replays", status == null ? "" : "&status=" + segment(status),
                new TypeReference<Models.Page<Models.ReplayJob>>() {});
    }

    /**
     * Approves a planned replay, which queues it to run. No confirmation topic is ever sent, so the server refuses a
     * production replay (ADR-0019, ADR-0024).
     */
    public Models.ReplayJob approveReplay(String ws, String replayId) {
        return read(send("POST", ws(ws) + "/replays/" + segment(replayId) + "/approve", null, null), Models.ReplayJob.class);
    }

    public Models.ReplayJob cancelReplay(String ws, String replayId) {
        return read(send("POST", ws(ws) + "/replays/" + segment(replayId) + "/cancel", null, null), Models.ReplayJob.class);
    }

    /** Writes any of the models as JSON. */
    public static String toJson(Object value) {
        return OUTPUT.writerWithDefaultPrettyPrinter().writeValueAsString(value);
    }

    // ---- HTTP ----------------------------------------------------------------------------------------------------

    private static String ws(String ws) {
        return "/api/v1/workspaces/" + segment(ws);
    }

    private static String cluster(String ws, String clusterId) {
        return ws(ws) + "/clusters/" + segment(clusterId);
    }

    static String segment(String value) {
        if (value == null || value.isEmpty() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("A name or id is empty or not usable in a path.");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private <T> List<T> all(String path, TypeReference<Models.Page<T>> type) {
        return all(path, "", type);
    }

    private <T> List<T> all(String path, String query, TypeReference<Models.Page<T>> type) {
        List<T> items = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            String body = send("GET", path + "?limit=" + PAGE_SIZE + query + (cursor == null ? "" : "&cursor=" + segment(cursor)),
                    null, null);
            Models.Page<T> result;
            try {
                result = MAPPER.readValue(body, type);
            } catch (JacksonException e) {
                throw unreadable();
            }
            items.addAll(result.items());
            cursor = result.nextCursor();
            if (cursor == null) {
                return items;
            }
        }
        throw new StreamcoreApiException(0, "too-many-pages", "The list did not end after " + MAX_PAGES + " pages.");
    }

    private <T> T get(String path, Class<T> type) {
        return read(send("GET", path, null, null), type);
    }

    private static <T> T read(String body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (JacksonException e) {
            throw unreadable();
        }
    }

    private static StreamcoreApiException unreadable() {
        return new StreamcoreApiException(0, "unreadable-response",
                "The server's response is not the expected JSON. Is the URL the StreamCore control plane?");
    }

    private String send(String method, String path, String body, String idempotencyKey) {
        URI uri = URI.create(base + path);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        debug.accept("> " + method + " " + uri);
        debug.accept("> Authorization: Bearer ***");
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), BodyHandlers.ofString());
        } catch (IOException e) {
            throw new StreamcoreApiException(0, "unreachable",
                    "Could not reach " + base + ": " + redact(e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StreamcoreApiException(0, "interrupted", "Interrupted while waiting for the server.");
        }
        debug.accept("< " + response.statusCode());
        if (response.statusCode() / 100 != 2) {
            throw error(response);
        }
        return response.body();
    }

    private StreamcoreApiException error(HttpResponse<String> response) {
        int status = response.statusCode();
        String code = "http-" + status;
        StringBuilder message = new StringBuilder("The server answered HTTP " + status + ".");
        try {
            JsonNode problem = MAPPER.readTree(response.body());
            String type = text(problem, "type");
            if (type != null) {
                code = type.substring(type.lastIndexOf('/') + 1);
            }
            String detail = text(problem, "detail") != null ? text(problem, "detail") : text(problem, "title");
            if (detail != null) {
                message = new StringBuilder(detail);
            }
            JsonNode errors = problem.get("errors");
            if (errors != null && errors.isArray()) {
                for (JsonNode error : errors) {
                    message.append(' ').append(text(error, "field")).append(": ").append(text(error, "message"));
                }
            }
        } catch (JacksonException e) {
            // not a problem document: keep the status line
        }
        return new StreamcoreApiException(status, redact(code), redact(message.toString()));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isString() ? null : value.asString();
    }

    /** A server or a proxy could echo the request back; the token is removed from anything shown to a person. */
    private String redact(String text) {
        return text.replace(token, "***");
    }
}
