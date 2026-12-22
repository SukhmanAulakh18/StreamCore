package io.github.sukhmanaulakh18.streamcore.client;

import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.CLUSTER;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.REPLAY;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.REPORT;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.TOKEN;
import static io.github.sukhmanaulakh18.streamcore.client.FakeApi.WS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class StreamcoreClientTest {

    private final FakeApi fake = new FakeApi();
    private final StreamcoreClient client = StreamcoreClient.builder(fake.url(), TOKEN).build();

    @AfterEach
    void stop() {
        fake.close();
    }

    private static Models.ReplayCreate plan() {
        return new Models.ReplayCreate(
                new Models.ReplaySource(CLUSTER, "orders", 0, 0, 4, null),
                new Models.ReplayTarget(CLUSTER, "orders-copy", null),
                new Models.ReplayOptions(null, null, null, null, null));
    }

    private void callEverything() {
        client.workspaces();
        client.clusters(WS);
        client.topics(WS, CLUSTER);
        client.topic(WS, CLUSTER, "orders");
        client.consumerGroups(WS, CLUSTER);
        client.consumerGroup(WS, CLUSTER, "billing");
        client.startDiagnostics(WS, CLUSTER);
        client.diagnostics(WS, CLUSTER);
        client.diagnosticReport(WS, CLUSTER, REPORT);
        client.planReplay(WS, plan(), null);
        client.replay(WS, REPLAY);
    }

    @Test
    void readsTheRecordedResponsesAndSendsTheBearerToken() {
        assertThat(client.workspaces()).extracting(m -> m.workspace().slug()).containsExactly("local");
        assertThat(client.clusters(WS)).isNotEmpty().allSatisfy(c -> assertThat(c.createdAt()).isNotNull());
        assertThat(client.topics(WS, CLUSTER)).extracting(Models.TopicSummary::name).contains("orders");
        assertThat(client.topic(WS, CLUSTER, "orders").partitions()).isNotEmpty();
        assertThat(client.consumerGroups(WS, CLUSTER)).extracting(Models.GroupSummary::groupId).contains("billing");
        assertThat(client.consumerGroup(WS, CLUSTER, "billing").partitions()).isNotEmpty();
        assertThat(client.startDiagnostics(WS, CLUSTER).status()).isEqualTo("RUNNING");
        assertThat(client.diagnostics(WS, CLUSTER)).isNotEmpty();
        assertThat(client.diagnosticReport(WS, CLUSTER, REPORT).status()).isEqualTo("DONE");
        assertThat(client.planReplay(WS, plan(), null).plan().records()).isPositive();
        assertThat(client.replay(WS, REPLAY).status()).isEqualTo("planned");
        assertThat(fake.requests).allSatisfy(r -> assertThat(r.headers()).containsEntry("authorization", "Bearer " + TOKEN));
    }

    @Test
    void aPlanSendsAnIdempotencyKeyAndLeavesOutUnsetFields() {
        client.planReplay(WS, plan(), null);
        FakeApi.Request request = fake.requests.getLast();
        assertThat(request.headers().get("idempotency-key")).hasSizeGreaterThanOrEqualTo(8);
        assertThat(request.body()).doesNotContain("filter").doesNotContain("keepKeys").contains("\"fromOffset\":0");
    }

    @Test
    void listsFollowTheCursor() {
        String path = "/api/v1/workspaces/local/clusters";
        String page = FakeApi.recorded("clusters");
        fake.on("GET", path, 200, page.replace("\"nextCursor\":null", "\"nextCursor\":\"abc\""))
                .then("GET", path, 200, page);
        int one = client.workspaces().size();
        assertThat(one).isEqualTo(1);
        List<Models.Cluster> all = client.clusters(WS);
        assertThat(all.size()).isEqualTo(2 * client.clusters(WS).size());
        assertThat(fake.requests).anySatisfy(r -> assertThat(r.query()).contains("cursor=abc"));
    }

    @Test
    void namesAreEncodedAsOnePathSegment() {
        assertThatThrownBy(() -> client.topic(WS, CLUSTER, "..")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.consumerGroup(WS, CLUSTER, "a b/c")).isInstanceOf(StreamcoreApiException.class);
        assertThat(fake.requests.getLast().path()).endsWith("/consumer-groups/a%20b%2Fc");
    }

    @Test
    void problemDocumentsBecomeExceptionsThatNeverCarryTheToken() {
        fake.on("GET", "/api/v1/workspaces", 401,
                FakeApi.problem(401, "unauthorized", "Unauthorized", "Bad credentials " + TOKEN));
        assertThatThrownBy(client::workspaces).isInstanceOfSatisfying(StreamcoreApiException.class, e -> {
            assertThat(e.status()).isEqualTo(401);
            assertThat(e.code()).isEqualTo("unauthorized");
            assertThat(e.getMessage()).contains("Bad credentials ***").doesNotContain(TOKEN);
        });
        fake.on("GET", "/api/v1/workspaces", 502, "<html>bad gateway</html>");
        assertThatThrownBy(client::workspaces).isInstanceOfSatisfying(StreamcoreApiException.class,
                e -> assertThat(e.code()).isEqualTo("http-502"));
        fake.on("GET", "/api/v1/workspaces", 200, "<html>a different server</html>");
        assertThatThrownBy(client::workspaces).hasMessageContaining("not the expected JSON");
    }

    @Test
    void redirectsAreNotFollowed() {
        fake.on("GET", "/api/v1/workspaces", 302, "");
        assertThatThrownBy(client::workspaces).isInstanceOfSatisfying(StreamcoreApiException.class,
                e -> assertThat(e.status()).isEqualTo(302));
        assertThat(fake.requests).hasSize(1);
    }

    @Test
    void debugOutputRedactsTheAuthorizationHeader() {
        List<String> lines = new ArrayList<>();
        StreamcoreClient.builder(fake.url(), TOKEN).debug(lines::add).build().workspaces();
        assertThat(lines).contains("> Authorization: Bearer ***").allSatisfy(l -> assertThat(l).doesNotContain(TOKEN));
    }

    @Test
    void onlyHttpsOrLoopbackHttpAndWellFormedTokensAreAccepted() {
        StreamcoreClient.builder("https://streamcore.example", TOKEN).build();
        StreamcoreClient.builder("http://localhost:8080/", TOKEN).build();
        StreamcoreClient.builder("http://[::1]:8080", TOKEN).build();
        for (String url : List.of("http://streamcore.example", "http://127.evil.example", "ftp://localhost",
                "https://user:pw@streamcore.example", "streamcore.example", "https://a b")) {
            assertThatThrownBy(() -> StreamcoreClient.builder(url, TOKEN).build()).as(url)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> StreamcoreClient.builder(fake.url(), TOKEN + "\nX: y").build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(TOKEN);
    }

    /** Every method and path the client sends is an operation in the OpenAPI contract. */
    @Test
    void everyCallExistsInTheOpenApiContract() throws IOException {
        Map<String, Object> spec;
        try (InputStream in = Files.newInputStream(Path.of(System.getProperty("openapi.spec")))) {
            spec = new Yaml().load(in);
        }
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> paths = (Map<String, Map<String, Object>>) spec.get("paths");
        callEverything();
        assertThat(fake.requests).hasSize(11).allSatisfy(request -> assertThat(paths.entrySet()).anySatisfy(path -> {
            assertThat(request.path()).matches(Pattern.compile(path.getKey().replaceAll("\\{[^}]+}", "[^/]+")));
            assertThat(path.getValue()).containsKey(request.method().toLowerCase(java.util.Locale.ROOT));
        }));
    }
}
