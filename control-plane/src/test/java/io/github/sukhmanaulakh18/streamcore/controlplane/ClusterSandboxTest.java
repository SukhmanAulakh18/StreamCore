package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The sandbox flag: default, admin-only changes, audit (ADR-0019). */
class ClusterSandboxTest extends IntegrationTestBase {

    private static List<JsonNode> sandboxAudit(String clusterId) {
        return ownerTx(workspaceId("local"), j -> j.sql(
                "select details::text from audit_events where action = 'cluster.sandbox_changed' and target = :t order by id")
                .param("t", clusterId).query(String.class).list()).stream().map(JSON::readTree).toList();
    }

    @Test
    void aClusterIsNotASandboxUnlessAnAdminSaysSo() {
        String name = "sb-" + UUID.randomUUID();
        Response plain = post(CLUSTERS, JSON.writeValueAsString(Map.of("name", name, "bootstrapServers", "localhost:9092")));
        assertThat(plain.status()).isEqualTo(201);
        assertThat(plain.json().get("isSandbox").asBoolean()).isFalse();
        String id = plain.json().get("id").asString();
        assertThat(sandboxAudit(id)).isEmpty();

        Response flagged = post(CLUSTERS, JSON.writeValueAsString(Map.of(
                "name", name + "-x", "bootstrapServers", "localhost:9092", "isSandbox", true)));
        assertThat(flagged.json().get("isSandbox").asBoolean()).isTrue();
        assertThat(get(clusterPath(flagged.json().get("id").asString())).json().get("isSandbox").asBoolean()).isTrue();
        assertThat(sandboxAudit(flagged.json().get("id").asString())).hasSize(1);
        assertThat(sandboxAudit(flagged.json().get("id").asString()).get(0).get("to").asBoolean()).isTrue();

        Response set = patch(clusterPath(id), "{\"isSandbox\":true}");
        assertThat(set.status()).as(set.body()).isEqualTo(200);
        assertThat(set.json().get("isSandbox").asBoolean()).isTrue();
        assertThat(patch(clusterPath(id), "{\"isSandbox\":true}").status()).isEqualTo(200); // no change, no audit
        Response cleared = patch(clusterPath(id), "{\"isSandbox\":false,\"name\":\"" + name + "-renamed\"}");
        assertThat(cleared.json().get("isSandbox").asBoolean()).isFalse();
        List<JsonNode> audit = sandboxAudit(id);
        assertThat(audit).hasSize(2);
        assertThat(audit.get(0).get("from").asBoolean()).isFalse();
        assertThat(audit.get(0).get("to").asBoolean()).isTrue();
        assertThat(audit.get(1).get("from").asBoolean()).isTrue();
        assertThat(audit.get(1).get("to").asBoolean()).isFalse();
        assertThat(patch(clusterPath(id), "{\"isSandbox\":\"yes\"}").status()).isEqualTo(400);
    }

    @Test
    void onlyAnAdminCanSetOrClearIt() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug() + "/clusters";
        Client operator = userIn("local", "operator");
        String body = "{\"name\":\"x\",\"bootstrapServers\":\"localhost:9092\",\"isSandbox\":true}";
        assertThat(operator.post(CLUSTERS, body).status()).isEqualTo(403);
        String id = register("sb-admin-" + UUID.randomUUID(), "localhost:9092");
        assertThat(operator.patch(clusterPath(id), "{\"isSandbox\":true}").status()).isEqualTo(403);
        assertThat(userIn("local", "viewer").patch(clusterPath(id), "{\"isSandbox\":true}").status()).isEqualTo(403);
        Client adminKey = newClient().bearer(apiKey(localOwner(), "local", "admin"));
        Client operatorKey = newClient().bearer(apiKey(localOwner(), "local", "operator"));
        assertThat(operatorKey.patch(clusterPath(id), "{\"isSandbox\":true}").status()).isEqualTo(403);
        assertThat(adminKey.patch(clusterPath(id), "{\"isSandbox\":true}").status()).isEqualTo(200);
        assertThat(sandboxAudit(id)).hasSize(1);
        // another workspace cannot reach it
        assertThat(t.owner().patch(ws + "/" + id, "{\"isSandbox\":false}").status()).isEqualTo(404);
    }
}
