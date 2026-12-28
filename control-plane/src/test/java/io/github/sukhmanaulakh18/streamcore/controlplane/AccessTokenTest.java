package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Personal access tokens (ADR-0024, threat T-22). */
class AccessTokenTest extends ReplayTestBase {

    private static final String LOCAL = "/api/v1/workspaces/local";
    private static final String TOKENS = LOCAL + "/tokens";

    private static Response create(Client session, String slug, String role, Integer days) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", "laptop");
        body.put("role", role);
        if (days != null) {
            body.put("expiresInDays", days);
        }
        return session.post("/api/v1/workspaces/" + slug + "/tokens", JSON.writeValueAsString(body));
    }

    private static JsonNode created(Client session, String role) {
        Response r = create(session, "local", role, null);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private Client token(Client session, String role) {
        return newClient().bearer(created(session, role).get("token").asString());
    }

    private static String id(JsonNode created) {
        return created.get("id").asString();
    }

    private static byte[] sha256(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void createReturnsTheTokenOnceAndNothingElseEverShowsIt() throws Exception {
        Client viewer = userIn("local", "viewer");
        JsonNode body = created(viewer, "viewer");
        String full = body.get("token").asString();
        assertThat(full).matches("sct_[A-Za-z0-9_-]{43}");
        assertThat(body.get("prefix").asString()).isEqualTo(full.substring(0, 12));
        String list = viewer.get(TOKENS).body();
        assertThat(list).contains(id(body)).doesNotContain(full.substring(12)).doesNotContain("\"token\"");
        byte[] stored = ownerTx(workspaceId("local"), j -> j.sql("select token_hash from access_tokens where id = :id")
                .param("id", UUID.fromString(id(body))).query(byte[].class).single());
        assertThat(stored).isEqualTo(sha256(full));
    }

    @Test
    void roleIsCappedAtTheCreatorsAndExpiryIsBounded() {
        Client operator = userIn("local", "operator");
        assertThat(create(operator, "local", "admin", null).status()).isEqualTo(403);
        assertThat(create(operator, "local", "owner", null).status()).isEqualTo(400);
        assertThat(create(operator, "local", "viewer", 366).status()).isEqualTo(400);
        assertThat(create(operator, "local", "viewer", 0).status()).isEqualTo(400);
        Response ok = create(operator, "local", "operator", null);
        assertThat(ok.status()).isEqualTo(201);
        java.time.Instant from = java.time.Instant.parse(ok.json().get("createdAt").asString());
        assertThat(java.time.Instant.parse(ok.json().get("expiresAt").asString()))
                .isEqualTo(from.plus(java.time.Duration.ofDays(30)));
    }

    @Test
    void aDemotedUsersTokenIsCappedAtTheNewRole() {
        Client admin = userIn("local", "admin");
        Client token = token(admin, "admin");
        assertThat(token.get(LOCAL + "/audit-events").status()).isEqualTo(200);
        OWNER.sql("update memberships set role = 'viewer' where user_id = :u").param("u", userId(admin.email)).update();
        assertThat(token.get(LOCAL + "/audit-events").status()).isEqualTo(403);
        assertThat(token.get(LOCAL).status()).isEqualTo(200);
        assertThat(token.get("/api/v1/workspaces").json().get("items").get(0).get("role").asString()).isEqualTo("viewer");
    }

    @Test
    void aRemovedMembersTokenIsRefusedAndStaysRevokedAfterRejoining() {
        Client member = userIn("local", "operator");
        Client token = token(member, "operator");
        assertThat(token.get(LOCAL).status()).isEqualTo(200);
        assertThat(localOwner().delete(LOCAL + "/members/" + userId(member.email)).status()).isEqualTo(204);
        assertThat(token.get(LOCAL).status()).isEqualTo(401);
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'operator')")
                .param("w", workspaceId("local")).param("u", userId(member.email)).update();
        assertThat(token.get(LOCAL).status()).isEqualTo(401);
    }

    @Test
    void anotherWorkspaceIsForbiddenAndTheWorkspaceListShowsOnlyItsOwn() {
        Tenant other = newTenant();
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'viewer')")
                .param("w", workspaceId("local")).param("u", userId(other.owner().email)).update();
        Client token = token(other.owner(), "viewer");
        assertThat(token.get("/api/v1/workspaces/" + other.slug()).status()).isEqualTo(403);
        assertThat(token.get("/api/v1/workspaces/" + other.slug() + "/clusters").status()).isEqualTo(403);
        assertThat(token.get("/api/v1/workspaces/no-such-ws").status()).isEqualTo(403);
        JsonNode items = token.get("/api/v1/workspaces").json().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("workspace").get("slug").asString()).isEqualTo("local");
    }

    @Test
    void expiredRevokedMalformedAndUnknownTokensGetTheSame401() {
        Client viewer = userIn("local", "viewer");
        JsonNode expired = created(viewer, "viewer");
        ownerTx(workspaceId("local"), j -> j.sql("update access_tokens set expires_at = now() - interval '1 second'"
                + " where id = :id").param("id", UUID.fromString(id(expired))).update());
        JsonNode revoked = created(viewer, "viewer");
        assertThat(viewer.delete(TOKENS + "/" + id(revoked)).status()).isEqualTo(204);
        assertThat(viewer.delete(TOKENS + "/" + id(revoked)).status()).isEqualTo(204);
        byte[] random = new byte[32];
        new java.security.SecureRandom().nextBytes(random);
        String unknown = "sct_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        List<String> bad = List.of(expired.get("token").asString(), revoked.get("token").asString(), "sct_", "sct_nope!",
                unknown);
        String detail = null;
        for (String value : bad) {
            limiter.reset();
            Response r = newClient().bearer(value).get(LOCAL);
            assertThat(r.status()).as(value).isEqualTo(401);
            String d = r.json().get("detail").asString();
            assertThat(detail == null || detail.equals(d)).as(value).isTrue();
            detail = d;
        }
    }

    @Test
    void repeatedBadBearerCredentialsFromOneAddressGet429() {
        Response last = null;
        for (int i = 0; i < 40; i++) {
            last = newClient().bearer("sct_guess" + i).get(LOCAL);
        }
        assertThat(last.status()).isEqualTo(429);
        assertThat(last.header("Retry-After")).isNotNull();
        limiter.reset();
    }

    @Test
    void aSessionCookieTogetherWithABearerHeaderIsRefused() {
        Client viewer = userIn("local", "viewer");
        String full = created(viewer, "viewer").get("token").asString();
        Response r = viewer.send("GET", LOCAL, null, Map.of("Authorization", "Bearer " + full));
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    void bearerRequestsNeedNoCsrfTokenAndNeverSetCookies() {
        Client admin = userIn("local", "admin");
        Client token = token(admin, "admin");
        Response read = token.get(LOCAL);
        assertThat(read.headers("Set-Cookie")).isEmpty();
        Response write = token.post(LOCAL + "/clusters", "{\"name\":\"bearer-" + UUID.randomUUID() + "\",\"bootstrapServers\":\"localhost:9092\"}");
        assertThat(write.status()).as(write.body()).isEqualTo(201);
        assertThat(write.headers("Set-Cookie")).isEmpty();
        Response refused = newClient().bearer("sct_nope").get(LOCAL);
        assertThat(refused.headers("Set-Cookie")).isEmpty();
    }

    @Test
    void tokensCannotUseAccountTokenKeyOrMembershipEndpoints() {
        Client owner = localOwner();
        Client admin = userIn("local", "admin");
        Client token = token(admin, "admin");
        String member = "/members/" + userId(admin.email);
        List<String[]> refused = List.of(
                new String[] {"GET", "/api/v1/me", null},
                new String[] {"POST", "/api/v1/auth/logout", null},
                new String[] {"POST", "/api/v1/auth/password", "{}"},
                new String[] {"POST", "/api/v1/auth/register", "{}"},
                new String[] {"POST", "/api/v1/auth/login", "{}"},
                new String[] {"POST", "/api/v1/workspaces", "{}"},
                new String[] {"POST", "/api/v1/invites/" + "x".repeat(30), null},
                new String[] {"GET", TOKENS, null},
                new String[] {"POST", TOKENS, "{\"name\":\"x\",\"role\":\"viewer\"}"},
                new String[] {"DELETE", TOKENS + "/" + UUID.randomUUID(), null},
                new String[] {"POST", LOCAL + "/api-keys", "{\"name\":\"x\",\"role\":\"admin\"}"},
                new String[] {"POST", LOCAL + "/invites", "{\"role\":\"admin\"}"},
                new String[] {"GET", LOCAL + "/invites", null},
                new String[] {"DELETE", LOCAL + "/invites/" + UUID.randomUUID(), null},
                new String[] {"PATCH", LOCAL + member, "{\"role\":\"viewer\"}"},
                new String[] {"DELETE", LOCAL + member, null});
        for (String[] op : refused) {
            Response r = token.send(op[0], op[1], op[2]);
            assertThat(r.status()).as(op[0] + " " + op[1] + " " + r.body()).isEqualTo(403);
        }
        assertThat(owner.get(TOKENS).status()).isEqualTo(200);
    }

    @Test
    void aTokenCannotMakeAProductionClusterLookLikeASandbox() {
        cleanClusters();
        String sandbox = registerSandboxKafka();
        String production = registerKafka();
        Client token = token(userIn("local", "admin"), "admin");
        String body = JSON.writeValueAsString(Map.of(
                "name", "x-" + UUID.randomUUID(), "bootstrapServers", kafkaBootstrap(), "isSandbox", true));
        assertThat(token.post(CLUSTERS, body).status()).isEqualTo(403);
        assertThat(token.patch(clusterPath(production), "{\"isSandbox\":true}").status()).isEqualTo(403);
        assertThat(token.patch(clusterPath(sandbox), "{\"bootstrapServers\":\"localhost:1\"}").status()).isEqualTo(403);
        Response rename = token.patch(clusterPath(sandbox), "{\"name\":\"renamed-" + UUID.randomUUID() + "\"}");
        assertThat(rename.status()).as(rename.body()).isEqualTo(200);
    }

    @Test
    void aTokenMayPlanAProductionReplayButNeverApproveIt() {
        cleanClusters();
        String source = newTopic("pat-src", 1);
        String sandboxTarget = newTopic("pat-sbx", 1);
        String productionTarget = newTopic("pat-prod", 1);
        KafkaFixture.produce(source, java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> KafkaFixture.Rec.of("k" + i, "v" + i)).toList());
        String sandbox = registerSandboxKafka();
        String production = registerKafka();
        Client admin = userIn("local", "admin");
        Client token = token(admin, "admin");

        String prod = planned(token, body(sandbox, source, 0, 4, null, production, productionTarget, null));
        String approve = REPLAYS + "/" + prod + "/approve";
        Response refused = token.post(approve, "{\"confirmTopic\":\"" + productionTarget + "\"}");
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("access token");
        assertThat(job(prod).get("status").asString()).isEqualTo("planned");
        // Regression: an admin workspace API key could approve a production replay with confirmTopic.
        Response byKey = newClient().bearer(apiKey(admin, "local", "admin")).post(approve,
                "{\"confirmTopic\":\"" + productionTarget + "\"}");
        assertThat(byKey.status()).isEqualTo(403);
        assertThat(byKey.body()).contains("API key");
        assertThat(job(prod).get("status").asString()).isEqualTo("planned");

        String sbx = planned(token, body(sandbox, source, 0, 4, null, sandbox, sandboxTarget, null));
        Response ok = token.post(REPLAYS + "/" + sbx + "/approve", "{}");
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(ok.json().get("approvedBy").get("email").asString()).isEqualTo(admin.email);
    }

    @Test
    void lastUsedIsWrittenAtMostOnceAMinute() {
        Client viewer = userIn("local", "viewer");
        JsonNode body = created(viewer, "viewer");
        Client token = newClient().bearer(body.get("token").asString());
        assertThat(token.get(LOCAL).status()).isEqualTo(200);
        String first = lastUsed(id(body));
        assertThat(first).isNotNull();
        assertThat(token.get(LOCAL).status()).isEqualTo(200);
        assertThat(lastUsed(id(body))).isEqualTo(first);
        ownerTx(workspaceId("local"), j -> j.sql("update access_tokens set last_used_at = now() - interval '2 minutes'"
                + " where id = :id").param("id", UUID.fromString(id(body))).update());
        String old = lastUsed(id(body));
        assertThat(token.get(LOCAL).status()).isEqualTo(200);
        assertThat(lastUsed(id(body))).isGreaterThan(old);
    }

    private static String lastUsed(String id) {
        return ownerTx(workspaceId("local"), j -> j.sql("select last_used_at::text from access_tokens where id = :id")
                .param("id", UUID.fromString(id)).query(String.class).single());
    }

    @Test
    void creationFirstUseAndRevocationAreAuditedWithoutTheSecretOrHash() throws Exception {
        Client admin = userIn("local", "admin");
        JsonNode body = created(admin, "admin");
        String full = body.get("token").asString();
        Client token = newClient().bearer(full);
        token.post(LOCAL + "/clusters", "{\"name\":\"audited-" + UUID.randomUUID() + "\",\"bootstrapServers\":\"localhost:9092\"}");
        token.get(LOCAL);
        assertThat(admin.delete(TOKENS + "/" + id(body)).status()).isEqualTo(204);
        String prefix = body.get("prefix").asString();
        List<String> actions = ownerTx(workspaceId("local"), j -> j.sql(
                        "select action from audit_events where target = :t order by id")
                .param("t", prefix).query(String.class).list());
        assertThat(actions).containsExactly("access_token.created", "access_token.first_used", "access_token.revoked");
        long asToken = ownerTx(workspaceId("local"), j -> j.sql("select count(*) from audit_events"
                        + " where actor_type = 'access_token' and actor_id = :id")
                .param("id", UUID.fromString(id(body))).query(Long.class).single());
        assertThat(asToken).isGreaterThanOrEqualTo(2);
        String everything = ownerTx(workspaceId("local"), j -> j.sql(
                "select string_agg(a::text, '') from audit_events a").query(String.class).single());
        assertThat(everything).doesNotContain(full.substring(12)).doesNotContain(HexFormat.of().formatHex(sha256(full)));
    }

    @Test
    void adminsMayListAndRevokeOthersTokensAndMembersMayNot() {
        Client viewer = userIn("local", "viewer");
        Client other = userIn("local", "operator");
        Client admin = userIn("local", "admin");
        String id = id(created(viewer, "viewer"));
        assertThat(other.get(TOKENS).body()).doesNotContain(id);
        assertThat(other.get(TOKENS + "?scope=all").status()).isEqualTo(403);
        assertThat(other.delete(TOKENS + "/" + id).status()).isEqualTo(404);
        assertThat(admin.get(TOKENS + "?scope=all&limit=200").body()).contains(id);
        assertThat(admin.delete(TOKENS + "/" + id).status()).isEqualTo(204);
    }

    @Test
    void tokenRowsAreHiddenWithoutAWorkspaceSetting() {
        created(userIn("local", "viewer"), "viewer");
        assertThat(appCount(null, "select count(*) from access_tokens", null)).isZero();
        assertThat(appCount(workspaceId("local"), "select count(*) from access_tokens", null)).isPositive();
        assertThat(appCount(UUID.randomUUID(), "select count(*) from access_tokens", null)).isZero();
    }

    @Test
    void changingThePasswordRevokesAllOfTheUsersTokensInEveryWorkspace() {
        Tenant other = newTenant();
        Client user = userIn("local", "operator");
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'viewer')")
                .param("w", workspaceId(other.slug())).param("u", userId(user.email)).update();
        JsonNode first = created(user, "operator");
        JsonNode second = created(user, "viewer");
        Response third = create(user, other.slug(), "viewer", null);
        assertThat(third.status()).as(third.body()).isEqualTo(201);
        Client a = newClient().bearer(first.get("token").asString());
        Client b = newClient().bearer(second.get("token").asString());
        Client c = newClient().bearer(third.json().get("token").asString());
        Client bystander = token(userIn("local", "viewer"), "viewer");
        assertThat(a.get(LOCAL).status()).isEqualTo(200);
        assertThat(c.get("/api/v1/workspaces/" + other.slug()).status()).isEqualTo(200);

        assertThat(user.post("/api/v1/auth/password", JSON.writeValueAsString(java.util.Map.of(
                "currentPassword", USER_PASSWORD, "newPassword", "another-long-password-2"))).status()).isEqualTo(204);

        assertThat(a.get(LOCAL).status()).isEqualTo(401);
        assertThat(b.get(LOCAL).status()).isEqualTo(401);
        assertThat(c.get("/api/v1/workspaces/" + other.slug()).status()).isEqualTo(401);
        assertThat(bystander.get(LOCAL).status()).isEqualTo(200);
        assertThat(user.get("/api/v1/me").status()).isEqualTo(200);

        UUID id = userId(user.email);
        assertThat(revocationAudits(workspaceId("local"), id)).singleElement().asString()
                .contains("password_changed", first.get("prefix").asString(), second.get("prefix").asString())
                .doesNotContain(first.get("token").asString().substring(12));
        assertThat(revocationAudits(workspaceId(other.slug()), id)).singleElement().asString()
                .contains("password_changed", third.json().get("prefix").asString());
    }

    private static List<String> revocationAudits(UUID workspace, UUID userId) {
        return ownerTx(workspace, j -> j.sql("select details::text from audit_events where workspace_id = :ws"
                        + " and action = 'access_token.revoked' and target = :t")
                .param("ws", workspace).param("t", userId.toString()).query(String.class).list());
    }

}
