package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Invites, member roles and the owner rules from the contract. */
class InvitesAndMembersTest extends IntegrationTestBase {

    private static String json(String k1, Object v1, String k2, Object v2) {
        return JSON.writeValueAsString(Map.of(k1, v1, k2, v2));
    }

    @Test
    void inviteLifecycleOpenRegistration() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Response created = t.owner().post(ws + "/invites", "{\"role\":\"viewer\",\"note\":\"n\"}");
        assertThat(created.status()).isEqualTo(201);
        String token = created.json().get("token").asString();
        String id = created.json().get("id").asString();

        Response preview = newClient().get("/api/v1/invites/" + token);
        assertThat(preview.status()).isEqualTo(200);
        assertThat(preview.json().get("role").asString()).isEqualTo("viewer");
        assertThat(preview.json().has("note")).isFalse();
        assertThat(preview.json().get("signedIn").asBoolean()).isFalse();
        assertThat(t.owner().get("/api/v1/invites/" + token).json().get("signedIn").asBoolean()).isTrue();
        assertThat(t.owner().get(ws + "/invites").json().get("items")).hasSize(1);
        assertThat(t.owner().get(ws + "/invites").body()).doesNotContain(token);

        Client joiner = signedUp(uniqueEmail());
        Response accept = joiner.post("/api/v1/invites/" + token, null);
        assertThat(accept.status()).isEqualTo(200);
        assertThat(accept.json().get("role").asString()).isEqualTo("viewer");
        assertThat(joiner.post("/api/v1/invites/" + token, null).status()).isEqualTo(404);
        assertThat(newClient().get("/api/v1/invites/" + token).status()).isEqualTo(404);
        assertThat(t.owner().get(ws + "/invites").json().get("items")).isEmpty();

        // already a member: 409 and the invite stays open
        String second = t.owner().post(ws + "/invites", "{\"role\":\"admin\"}").json().get("token").asString();
        assertThat(joiner.post("/api/v1/invites/" + second, null).status()).isEqualTo(409);
        assertThat(newClient().get("/api/v1/invites/" + second).status()).isEqualTo(200);

        assertThat(id).isNotBlank();
    }

    @Test
    void revokedAndExpiredInvitesLookUnknown() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Response a = t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}");
        Response b = t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}");
        assertThat(t.owner().delete(ws + "/invites/" + a.json().get("id").asString()).status()).isEqualTo(204);
        assertThat(t.owner().delete(ws + "/invites/" + a.json().get("id").asString()).status()).isEqualTo(404);
        OWNER.sql("update invites set expires_at = now() - interval '1 second' where id = :id")
                .param("id", UUID.fromString(b.json().get("id").asString())).update();
        Response revoked = newClient().get("/api/v1/invites/" + a.json().get("token").asString());
        Response expired = newClient().get("/api/v1/invites/" + b.json().get("token").asString());
        Response unknown = newClient().get("/api/v1/invites/" + "z".repeat(43));
        for (Response r : new Response[] {revoked, expired, unknown}) {
            assertThat(r.status()).isEqualTo(404);
            assertThat(r.json().get("type")).isEqualTo(unknown.json().get("type"));
            assertThat(r.json().get("detail")).isEqualTo(unknown.json().get("detail"));
        }
        assertThat(signedUp(uniqueEmail()).post("/api/v1/invites/" + b.json().get("token").asString(), null).status())
                .isEqualTo(404);
    }

    @Test
    void atMostFiftyOpenInvitesAndOnlyOwnersInviteOwners() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client admin = userIn(t.slug(), "admin");
        assertThat(admin.post(ws + "/invites", "{\"role\":\"owner\"}").status()).isEqualTo(403);
        assertThat(admin.post(ws + "/invites", "{\"role\":\"admin\"}").status()).isEqualTo(201);
        assertThat(t.owner().post(ws + "/invites", "{\"role\":\"owner\"}").status()).isEqualTo(201);
        for (int i = 2; i < 50; i++) {
            assertThat(t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}").status()).isEqualTo(201);
        }
        assertThat(t.owner().post(ws + "/invites", "{\"role\":\"viewer\"}").status()).isEqualTo(409);
        assertThat(t.owner().post(ws + "/invites", "{\"role\":\"nope\"}").status()).isEqualTo(400);
    }

    @Test
    void loweringACreatorsRoleRevokesTheirApiKeys() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client admin = userIn(t.slug(), "admin");
        String key = apiKey(admin, t.slug(), "admin");
        assertThat(newClient().bearer(key).get(ws + "/clusters").status()).isEqualTo(200);

        String adminId = userId(admin.email).toString();
        assertThat(t.owner().patch(ws + "/members/" + adminId, "{\"role\":\"viewer\"}").status()).isEqualTo(200);

        assertThat(newClient().bearer(key).get(ws + "/clusters").status()).isEqualTo(401);
    }

    @Test
    void ownerRulesAndLastOwner() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client admin = userIn(t.slug(), "admin");
        Client viewer = userIn(t.slug(), "viewer");
        String ownerId = userId(t.owner().email).toString();
        String viewerId = userId(viewer.email).toString();

        assertThat(t.owner().get(ws + "/members").json().get("items")).hasSize(3);
        // only an owner grants owner; an admin cannot touch an owner
        assertThat(admin.patch(ws + "/members/" + viewerId, "{\"role\":\"owner\"}").status()).isEqualTo(403);
        assertThat(admin.patch(ws + "/members/" + ownerId, "{\"role\":\"viewer\"}").status()).isEqualTo(403);
        assertThat(admin.delete(ws + "/members/" + ownerId).status()).isEqualTo(403);
        assertThat(admin.patch(ws + "/members/" + viewerId, "{\"role\":\"operator\"}").json().get("role").asString())
                .isEqualTo("operator");
        // the last owner stays
        assertThat(t.owner().patch(ws + "/members/" + ownerId, "{\"role\":\"admin\"}").status()).isEqualTo(409);
        assertThat(t.owner().delete(ws + "/members/" + ownerId).status()).isEqualTo(409);
        assertThat(t.owner().patch(ws + "/members/" + viewerId, "{\"role\":\"owner\"}").status()).isEqualTo(200);
        assertThat(t.owner().patch(ws + "/members/" + ownerId, "{\"role\":\"admin\"}").status()).isEqualTo(200);
        // the new owner removes the old one, who then gets 404 for the workspace
        assertThat(viewer.delete(ws + "/members/" + ownerId).status()).isEqualTo(204);
        assertThat(t.owner().get(ws).status()).isEqualTo(404);
        assertThat(viewer.patch(ws + "/members/" + UUID.randomUUID(), "{\"role\":\"viewer\"}").status()).isEqualTo(404);
        assertThat(viewer.patch(ws + "/members/" + viewerId, "{\"role\":\"bogus\"}").status()).isEqualTo(400);
    }

    @Test
    void workspacesCreateRenameAndList() {
        Client c = signedUp(uniqueEmail());
        String slug = "w-" + UUID.randomUUID().toString().substring(0, 8);
        Response r = c.post("/api/v1/workspaces", json("slug", slug, "name", "First"));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Location")).isEqualTo("/api/v1/workspaces/" + slug);
        assertThat(c.post("/api/v1/workspaces", json("slug", slug, "name", "Again")).status()).isEqualTo(409);
        for (String bad : new String[] {"ab", "UPPER", "-lead", "has space", "x".repeat(41)}) {
            assertThat(c.post("/api/v1/workspaces", json("slug", bad, "name", "n")).status()).as(bad).isEqualTo(400);
        }
        assertThat(c.patch("/api/v1/workspaces/" + slug, "{\"name\":\"Second\"}").json().get("slug").asString()).isEqualTo(slug);
        assertThat(c.get("/api/v1/workspaces/" + slug).json().get("role").asString()).isEqualTo("owner");
        assertThat(c.get("/api/v1/workspaces").json().get("items")).hasSize(1);
        assertThat(c.get("/api/v1/me").json().get("workspaces")).hasSize(1);
        assertThat(c.get("/api/v1/workspaces?limit=0").status()).isEqualTo(400);
    }
}
