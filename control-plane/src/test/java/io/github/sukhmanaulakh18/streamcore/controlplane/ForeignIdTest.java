package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A caller who stays in their own workspace and names another workspace's resource in the path or the body is refused
 * (M9.5 manual review). {@code TenantIsolationTest} covers the foreign workspace slug and the cluster, invite, key and
 * member ids; this covers replays, lab runs, diagnostic reports, access tokens and audit events.
 */
class ForeignIdTest extends ReplayTestBase {

    @Test
    void anotherWorkspacesResourceIdsAreUnknownInTheCallersOwnWorkspace() {
        cleanClusters();
        String source = newTopic("fid-src", 1);
        String target = newTopic("fid-dst", 1);
        KafkaFixture.produceNumbered(source, 3);
        String theirCluster = registerSandboxKafka();
        String replay = planned(localOwner(), body(theirCluster, source, 0, 2, null, theirCluster, target, null));
        Response report = post(CLUSTERS + "/" + theirCluster + "/diagnostics", null);
        assertThat(report.status()).as(report.body()).isBetween(200, 202);
        String reportId = report.json().get("id").asString();
        Response token = post("/api/v1/workspaces/local/tokens",
                JSON.writeValueAsString(Map.of("name", "theirs", "role", "viewer", "expiresInDays", 1)));
        assertThat(token.status()).as(token.body()).isEqualTo(201);
        String tokenId = token.json().get("id").asString();
        String tokenSecret = token.json().get("token").asString();

        Tenant mine = newTenant();
        Client me = mine.owner();
        String ws = "/api/v1/workspaces/" + mine.slug();
        Response own = me.post(ws + "/clusters", JSON.writeValueAsString(Map.of(
                "name", "mine-" + UUID.randomUUID(), "bootstrapServers", kafkaBootstrap(), "isSandbox", true)));
        assertThat(own.status()).as(own.body()).isEqualTo(201);
        String myCluster = own.json().get("id").asString();

        // path ids
        assertThat(me.get(ws + "/replays/" + replay).status()).isEqualTo(404);
        for (String action : List.of("approve", "reject", "cancel")) {
            assertThat(me.post(ws + "/replays/" + replay + "/" + action, "{}").status()).as(action).isEqualTo(404);
        }
        assertThat(me.get(ws + "/clusters/" + myCluster + "/diagnostics/" + reportId).status()).isEqualTo(404);
        assertThat(me.delete(ws + "/tokens/" + tokenId).status()).isEqualTo(404);
        assertThat(newClient().bearer(tokenSecret).get("/api/v1/workspaces/local").status())
                .as("their token still works").isEqualTo(200);

        // body ids: their cluster as the source, the target or the lab cluster
        for (Map<String, Object> plan : List.of(
                body(theirCluster, source, 0, 2, null, myCluster, target, null),
                body(myCluster, source, 0, 2, null, theirCluster, target, null))) {
            Response refused = me.send("POST", ws + "/replays", JSON.writeValueAsString(plan),
                    Map.of("Idempotency-Key", newKey()));
            assertThat(refused.status()).as(refused.body()).isEqualTo(404);
        }
        Response lab = me.post(ws + "/lab/runs",
                JSON.writeValueAsString(Map.of("experiment", "duplicate", "clusterId", theirCluster)));
        assertThat(lab.status()).as(lab.body()).isEqualTo(404);
        assertThat(me.get(ws + "/lab/runs").json().get("items")).isEmpty();

        // listings, the audit log included, hold nothing of theirs
        Response audit = me.get(ws + "/audit-events?limit=200");
        assertThat(audit.status()).isEqualTo(200);
        assertThat(audit.body()).doesNotContain(theirCluster, replay, reportId, tokenId);
        assertThat(me.get(ws + "/replays").json().get("items")).isEmpty();
        assertThat(me.get(ws + "/tokens?scope=all").json().get("items")).isEmpty();
        assertThat(job(replay).get("status").asString()).isEqualTo("planned");
    }
}
