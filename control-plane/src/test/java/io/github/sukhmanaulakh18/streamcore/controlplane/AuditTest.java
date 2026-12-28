package io.github.sukhmanaulakh18.streamcore.controlplane;

import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Function;
import java.util.Map;
import java.util.HashMap;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Threat T-13: the audit log records security-relevant actions, is append-only and hash-chained (ADR-0018). */
class AuditTest extends IntegrationTestBase {

    private List<String> actions(Client c, String ws) {
        return c.get("/api/v1/workspaces/" + ws + "/audit-events?limit=200").json().get("items")
                .valueStream().map(e -> e.get("action").asString()).toList();
    }

    @Test
    void actionsAreRecordedWithTheRightActorAndNoSecrets() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client owner = t.owner();
        String cluster = owner.post(ws + "/clusters", "{\"name\":\"a\",\"bootstrapServers\":\"localhost:9092\"}").json().get("id").asString();
        owner.patch(ws + "/clusters/" + cluster, "{\"name\":\"b\"}");
        owner.post(ws + "/clusters/" + cluster + "/test-connection", null);
        String key = apiKey(owner, t.slug(), "admin");
        Client viaKey = newClient().bearer(key);
        viaKey.delete(ws + "/clusters/" + cluster);
        String invite = owner.post(ws + "/invites", "{\"role\":\"viewer\"}").json().get("token").asString();

        List<String> actions = actions(owner, t.slug());
        assertThat(actions).contains("workspace.created", "cluster.created", "cluster.updated",
                "cluster.connection_tested", "cluster.deleted", "api_key.created", "invite.created");

        JsonNode deleted = owner.get(ws + "/audit-events?action=cluster.deleted").json().get("items").get(0);
        assertThat(deleted.get("actorType").asString()).isEqualTo("api_key");
        assertThat(deleted.get("actorLabel").asString()).isEqualTo(key.substring(0, 11));
        JsonNode created = owner.get(ws + "/audit-events?action=cluster.created").json().get("items").get(0);
        assertThat(created.get("actorType").asString()).isEqualTo("user");
        assertThat(created.get("actorLabel").asString()).isEqualTo(owner.email);
        assertThat(created.get("actorId").asString()).isEqualTo(userId(owner.email).toString());

        String all = owner.get(ws + "/audit-events?limit=200").body();
        assertThat(all).doesNotContain(key).doesNotContain(key.substring(12)).doesNotContain(invite).doesNotContain(USER_PASSWORD);

        // verification passes, and pages are newest first with a cursor
        JsonNode v = owner.post(ws + "/audit-events/verification", null).json();
        assertThat(v.get("ok").asBoolean()).isTrue();
        assertThat(v.get("checked").asLong()).isGreaterThanOrEqualTo(7);
        assertThat(v.get("firstBrokenId").isNull()).isTrue();
        Response p1 = owner.get(ws + "/audit-events?limit=2");
        assertThat(p1.json().get("items")).hasSize(2);
        assertThat(p1.json().get("items").get(0).get("id").asLong()).isGreaterThan(p1.json().get("items").get(1).get("id").asLong());
        assertThat(owner.get(ws + "/audit-events?limit=2&cursor=" + p1.json().get("nextCursor").asString()).status()).isEqualTo(200);
    }

    @Test
    void loginRegistrationAndFailedLoginsGoToTheGlobalChain() {
        String email = uniqueEmail();
        signedUp(email);
        newClient().login(email, "wrong-password-123");
        Client c = newClient();
        c.login(email, USER_PASSWORD);
        c.post("/api/v1/auth/logout", null);
        List<String> global = ownerGlobal("select action || '|' || actor_label || '|' || details::text from audit_events"
                + " where chain = 'global' and actor_label = '" + email + "' order by id");
        assertThat(global).hasSize(4);
        assertThat(global.get(0)).startsWith("auth.registered|" + email);
        assertThat(global.get(1)).startsWith("auth.login_failed|" + email).contains("\"ip\"").doesNotContain("wrong-password");
        assertThat(global.get(2)).startsWith("auth.login|" + email);
        assertThat(global.get(3)).startsWith("auth.logout|" + email);
    }

    private static List<String> ownerGlobal(String sql) {
        return OWNER_GLOBAL.apply(sql);
    }

    private static final java.util.function.Function<String, List<String>> OWNER_GLOBAL = sql -> {
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(OWNER_DS));
        return tx.execute(s -> {
            OWNER.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return OWNER.sql(sql).query(String.class).list();
        });
    };

    @Test
    void theApplicationRoleCannotUpdateDeleteOrTruncate() {
        Tenant t = newTenant();
        UUID id = workspaceId(t.slug());
        for (String sql : List.of("update audit_events set action = 'x'", "delete from audit_events", "truncate audit_events")) {
            assertThatThrownBy(() -> appTx(id, j -> j.sql(sql).update())).as(sql).hasMessageContaining("permission denied");
        }
    }

    /**
     * FORCE ROW LEVEL SECURITY makes even the owner's UPDATE and DELETE match no rows. To act like an owner who
     * tampers on purpose, the tests lift it for a moment (and, where needed, the trigger too).
     */
    private static void tamper(boolean disableTrigger, Runnable edit) {
        OWNER.sql("alter table audit_events no force row level security").update();
        if (disableTrigger) {
            OWNER.sql("alter table audit_events disable trigger audit_events_no_row_change").update();
        }
        try {
            edit.run();
        } finally {
            if (disableTrigger) {
                OWNER.sql("alter table audit_events enable trigger audit_events_no_row_change").update();
            }
            OWNER.sql("alter table audit_events force row level security").update();
        }
    }

    @Test
    void theTriggerRejectsUpdateDeleteAndTruncateEvenForTheOwner() {
        Tenant t = newTenant();
        UUID id = workspaceId(t.slug());
        tamper(false, () -> {
            assertThatThrownBy(() -> OWNER.sql("update audit_events set action = 'x' where workspace_id = :w")
                    .param("w", id).update()).hasMessageContaining("append-only");
            assertThatThrownBy(() -> OWNER.sql("delete from audit_events where workspace_id = :w")
                    .param("w", id).update()).hasMessageContaining("append-only");
            assertThatThrownBy(() -> OWNER.sql("truncate audit_events").update()).hasMessageContaining("append-only");
        });
        long remaining = ownerTx(id, j -> j.sql("select count(*) from audit_events where workspace_id = :w").param("w", id)
                .query(Long.class).single());
        assertThat(remaining).isGreaterThan(0L);
    }

    @Test
    void anEditMadeAsTheOwnerWithTheTriggerDisabledIsFoundByVerification() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        UUID id = workspaceId(t.slug());
        for (int i = 0; i < 4; i++) {
            t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}");
        }
        assertThat(t.owner().post(ws + "/audit-events/verification", null).json().get("ok").asBoolean()).isTrue();
        long victim = ownerTx(id, j -> j.sql("select id from audit_events where workspace_id = :w and action = 'invite.created'"
                + " order by id limit 1 offset 2").param("w", id).query(Long.class).single());

        tamper(true, () -> OWNER.sql("update audit_events set actor_label = 'someone-else' where id = :id")
                .param("id", victim).update());
        JsonNode v = t.owner().post(ws + "/audit-events/verification", null).json();
        assertThat(v.get("ok").asBoolean()).isFalse();
        assertThat(v.get("firstBrokenId").asLong()).isEqualTo(victim);
    }

    @Test
    void aDeletedRowBreaksTheChainAtTheNextRow() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        UUID id = workspaceId(t.slug());
        for (int i = 0; i < 3; i++) {
            t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}");
        }
        List<Long> ids = ownerTx(id, j -> j.sql("select id from audit_events where workspace_id = :w order by id").param("w", id)
                .query(Long.class).list());
        tamper(true, () -> OWNER.sql("delete from audit_events where id = :id").param("id", ids.get(1)).update());
        assertThat(t.owner().post(ws + "/audit-events/verification", null).json().get("firstBrokenId").asLong())
                .isEqualTo(ids.get(2));
    }

    @Autowired
    private AuditLog auditLog;

    @Autowired
    private WorkspaceTx workspaceTx;

    private void record(UUID ws, String action, String target) {
        workspaceTx.inWorkspace(ws, () -> {
            auditLog.append(ws, AuditActor.system("test"), action, target, Map.of());
            return null;
        });
    }

    private JsonNode events(Client c, String slug, String query) {
        Response r = c.get("/api/v1/workspaces/" + slug + "/audit-events?limit=200" + query);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("items");
    }

    @Test
    void theActionFilterMatchesAnActionAndEverythingBelowIt() {
        Tenant t = newTenant();
        UUID ws = workspaceId(t.slug());
        for (String action : List.of("replay.planned", "replay.approved", "replay", "replays.planned", "replay_x.y",
                "replay-worker.z", "xreplay.planned")) {
            record(ws, action, null);
        }
        Function<String, List<String>> matching = filter -> events(t.owner(), t.slug(), "&action=" + filter)
                .valueStream().map(e -> e.get("action").asString()).toList();

        for (String filter : List.of("replay", "replay.", "replay.*")) {
            assertThat(matching.apply(filter)).as(filter)
                    .containsExactlyInAnyOrder("replay", "replay.planned", "replay.approved");
        }
        assertThat(matching.apply("replay.planned")).containsExactly("replay.planned");
        assertThat(matching.apply("replay.plan")).isEmpty();
        // Wildcards and quotes are just characters.
        assertThat(matching.apply("re%25")).isEmpty();
        assertThat(matching.apply("replay%27%20or%20%271%27=%271")).isEmpty();
    }

    @Test
    void targetsAreNamedFromThisWorkspaceOnly() {
        Tenant a = newTenant();
        Tenant b = newTenant();
        String base = "/api/v1/workspaces/" + a.slug();
        UUID ws = workspaceId(a.slug());
        String cluster = a.owner()
                .post(base + "/clusters", "{\"name\":\"mine\",\"bootstrapServers\":\"localhost:9092\"}")
                .json().get("id").asString();
        String foreign = b.owner()
                .post("/api/v1/workspaces/" + b.slug() + "/clusters",
                        "{\"name\":\"theirs-secret\",\"bootstrapServers\":\"localhost:9092\"}")
                .json().get("id").asString();
        String key = apiKey(a.owner(), a.slug(), "viewer");
        String invite = a.owner().post(base + "/invites", "{\"role\":\"viewer\"}").json().get("id").asString();
        String owner = userId(a.owner().email).toString();
        String outsider = userId(b.owner().email).toString();

        record(ws, "cluster.updated", foreign);
        record(ws, "member.role_changed", outsider);
        record(ws, "member.role_changed", owner);
        record(ws, "topic.created", "orders");
        // One of each other kind, so that every lookup runs.
        for (String action : List.of("replay.planned", "lab.run_started", "diagnostics.started", "webhook.created",
                "scim.group_created")) {
            record(ws, action, UUID.randomUUID().toString());
        }
        record(ws, "access_token.revoked", "sct_gone");

        Map<String, String> labels = new HashMap<>();
        events(a.owner(), a.slug(), "").valueStream().forEach(e -> labels.put(
                e.get("action").asString() + " " + e.get("target").asString(""),
                e.get("targetLabel").isNull() ? null : e.get("targetLabel").asString()));

        assertThat(labels).containsEntry("cluster.created " + cluster, "mine")
                .containsEntry("cluster.updated " + foreign, "deleted")
                .containsEntry("member.role_changed " + owner, a.owner().email)
                .containsEntry("member.role_changed " + outsider, "no longer a member")
                .containsEntry("api_key.created " + key.substring(0, 11), "k-viewer")
                .containsEntry("invite.created " + invite, "viewer invite")
                .containsEntry("topic.created orders", null)
                .containsEntry("access_token.revoked sct_gone", "deleted");
        assertThat(labels.entrySet().stream()
                .filter(e -> e.getKey().matches("(replay|lab|diagnostics|webhook|scim)\\..*"))
                .map(Map.Entry::getValue)).hasSize(5).containsOnly("deleted");
        assertThat(events(a.owner(), a.slug(), "").toString()).doesNotContain("theirs-secret")
                .doesNotContain(b.owner().email);

        a.owner().delete(base + "/clusters/" + cluster);
        assertThat(events(a.owner(), a.slug(), "&action=cluster.created").get(0).get("targetLabel").asString())
                .isEqualTo("deleted");
        // The labels are read-time only: the chain still verifies.
        assertThat(a.owner().post(base + "/audit-events/verification", null).json().get("ok").asBoolean()).isTrue();
    }

    @Test
    void theJoiningUserIsTheActorOfTheirOwnJoin() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        String first = t.owner().post(base + "/invites", "{\"role\":\"viewer\"}").json().get("token").asString();
        Client existing = signedUp(uniqueEmail());
        assertThat(existing.post("/api/v1/invites/" + first, null).status()).isEqualTo(200);
        String second = t.owner().post(base + "/invites", "{\"role\":\"viewer\"}").json().get("token").asString();
        String email = uniqueEmail();
        Response registered = newClient().post("/api/v1/auth/register", "{\"email\":\"" + email
                + "\",\"displayName\":\"New\",\"password\":\"" + USER_PASSWORD + "\",\"inviteToken\":\"" + second + "\"}");
        assertThat(registered.status()).as(registered.body()).isEqualTo(201);

        for (String joiner : List.of(existing.email, email)) {
            for (String action : List.of("invite.accepted", "member.joined")) {
                assertThat(events(t.owner(), t.slug(), "&action=" + action).valueStream()
                        .filter(e -> e.get("details").get("email").asString().equals(joiner)))
                        .singleElement()
                        .satisfies(e -> {
                            assertThat(e.get("actorType").asString()).isEqualTo("user");
                            assertThat(e.get("actorId").asString()).isEqualTo(userId(joiner).toString());
                            assertThat(e.get("actorLabel").asString()).isEqualTo(joiner);
                        });
            }
        }
    }
}
