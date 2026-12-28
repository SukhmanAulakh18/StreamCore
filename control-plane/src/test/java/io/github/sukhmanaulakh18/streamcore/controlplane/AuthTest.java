package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Sessions, CSRF, login and password rules (ADR-0016; threats T-7 and credential stuffing). */
class AuthTest extends IntegrationTestBase {

    private static String json(Object... kv) {
        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return JSON.writeValueAsString(m);
    }

    private Client loggedIn(String email) {
        signedUp(email);
        Client c = newClient();
        assertThat(c.login(email, USER_PASSWORD).status()).isEqualTo(200);
        return c;
    }

    private static String setCookie(Response r, String name) {
        return r.headers("Set-Cookie").stream().filter(h -> h.startsWith(name + "=")).findFirst().orElseThrow();
    }

    @Test
    void sessionCookieIsHttpOnlyLaxAndSecureAndXsrfCookieIsReadableByScript() {
        String email = uniqueEmail();
        signedUp(email);
        Response r = newClient().login(email, USER_PASSWORD);
        String session = setCookie(r, "SC_SESSION");
        assertThat(session).contains("HttpOnly").contains("SameSite=Lax").contains("Secure").contains("Path=/");
        String xsrf = setCookie(r, "XSRF-TOKEN");
        assertThat(xsrf).doesNotContain("HttpOnly").contains("SameSite=Lax").contains("Path=/");
        assertThat(r.json().get("user").get("email").asString()).isEqualTo(email);
        assertThat(r.header("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void getMeIssuesTheXsrfCookieEvenWhenNotSignedIn() {
        Client c = newClient();
        Response r = c.get("/api/v1/me");
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        assertThat(c.cookie("XSRF-TOKEN")).isNotBlank();
    }

    @Test
    void loginRotatesTheSessionIdAndTheOldIdStopsWorking() {
        String email = uniqueEmail();
        Client c = loggedIn(email);
        String first = c.cookie("SC_SESSION");
        assertThat(c.get("/api/v1/me").status()).isEqualTo(200);

        assertThat(c.login(email, USER_PASSWORD).status()).isEqualTo(200);
        String second = c.cookie("SC_SESSION");
        assertThat(second).isNotEqualTo(first);

        Client old = newClient();
        old.setCookie("SC_SESSION", first);
        assertThat(old.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(c.get("/api/v1/me").status()).isEqualTo(200);
    }

    @Test
    void logoutDeletesTheSession() {
        Client c = loggedIn(uniqueEmail());
        String cookie = c.cookie("SC_SESSION");
        assertThat(c.post("/api/v1/auth/logout", null).status()).isEqualTo(204);
        Client old = newClient();
        old.setCookie("SC_SESSION", cookie);
        assertThat(old.get("/api/v1/me").status()).isEqualTo(401);
        String sessionId = new String(java.util.Base64.getDecoder().decode(cookie));
        assertThat(OWNER.sql("select count(*) from spring_session where session_id = :s")
                .param("s", sessionId).query(Long.class).single()).isZero();
    }

    @Test
    void passwordChangeEndsOtherSessionsButNotTheCurrentOne() {
        String email = uniqueEmail();
        Client one = loggedIn(email);
        Client two = newClient();
        two.login(email, USER_PASSWORD);

        Response wrong = one.post("/api/v1/auth/password", json("currentPassword", "not-the-password", "newPassword", "another-long-password-2"));
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.json().get("errors").get(0).get("field").asString()).isEqualTo("currentPassword");
        assertThat(two.get("/api/v1/me").status()).isEqualTo(200);

        Response weak = one.post("/api/v1/auth/password", json("currentPassword", USER_PASSWORD, "newPassword", "1q2w3e4r5t6y"));
        assertThat(weak.status()).isEqualTo(400);
        assertThat(weak.json().get("errors").get(0).get("field").asString()).isEqualTo("newPassword");

        assertThat(one.post("/api/v1/auth/password", json("currentPassword", USER_PASSWORD, "newPassword", "another-long-password-2")).status())
                .isEqualTo(204);
        assertThat(one.get("/api/v1/me").status()).isEqualTo(200);
        assertThat(two.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(newClient().login(email, USER_PASSWORD).status()).isEqualTo(401);
        assertThat(newClient().login(email, "another-long-password-2").status()).isEqualTo(200);
    }

    @Test
    void parallelWrongPasswordLoginsNeverExceedTheFailureLimit() throws Exception {
        String email = uniqueEmail();
        signedUp(email);
        int n = 50;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        try {
            List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    Client c = newClient();
                    go.await();
                    return c.login(email, "wrong-password-123").status();
                }));
            }
            go.countDown();
            int verified = 0;
            for (java.util.concurrent.Future<Integer> f : results) {
                if (f.get() == 401) {
                    verified++;
                }
            }
            assertThat(verified).isLessThanOrEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void wrongCurrentPasswordCountsTowardTheLoginRateLimit() {
        String email = uniqueEmail();
        Client c = loggedIn(email);
        for (int i = 0; i < 5; i++) {
            assertThat(c.post("/api/v1/auth/password", json("currentPassword", "nope-nope-nope-1", "newPassword", "another-long-password-2")).status())
                    .isEqualTo(400);
        }
        assertThat(c.post("/api/v1/auth/password", json("currentPassword", USER_PASSWORD, "newPassword", "another-long-password-2")).status())
                .isEqualTo(429);
        assertThat(newClient().login(email, USER_PASSWORD).status()).isEqualTo(429);
    }

    @Test
    void sessionPastItsAbsoluteLifetimeOrIdleTimeIsRejected() {
        Client old = loggedIn(uniqueEmail());
        OWNER.sql("update spring_session set creation_time = creation_time - :d where principal_name = :u")
                .param("d", 8L * 24 * 3600 * 1000).param("u", userId(old.email).toString()).update();
        assertThat(old.get("/api/v1/me").status()).as("absolute 7 days").isEqualTo(401);

        Client idle = loggedIn(uniqueEmail());
        assertThat(idle.get("/api/v1/me").status()).isEqualTo(200);
        OWNER.sql("update spring_session set last_access_time = 1, expiry_time = 2 where principal_name = :u")
                .param("u", userId(idle.email).toString()).update();
        assertThat(idle.get("/api/v1/me").status()).as("idle 12 h").isEqualTo(401);
    }

    @Test
    void cookieAuthenticatedMutationsNeedTheCsrfHeader() {
        Tenant t = newTenant();
        Client c = t.owner();
        String ws = "/api/v1/workspaces/" + t.slug();
        c.csrf = false;
        for (Response r : List.of(
                c.post("/api/v1/workspaces", json("slug", "csrf-" + t.slug(), "name", "x")),
                c.patch(ws, json("name", "renamed")),
                c.delete(ws + "/invites/00000000-0000-4000-8000-000000000001"),
                c.post("/api/v1/auth/logout", null))) {
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        }
        assertThat(c.get(ws).status()).isEqualTo(200);

        Response wrongToken = c.send("PATCH", ws, json("name", "renamed"), Map.of("X-XSRF-TOKEN", "wrong"));
        assertThat(wrongToken.status()).isEqualTo(403);

        c.csrf = true;
        assertThat(c.post("/api/v1/workspaces", json("slug", "csrf-" + t.slug(), "name", "x")).status()).isEqualTo(201);
        assertThat(c.patch(ws, json("name", "renamed")).status()).isEqualTo(200);
        assertThat(c.delete(ws + "/invites/00000000-0000-4000-8000-000000000001").status()).isEqualTo(404);
    }

    @Test
    void bearerKeysNeedNoCsrfTokenAndNeverFallBackToTheCookie() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client key = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        assertThat(key.post(ws + "/clusters", "{\"name\":\"key-" + UUID.randomUUID() + "\",\"bootstrapServers\":\"localhost:9092\"}").status()).isEqualTo(201);

        // a bad key with a valid session cookie is still 401: the cookie is not considered
        Client mixed = newClient().bearer("sc_AAAAAAAA_" + "A".repeat(43));
        assertThat(mixed.get(ws).status()).isEqualTo(401);
        Response r = t.owner().send("GET", ws, null, Map.of("Authorization", "Bearer sc_AAAAAAAA_" + "A".repeat(43)));
        assertThat(r.status()).isEqualTo(401);
    }

    @Test
    void loginFailuresAreIndistinguishableAndRateLimited() {
        String email = uniqueEmail();
        signedUp(email);
        Response wrong = newClient().login(email, "wrong-password-123");
        Response unknown = newClient().login("nobody-" + email, "wrong-password-123");
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.body()).isEqualTo(unknown.body());
        assertThat(wrong.header("Content-Type")).startsWith("application/problem+json");

        for (int i = 0; i < 3; i++) {
            newClient().login(email, "wrong-password-123");
        }
        Response blocked = newClient().login(email, USER_PASSWORD);
        assertThat(blocked.status()).isEqualTo(429);
        assertThat(Integer.parseInt(blocked.header("Retry-After"))).isBetween(1, 900);
        assertThat(blocked.header("Content-Type")).startsWith("application/problem+json");
    }

    @Test
    void registrationRejectsCommonShortAndLongPasswordsAndDuplicateEmails() {
        for (String password : List.of("1q2w3e4r5t6y", "1Q2W3E4R5T6Y", "short", "x".repeat(129))) {
            Response r = newClient().post("/api/v1/auth/register",
                    json("email", uniqueEmail(), "password", password, "displayName", "A"));
            assertThat(r.status()).as(password).isEqualTo(400);
            assertThat(r.json().get("errors").get(0).get("field").asString()).isEqualTo("password");
        }
        String email = uniqueEmail();
        Response ok = newClient().post("/api/v1/auth/register",
                json("email", email.toUpperCase(), "password", USER_PASSWORD, "displayName", "A"));
        assertThat(ok.status()).isEqualTo(201);
        assertThat(ok.json().get("user").get("email").asString()).isEqualTo(email);
        assertThat(OWNER.sql("select password_hash from users where email = :e").param("e", email).query(String.class).single())
                .startsWith("$argon2id$");
        assertThat(newClient().post("/api/v1/auth/register",
                json("email", email, "password", USER_PASSWORD, "displayName", "A")).status()).isEqualTo(409);
        assertThat(newClient().post("/api/v1/auth/register",
                json("email", "not-an-email", "password", USER_PASSWORD, "displayName", "A")).status()).isEqualTo(400);
    }

    @Test
    void anApiKeyCannotUseSessionOnlyOperations() {
        Tenant t = newTenant();
        Client key = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        assertThat(key.post("/api/v1/workspaces", json("slug", "viakey-" + t.slug(), "name", "x")).status()).isEqualTo(403);
        assertThat(key.post("/api/v1/auth/logout", null).status()).isEqualTo(403);
        assertThat(key.post("/api/v1/workspaces/" + t.slug() + "/api-keys", json("name", "k", "role", "viewer")).status()).isEqualTo(403);
        assertThat(key.post("/api/v1/auth/password", json("currentPassword", "x", "newPassword", "y")).status()).isEqualTo(403);
        assertThat(key.post("/api/v1/invites/" + "x".repeat(30), null).status()).isEqualTo(403);
        assertThat(key.get("/api/v1/me").status()).isEqualTo(401);
    }

    @Test
    void anAdminApiKeyCannotListOrRevokeApiKeys() {
        Tenant t = newTenant();
        String keys = "/api/v1/workspaces/" + t.slug() + "/api-keys";
        Client admin = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        Client other = newClient().bearer(apiKey(t.owner(), t.slug(), "viewer"));
        String otherId = null;
        for (var item : t.owner().get(keys).json().get("items")) {
            if (item.get("name").asString().equals("k-viewer")) otherId = item.get("id").asString();
        }
        assertThat(otherId).isNotNull();

        assertThat(admin.get(keys).status()).isEqualTo(403);
        assertThat(admin.delete(keys + "/" + otherId).status()).isEqualTo(403);
        assertThat(other.get("/api/v1/workspaces/" + t.slug()).status()).isEqualTo(200);

        assertThat(t.owner().delete(keys + "/" + otherId).status()).isEqualTo(204);
        assertThat(other.get("/api/v1/workspaces/" + t.slug()).status()).isEqualTo(401);
    }

    @Test
    void anAdminApiKeyCannotManageMembersOrInvites() {
        Tenant t = newTenant();
        String ws = "/api/v1/workspaces/" + t.slug();
        Client key = newClient().bearer(apiKey(t.owner(), t.slug(), "admin"));
        Client viewer = userIn(t.slug(), "viewer");
        String member = ws + "/members/" + userId(viewer.email);
        String invite = t.owner().post(ws + "/invites", json("role", "viewer", "note", "kept")).json().get("id").asString();

        assertThat(key.post(ws + "/invites", json("role", "admin")).status()).isEqualTo(403);
        assertThat(key.send("PATCH", member, json("role", "admin")).status()).isEqualTo(403);
        assertThat(key.delete(member).status()).isEqualTo(403);
        assertThat(key.get(ws + "/invites").status()).isEqualTo(403);
        assertThat(key.delete(ws + "/invites/" + invite).status()).isEqualTo(403);

        assertThat(viewer.get(ws).json().get("role").asString()).isEqualTo("viewer");
        var invites = t.owner().get(ws + "/invites").json().get("items");
        assertThat(invites.size()).isEqualTo(1);
        assertThat(invites.get(0).get("id").asString()).isEqualTo(invite);

        assertThat(t.owner().send("PATCH", member, json("role", "operator")).status()).isEqualTo(200);
        assertThat(t.owner().delete(ws + "/invites/" + invite).status()).isEqualTo(204);
        assertThat(t.owner().delete(member).status()).isEqualTo(204);
    }
}
