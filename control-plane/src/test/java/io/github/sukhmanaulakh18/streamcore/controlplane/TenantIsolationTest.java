package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.ContractOps.Op;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Threat T-1: nothing of workspace B is reachable from workspace A, by application checks and by row-level security. */
class TenantIsolationTest extends IntegrationTestBase {

    private record Data(Tenant tenant, String clusterId, String inviteId, String keyId, String userId, String key) {}

    private Data seed() {
        Tenant t = newTenant();
        String cluster = t.owner().post("/api/v1/workspaces/" + t.slug() + "/clusters",
                "{\"name\":\"c\",\"bootstrapServers\":\"localhost:9092\"}").json().get("id").asString();
        String invite = t.owner().post("/api/v1/workspaces/" + t.slug() + "/invites", "{\"role\":\"viewer\"}")
                .json().get("id").asString();
        Response key = t.owner().post("/api/v1/workspaces/" + t.slug() + "/api-keys", "{\"name\":\"k\",\"role\":\"admin\"}");
        return new Data(t, cluster, invite, key.json().get("id").asString(),
                userId(t.owner().email).toString(), key.json().get("key").asString());
    }

    private static boolean hasIds(Op op) {
        return op.path().contains("{clusterId}") || op.path().contains("{inviteId}") || op.path().contains("{keyId}")
                || op.path().contains("{userId}");
    }

    private static Map<String, String> ids(Data d, String slug) {
        return Map.of("ws", slug, "clusterId", d.clusterId(), "inviteId", d.inviteId(), "keyId", d.keyId(),
                "userId", d.userId());
    }

    @Test
    void aMemberOfAGets404ForEverythingOfB() throws Exception {
        Data a = seed();
        Data b = seed();
        int checked = 0;
        for (Op op : ContractOps.load()) {
            if (op.minRole() == null) {
                continue;
            }
            // B's slug with B's ids
            Response r = a.tenant().owner().send(op.method(), ApiContractTest.Placeholders.path(op, ids(b, b.tenant().slug())),
                    RoleMatrixTest.body(op));
            assertThat(r.status()).as(op.key() + " on B").isEqualTo(404);
            checked++;
            // A's slug with B's ids
            if (hasIds(op)) {
                Response mixed = a.tenant().owner().send(op.method(),
                        ApiContractTest.Placeholders.path(op, ids(b, a.tenant().slug())), RoleMatrixTest.body(op));
                assertThat(mixed.status()).as(op.key() + " on A with B's ids").isEqualTo(404);
                checked++;
            }
        }
        assertThat(checked).isGreaterThan(30);
        // nothing of B was changed by those calls
        Client bOwner = b.tenant().owner();
        String base = "/api/v1/workspaces/" + b.tenant().slug();
        assertThat(bOwner.get(base + "/clusters/" + b.clusterId()).status()).isEqualTo(200);
        assertThat(bOwner.get(base + "/api-keys").json().get("items").get(0).get("revokedAt").isNull()).isTrue();
        assertThat(bOwner.get(base + "/invites").json().get("items")).hasSize(1);
        assertThat(bOwner.get(base + "/members").json().get("items")).hasSize(1);
    }

    @Test
    void anApiKeyOfAIsUnknownInB() throws Exception {
        Data a = seed();
        Data b = seed();
        Client key = newClient().bearer(a.key());
        for (Op op : ContractOps.load()) {
            if (op.minRole() == null || op.sessionOnly()) {
                continue;
            }
            Response r = key.send(op.method(), ApiContractTest.Placeholders.path(op, ids(b, b.tenant().slug())),
                    RoleMatrixTest.body(op));
            assertThat(r.status()).as(op.key()).isEqualTo(404);
        }
        // and it works in its own workspace
        assertThat(key.get("/api/v1/workspaces/" + a.tenant().slug() + "/clusters").status()).isEqualTo(200);
        assertThat(key.get("/api/v1/workspaces").json().get("items")).hasSize(1);
    }

    @Test
    void rowLevelSecurityHidesRowsWithoutTheWorkspaceSetting() {
        Data a = seed();
        Data b = seed();
        UUID idA = workspaceId(a.tenant().slug());
        UUID idB = workspaceId(b.tenant().slug());

        assertThat(APP.sql("select count(*) from clusters").query(Long.class).single()).isZero();
        assertThat(APP.sql("select count(*) from audit_events").query(Long.class).single()).isZero();

        List<UUID> clusterWorkspaces = appTx(idA, j -> j.sql("select distinct workspace_id from clusters").query(UUID.class).list());
        assertThat(clusterWorkspaces).containsExactly(idA);
        List<UUID> auditWorkspaces = appTx(idA, j -> j.sql("select distinct workspace_id from audit_events").query(UUID.class).list());
        assertThat(auditWorkspaces).containsExactly(idA);

        // writing another workspace's row is refused by the policy
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> appTx(idA, j -> j.sql(
                "insert into clusters (id, workspace_id, name, bootstrap_servers, security_protocol, created_at, updated_at)"
                        + " values (gen_random_uuid(), :b, 'x', 'localhost:9092', 'PLAINTEXT', now(), now())")
                .param("b", idB).update())).hasMessageContaining("row-level security");
        // an update or delete aimed at B's cluster from A's transaction touches nothing
        int deleted = appTx(idA, j -> j.sql("delete from clusters where id = :id").param("id", UUID.fromString(b.clusterId())).update());
        assertThat(deleted).isZero();
    }
}
