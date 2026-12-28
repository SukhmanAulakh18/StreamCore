package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Deleting a workspace (ADR-0033, threat T-34). */
class WorkspaceDeletionTest extends IntegrationTestBase {

    private static String path(Tenant t) {
        return "/api/v1/workspaces/" + t.slug();
    }

    private static Response delete(Client c, Tenant t, String confirmName) {
        return c.send("DELETE", path(t), JSON.writeValueAsString(Map.of("confirmName", confirmName)));
    }

    private static Response deleteIt(Tenant t) {
        return delete(t.owner(), t, "Tenant " + t.slug());
    }

    private static long count(UUID ws, String table) {
        return ownerTx(ws, j -> j.sql("select count(*) from " + table + " where workspace_id = :ws").param("ws", ws)
                .query(Long.class).single());
    }

    /** A workspace with a cluster, an API key, an access token, an invite, a webhook and a SCIM token. */
    private Tenant furnished() {
        Tenant t = newTenant();
        for (String[] request : new String[][] {
                {"/clusters", "{\"name\":\"c\",\"bootstrapServers\":\"" + kafkaBootstrap() + "\"}"},
                {"/api-keys", "{\"name\":\"k\",\"role\":\"viewer\"}"},
                {"/tokens", "{\"name\":\"t\",\"role\":\"viewer\"}"},
                {"/invites", "{\"role\":\"viewer\"}"},
                {"/scim/tokens", "{}"}}) {
            Response r = t.owner().post(path(t) + request[0], request[1]);
            assertThat(r.status()).as(request[0] + " " + r.body()).isEqualTo(201);
        }
        UUID ws = workspaceId(t.slug());
        ownerTx(ws, j -> j.sql("insert into webhook_endpoints (id, workspace_id, name, url, format, events,"
                        + " secret_ciphertext, secret_key_id, created_by, created_at) select gen_random_uuid(), :ws,"
                        + " 'w', 'https://example.test/h', 'json', array['replay.finished'], decode('00', 'hex'), 'k',"
                        + " user_id, now() from memberships where workspace_id = :ws").param("ws", ws).update());
        return t;
    }

    private static final List<String> TABLES = List.of("memberships", "clusters", "api_keys", "access_tokens",
            "invites", "scim_tokens", "webhook_endpoints");

    @Test
    void everythingGoesExceptTheAuditChainWhichEndsWithTheDeletion() {
        Tenant t = furnished();
        newTenant();
        UUID ws = workspaceId(t.slug());
        long audited = count(ws, "audit_events");

        Response r = deleteIt(t);

        assertThat(r.status()).as(r.body()).isEqualTo(204);
        TABLES.forEach(table -> assertThat(count(ws, table)).as(table).isZero());
        assertThat(OWNER.sql("select count(*) from workspaces where id = :w").param("w", ws).query(Long.class)
                .single()).isZero();
        assertThat(count(ws, "audit_events")).isEqualTo(audited + 1);
        assertThat(t.owner().get(path(t)).status()).isEqualTo(404);
        String global = ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select details::text from audit_events where action = 'workspace.deleted'"
                    + " and workspace_id is null and target = :s").param("s", t.slug()).query(String.class).single();
        });
        var details = JSON.readTree(global);
        assertThat(details.get("workspaceId").asString()).isEqualTo(ws.toString());
        assertThat(details.get("auditEntries").asLong()).isEqualTo(audited + 1);
        String head = ownerTx(ws, j -> j.sql("select encode(hash, 'hex') from audit_events where workspace_id = :w"
                + " order by id desc limit 1").param("w", ws).query(String.class).single());
        assertThat(details.get("auditHead").asString()).isEqualTo(head);
    }

    @Test
    void onlyAnOwnerInASessionWithTheNameTyped() {
        Tenant t = newTenant();
        assertThat(delete(userIn(t.slug(), "admin"), t, "Tenant " + t.slug()).status()).isEqualTo(403);
        Client key = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        assertThat(delete(key, t, "Tenant " + t.slug()).status()).isEqualTo(403);
        Response token = t.owner().post(path(t) + "/tokens", "{\"name\":\"t\",\"role\":\"owner\"}");
        if (token.status() == 201) {
            assertThat(delete(newClient().bearer(token.json().get("token").asString()), t, "Tenant " + t.slug())
                    .status()).isEqualTo(403);
        }
        assertThat(delete(t.owner(), t, "tenant " + t.slug()).status()).isEqualTo(400);
        assertThat(t.owner().delete(path(t)).status()).isEqualTo(400);
        assertThat(t.owner().get(path(t)).status()).isEqualTo(200);
    }

    @Test
    void aRunningReplayOrLabRunBlocksIt() {
        Tenant t = furnished();
        UUID ws = workspaceId(t.slug());
        ownerTx(ws, j -> j.sql("insert into lab_runs (id, workspace_id, cluster_id, experiment, request, status,"
                        + " requested_by, started_at, heartbeat_at, owner) select gen_random_uuid(), :w,"
                        + " gen_random_uuid(), 'duplicate', '{}', 'running', user_id, now(), now(), 'someone'"
                        + " from memberships where workspace_id = :w").param("w", ws).update());

        Response r = deleteIt(t);

        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(r.body()).contains("lab run");
        assertThat(count(ws, "clusters")).isOne();
    }

    @Test
    void aRunningReplayBlocksIt() {
        Tenant t = newTenant();
        UUID ws = workspaceId(t.slug());
        String source = "del-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(source, 1);
        KafkaFixture.createTopic(source + "-copy", 1);
        KafkaFixture.produceNumbered(source, 3);
        String cluster = t.owner().post(path(t) + "/clusters", JSON.writeValueAsString(
                Map.of("name", "s", "bootstrapServers", kafkaBootstrap(), "isSandbox", true))).json().get("id").asString();
        Response planned = t.owner().send("POST", path(t) + "/replays", JSON.writeValueAsString(Map.of(
                "source", Map.of("clusterId", cluster, "topic", source, "partition", 0, "fromOffset", 0, "toOffset", 2),
                "target", Map.of("clusterId", cluster, "topic", source + "-copy"))),
                Map.of("Idempotency-Key", "key-" + UUID.randomUUID()));
        assertThat(planned.status()).as(planned.body()).isEqualTo(201);
        // Leased for an hour by "another instance", so no worker here picks it up.
        ownerTx(ws, j -> j.sql("update replay_jobs set status = 'running', approved_by = requested_by,"
                        + " approved_target_sandbox = true, approved_target_bootstrap = :b, lease_owner = 'x',"
                        + " lease_until = now() + interval '1 hour' where workspace_id = :w")
                .param("b", kafkaBootstrap()).param("w", ws).update());

        Response r = deleteIt(t);

        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(r.body()).contains("replay");
        assertThat(count(ws, "replay_jobs")).isOne();

        ownerTx(ws, j -> j.sql("update replay_jobs set status = 'cancelled', lease_owner = null, lease_until = null"
                + " where workspace_id = :w").param("w", ws).update());
        assertThat(deleteIt(t).status()).isEqualTo(204);
        assertThat(count(ws, "replay_jobs")).isZero();
        assertThat(count(ws, "clusters")).isZero();
    }

    @Test
    void aFailureMidwayLeavesEverythingAsItWas() {
        Tenant t = furnished();
        UUID ws = workspaceId(t.slug());
        List<Long> before = TABLES.stream().map(table -> count(ws, table)).toList();
        long audited = count(ws, "audit_events");
        // Fails on the last statement, after the clusters have been deleted.
        OWNER.sql("create function fail_delete() returns trigger language plpgsql as"
                + " 'begin raise exception ''injected''; end'").update();
        OWNER.sql("create trigger fail_delete before delete on workspaces for each row execute function fail_delete()")
                .update();
        try {
            assertThat(deleteIt(t).status()).isEqualTo(500);
        } finally {
            OWNER.sql("drop trigger fail_delete on workspaces").update();
            OWNER.sql("drop function fail_delete()").update();
        }

        assertThat(TABLES.stream().map(table -> count(ws, table)).toList()).isEqualTo(before);
        assertThat(count(ws, "audit_events")).isEqualTo(audited);
        assertThat(t.owner().get(path(t)).status()).isEqualTo(200);
    }

    @Test
    void theLastWorkspaceWithAnOwnerStays() {
        Tenant t = newTenant();
        UUID ws = workspaceId(t.slug());
        // Every other workspace loses its owner for the length of this test.
        List<Object[]> others = OWNER.sql("select workspace_id, user_id from memberships where role = 'owner'"
                        + " and workspace_id <> :w").param("w", ws)
                .query((rs, i) -> new Object[] {rs.getObject(1), rs.getObject(2)}).list();
        String set = "update memberships set role = :r where workspace_id = :w and user_id = :u";
        others.forEach(o -> OWNER.sql(set).param("r", "admin").param("w", o[0]).param("u", o[1]).update());
        try {
            Response r = deleteIt(t);
            assertThat(r.status()).as(r.body()).isEqualTo(409);
            assertThat(t.owner().get(path(t)).status()).isEqualTo(200);
        } finally {
            others.forEach(o -> OWNER.sql(set).param("r", "owner").param("w", o[0]).param("u", o[1]).update());
        }
    }

    @Test
    void renamingIsForOwnersOnly() {
        Tenant t = newTenant();
        assertThat(userIn(t.slug(), "admin").patch(path(t), "{\"name\":\"no\"}").status()).isEqualTo(403);
        Client key = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        assertThat(key.patch(path(t), "{\"name\":\"no\"}").status()).isEqualTo(403);
        assertThat(t.owner().patch(path(t), "{\"name\":\"yes\"}").status()).isEqualTo(200);
    }
}
