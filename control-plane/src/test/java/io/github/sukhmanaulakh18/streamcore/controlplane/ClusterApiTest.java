package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ClusterApiTest extends IntegrationTestBase {

    @BeforeEach
    void clean() {
        cleanClusters();
    }

    private static String body(String name, String bootstrap) {
        return "{\"name\":\"" + name + "\",\"bootstrapServers\":\"" + bootstrap + "\"}";
    }

    @Test
    void createReadUpdateDelete() {
        Response created = post(CLUSTERS, body("dev", "localhost:9092"));
        assertThat(created.status()).isEqualTo(201);
        JsonNode c = created.json();
        String id = c.get("id").asString();
        assertThat(created.header("Location")).isEqualTo(CLUSTERS + "/" + id);
        assertThat(created.header("Content-Type")).startsWith("application/json");
        assertThat(c.get("name").asString()).isEqualTo("dev");
        assertThat(c.get("bootstrapServers").asString()).isEqualTo("localhost:9092");
        assertThat(c.get("securityProtocol").asString()).isEqualTo("PLAINTEXT");
        assertThat(c.get("createdAt").asString()).endsWith("Z");
        assertThat(c.get("updatedAt").asString()).endsWith("Z");

        assertThat(get(clusterPath(id)).json().get("name").asString()).isEqualTo("dev");

        Response renamed = patch(clusterPath(id), "{\"name\":\"renamed\"}");
        assertThat(renamed.status()).isEqualTo(200);
        assertThat(renamed.json().get("name").asString()).isEqualTo("renamed");
        assertThat(renamed.json().get("bootstrapServers").asString()).isEqualTo("localhost:9092");
        assertThat(renamed.json().get("createdAt")).isEqualTo(c.get("createdAt"));
        assertThat(renamed.json().get("updatedAt").asString()).isNotEqualTo(c.get("updatedAt").asString());

        Response moved = patch(clusterPath(id), "{\"bootstrapServers\":\"127.0.0.1:9093, kafka:9094\"}");
        assertThat(moved.status()).isEqualTo(200);
        assertThat(moved.json().get("bootstrapServers").asString()).isEqualTo("127.0.0.1:9093,kafka:9094");
        assertThat(moved.json().get("name").asString()).isEqualTo("renamed");

        assertThat(delete(clusterPath(id)).status()).isEqualTo(204);
        assertThat(get(clusterPath(id)).status()).isEqualTo(404);
        assertThat(delete(clusterPath(id)).status()).isEqualTo(404);
    }

    @Test
    void validationErrorsListTheFields() {
        Response r = post(CLUSTERS, "{\"name\":\"\",\"securityProtocol\":\"BOGUS\"}");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        List<String> fields = new ArrayList<>();
        r.json().get("errors").forEach(e -> fields.add(e.get("field").asString()));
        assertThat(fields).containsExactlyInAnyOrder("name", "bootstrapServers", "securityProtocol");
        assertThat(r.json().get("status").asInt()).isEqualTo(400);

        assertThat(post(CLUSTERS, body("x", "localhost")).status()).isEqualTo(400);
        assertThat(post(CLUSTERS, body("x", "localhost:70000")).status()).isEqualTo(400);
        assertThat(post(CLUSTERS, body("x".repeat(101), "localhost:9092")).status()).isEqualTo(400);
        assertThat(post(CLUSTERS, "{\"name\":\"x\",\"bootstrapServers\":\"localhost:9092\",\"extra\":1}").status()).isEqualTo(400);
        assertThat(post(CLUSTERS, "not json").status()).isEqualTo(400);
        assertThat(clusterCount(null)).isZero();
    }

    @Test
    void patchNeedsAtLeastOneField() {
        String id = register("p", "localhost:9092");
        assertThat(patch(clusterPath(id), "{}").status()).isEqualTo(400);
        assertThat(patch(clusterPath(id), "{\"name\":\"\"}").status()).isEqualTo(400);
        assertThat(patch(clusterPath(UUID.randomUUID().toString()), "{\"name\":\"a\"}").status()).isEqualTo(404);
    }

    @Test
    void duplicateNamesAre409() {
        String id = register("same", "localhost:9092");
        Response dup = post(CLUSTERS, body("same", "localhost:9093"));
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.header("Content-Type")).startsWith("application/problem+json");
        String other = register("other", "localhost:9092");
        assertThat(patch(clusterPath(other), "{\"name\":\"same\"}").status()).isEqualTo(409);
        assertThat(patch(clusterPath(id), "{\"name\":\"same\"}").status()).isEqualTo(200);
    }

    @Test
    void hostsOutsideTheAllowlistAre422() {
        Response r = post(CLUSTERS, body("metadata", "169.254.169.254:9092"));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        assertThat(post(CLUSTERS, body("mixed", "localhost:9092,evil.example.com:9092")).status()).isEqualTo(422);
        String id = register("ok", "localhost:9092");
        assertThat(patch(clusterPath(id), "{\"bootstrapServers\":\"10.0.0.1:9092\"}").status()).isEqualTo(422);
        assertThat(get(clusterPath(id)).json().get("bootstrapServers").asString()).isEqualTo("localhost:9092");
        assertThat(clusterCount(null)).isEqualTo(1L);
    }

    @Test
    void otherWorkspacesAre404() {
        String id = register("ws", "localhost:9092");
        for (String path : List.of(
                "/api/v1/workspaces/other/clusters", "/api/v1/workspaces/other/clusters/" + id,
                "/api/v1/workspaces/other/clusters/" + id + "/topics",
                "/api/v1/workspaces/other/clusters/" + id + "/consumer-groups",
                "/api/v1/workspaces/other/clusters/" + id + "/stream")) {
            Response r = get(path);
            assertThat(r.status()).as(path).isEqualTo(404);
            assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        }
        assertThat(post("/api/v1/workspaces/other/clusters", body("x", "localhost:9092")).status()).isEqualTo(404);
        assertThat(get(CLUSTERS + "/not-a-uuid").status()).isEqualTo(404);
    }

    @Test
    void paginatesNewestFirstWithOpaqueCursors() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(register("c" + i, "localhost:9092"));
        }
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            Response page = get(CLUSTERS + "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
            assertThat(page.status()).isEqualTo(200);
            page.json().get("items").forEach(i -> seen.add(i.get("id").asString()));
            JsonNode next = page.json().get("nextCursor");
            assertThat(next).isNotNull();
            cursor = next.isNull() ? null : next.asString();
            pages++;
        } while (cursor != null);
        assertThat(pages).isEqualTo(3);
        List<String> newestFirst = new ArrayList<>(ids);
        java.util.Collections.reverse(newestFirst);
        assertThat(seen).isEqualTo(newestFirst);

        Response all = get(CLUSTERS);
        assertThat(all.json().get("items")).hasSize(5);
        assertThat(all.json().get("nextCursor").isNull()).isTrue();
    }

    @Test
    void badPaginationParametersAre400() {
        assertThat(get(CLUSTERS + "?cursor=garbage!!").status()).isEqualTo(400);
        assertThat(get(CLUSTERS + "?cursor=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("x".getBytes())).status())
                .isEqualTo(400);
        assertThat(get(CLUSTERS + "?limit=0").status()).isEqualTo(400);
        assertThat(get(CLUSTERS + "?limit=201").status()).isEqualTo(400);
        assertThat(get(CLUSTERS + "?limit=abc").status()).isEqualTo(400);
    }

    @Test
    void securityHeadersAreOnEveryResponse() {
        for (Response r : List.of(get("/health/live"), get(CLUSTERS), get("/api/v1/nope"), get(CLUSTERS + "/x"), getHtml("/"))) {
            assertThat(r.header("Content-Security-Policy")).isEqualTo(
                    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; "
                            + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
            assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(r.header("Referrer-Policy")).isEqualTo("no-referrer");
            assertThat(r.header("X-Frame-Options")).isEqualTo("DENY");
            assertThat(r.header("Permissions-Policy"))
                    .isEqualTo("camera=(), microphone=(), geolocation=(), payment=(), usb=()");
            assertThat(r.header("Cross-Origin-Opener-Policy")).isEqualTo("same-origin");
            assertThat(r.header("Cross-Origin-Resource-Policy")).isEqualTo("same-origin");
        }
    }

    @Test
    void healthEndpoints() {
        Response live = get("/health/live");
        assertThat(live.status()).isEqualTo(200);
        assertThat(live.json().get("status").asString()).isEqualTo("UP");
        Response ready = get("/health/ready");
        assertThat(ready.status()).isEqualTo(200);
        assertThat(ready.json().get("status").asString()).isEqualTo("UP");
        // The release version (ADR-0025), from the Gradle build.
        String version = System.getProperty("project.version");
        assertThat(version).isNotBlank();
        assertThat(live.json().get("version").asString()).isEqualTo(version);
        assertThat(ready.json().get("version").asString()).isEqualTo(version);
    }

    @Test
    void spaFallbackServesIndexButApiMissesAreProblems() {
        Response spa = getHtml("/clusters/abc");
        assertThat(spa.status()).isEqualTo(200);
        assertThat(spa.header("Content-Type")).startsWith("text/html");
        assertThat(spa.body()).contains("<html").contains("StreamCore");
        assertThat(getHtml("/").body()).isEqualTo(spa.body());

        Response api = getHtml("/api/v1/nope");
        assertThat(api.status()).isEqualTo(404);
        assertThat(api.header("Content-Type")).startsWith("application/problem+json");
        assertThat(api.body()).doesNotContain("<html");
        assertThat(api.json().get("status").asInt()).isEqualTo(404);

        assertThat(get("/api/v1/nope").status()).isEqualTo(404);
        assertThat(getHtml("/assets/missing.js").status()).isEqualTo(404);
        assertThat(get("/clusters/abc").status()).isEqualTo(404); // not asking for HTML
    }

    @Test
    void errorsNeverCarryStackTraces() {
        Response r = get(CLUSTERS + "?cursor=%00");
        assertThat(r.body()).doesNotContain("at io.github").doesNotContain("Exception");
    }
}
