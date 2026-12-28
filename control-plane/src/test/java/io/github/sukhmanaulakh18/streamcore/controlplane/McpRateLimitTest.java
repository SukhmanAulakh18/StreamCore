package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** The per-token request limit of {@code POST /mcp}, set small. */
@TestPropertySource(properties = "streamcore.mcp.requests-per-minute=3")
class McpRateLimitTest extends IntegrationTestBase {

    private Client token() {
        Response r = userIn("local", "viewer").post("/api/v1/workspaces/local/tokens",
                JSON.writeValueAsString(Map.of("name", "assistant", "role", "viewer")));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return newClient().bearer(r.json().get("token").asString());
    }

    private static Response toolsList(Client client) {
        return client.send("POST", "/mcp", McpTest.body("tools/list", Map.of()), McpTest.headers("tools/list", null));
    }

    @Test
    void theCallAfterTheLimitIsRefusedPerToken() {
        Client first = token();
        for (int i = 0; i < 3; i++) {
            assertThat(toolsList(first).status()).isEqualTo(200);
        }
        Response refused = toolsList(first);
        assertThat(refused.status()).as(refused.body()).isEqualTo(429);
        assertThat(refused.json().get("error").get("code").asInt()).isEqualTo(-32029);
        assertThat(refused.json().get("id").asInt()).isEqualTo(7);
        assertThat(refused.json().get("error").get("data").get("retryAfterSeconds").asLong()).isBetween(1L, 60L);
        assertThat(toolsList(token()).status()).isEqualTo(200);
        // The same count for the older revision, which gets the error in a normal answer.
        Response older = McpTest.older(first, "tools/list", Map.of(), Map.of());
        assertThat(older.status()).as(older.body()).isEqualTo(200);
        assertThat(older.json().get("error").get("code").asInt()).isEqualTo(-32029);
        Client second = token();
        for (int i = 0; i < 3; i++) {
            assertThat(McpTest.older(second, "tools/list", Map.of(), Map.of()).json().get("result")).isNotNull();
        }
        assertThat(toolsList(second).status()).isEqualTo(429);
    }
}
