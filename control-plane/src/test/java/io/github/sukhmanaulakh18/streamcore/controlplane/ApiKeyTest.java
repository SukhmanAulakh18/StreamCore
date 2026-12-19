package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Threat T-4: keys are shown once, stored hashed, scoped, expiring and revocable (ADR-0016). */
class ApiKeyTest extends IntegrationTestBase {

    private static String json(Object... kv) {
        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return JSON.writeValueAsString(m);
    }

    @Test
    void theKeyIsShownOnceAndTheDatabaseHoldsNoPlaintext() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Response r = t.owner().post(ws + "/api-keys", json("name", "ci", "role", "operator", "expiresInDays", 30));
        assertThat(r.status()).isEqualTo(201);
        String key = r.json().get("key").asString();
        assertThat(key).matches("sc_[A-Za-z0-9]{8}_[A-Za-z0-9_-]{43}");
        String prefix = r.json().get("prefix").asString();
        assertThat(key).startsWith(prefix + "_");
        String secret = key.substring(12);

        assertThat(t.owner().get(ws + "/api-keys").body()).doesNotContain(secret).doesNotContain(key);
        assertThat(t.owner().get(ws + "/api-keys").json().get("items").get(0).has("key")).isFalse();

        String row = OWNER.sql("select to_jsonb(k)::text from api_keys k where key_id = :k").param("k", prefix.substring(3))
                .query(String.class).single();
        assertThat(row).doesNotContain(secret).doesNotContain(key);
        assertThat(OWNER.sql("select length(secret_hash) from api_keys where key_id = :k").param("k", prefix.substring(3))
                .query(Integer.class).single()).isEqualTo(32);
        // role is a viewer's ceiling for list calls, and a key never exceeds admin
        assertThat(t.owner().post(ws + "/api-keys", json("name", "x", "role", "owner")).status()).isEqualTo(400);
    }

    @Test
    void expiredRevokedAndUnknownKeysAllGetTheSame401() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        String good = apiKey(t.owner(), t.slug(), "viewer");
        Response revokedCreate = t.owner().post(ws + "/api-keys", json("name", "r", "role", "viewer"));
        String revoked = revokedCreate.json().get("key").asString();
        Response expiredCreate = t.owner().post(ws + "/api-keys", json("name", "e", "role", "viewer", "expiresInDays", 1));
        String expired = expiredCreate.json().get("key").asString();

        assertThat(newClient().bearer(good).get(ws + "/clusters").status()).isEqualTo(200);
        assertThat(t.owner().delete(ws + "/api-keys/" + revokedCreate.json().get("id").asString()).status()).isEqualTo(204);
        assertThat(t.owner().delete(ws + "/api-keys/" + revokedCreate.json().get("id").asString()).status()).isEqualTo(204);
        OWNER.sql("update api_keys set expires_at = now() - interval '1 second' where id = :id")
                .param("id", UUID.fromString(expiredCreate.json().get("id").asString())).update();

        String wrongSecret = good.substring(0, 12) + "A".repeat(43);
        Response a = newClient().bearer(revoked).get(ws + "/clusters");
        Response b = newClient().bearer(expired).get(ws + "/clusters");
        Response c = newClient().bearer(wrongSecret).get(ws + "/clusters");
        Response d = newClient().bearer("garbage").get(ws + "/clusters");
        for (Response r : new Response[] {a, b, c, d}) {
            assertThat(r.status()).isEqualTo(401);
            assertThat(r.body()).isEqualTo(a.body());
        }
    }

    @Test
    void lastUsedIsUpdatedAtMostOncePerMinute() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Response created = t.owner().post(ws + "/api-keys", json("name", "u", "role", "viewer"));
        Client key = newClient().bearer(created.json().get("key").asString());
        UUID id = UUID.fromString(created.json().get("id").asString());
        assertThat(created.json().get("lastUsedAt").isNull()).isTrue();

        key.get(ws + "/clusters");
        Instant first = OWNER.sql("select last_used_at from api_keys where id = :id").param("id", id)
                .query((rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant()).single();
        key.get(ws + "/clusters");
        key.get(ws + "/clusters");
        Instant later = OWNER.sql("select last_used_at from api_keys where id = :id").param("id", id)
                .query((rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant()).single();
        assertThat(later).isEqualTo(first);

        OWNER.sql("update api_keys set last_used_at = now() - interval '2 minutes' where id = :id").param("id", id).update();
        key.get(ws + "/clusters");
        Instant after = OWNER.sql("select last_used_at from api_keys where id = :id").param("id", id)
                .query((rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant()).single();
        assertThat(after).isAfter(first.minusSeconds(1));
        assertThat(after).isAfter(Instant.now().minusSeconds(60));
        assertThat(t.owner().get(ws + "/api-keys").json().get("items").get(0).get("lastUsedAt").isNull()).isFalse();
    }

    @Test
    void removingAMemberRevokesTheKeysTheyCreated() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client admin = userIn(t.slug(), "admin");
        String adminKey = apiKey(admin, t.slug(), "operator");
        String ownerKey = apiKey(t.owner(), t.slug(), "operator");
        assertThat(newClient().bearer(adminKey).get(ws + "/clusters").status()).isEqualTo(200);

        assertThat(t.owner().delete(ws + "/members/" + userId(admin.email)).status()).isEqualTo(204);

        assertThat(newClient().bearer(adminKey).get(ws + "/clusters").status()).isEqualTo(401);
        assertThat(newClient().bearer(ownerKey).get(ws + "/clusters").status()).isEqualTo(200);
        assertThat(t.owner().get(ws + "/audit-events?action=api_key.revoked").json().get("items")).hasSize(1);
    }

    @Test
    void listIsPagedNewestFirst() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        for (int i = 0; i < 3; i++) {
            t.owner().post(ws + "/api-keys", json("name", "k" + i, "role", "viewer"));
        }
        Response p1 = t.owner().get(ws + "/api-keys?limit=2");
        assertThat(p1.json().get("items")).hasSize(2);
        assertThat(p1.json().get("items").get(0).get("name").asString()).isEqualTo("k2");
        String cursor = p1.json().get("nextCursor").asString();
        Response p2 = t.owner().get(ws + "/api-keys?limit=2&cursor=" + cursor);
        assertThat(p2.json().get("items")).hasSize(1);
        assertThat(p2.json().get("nextCursor").isNull()).isTrue();
    }
}
