package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/** SCIM 2.0 provisioning (ADR-0029 M12.3, threat T-29). */
@ExtendWith(OutputCaptureExtension.class)
class ScimTest extends IntegrationTestBase {

    private static final String ERROR = "urn:ietf:params:scim:api:messages:2.0:Error";

    /** A fresh workspace with a SCIM token: the owner's console session and the identity provider's client. */
    private record Scim(Tenant tenant, Client idp, String token, String tokenId) {
        String slug() {
            return tenant.slug();
        }

        Client owner() {
            return tenant.owner();
        }

        String admin() {
            return "/api/v1/workspaces/" + tenant.slug() + "/scim";
        }
    }

    private Scim scim() {
        Tenant tenant = newTenant();
        Response r = tenant.owner().post("/api/v1/workspaces/" + tenant.slug() + "/scim/tokens", "{}");
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        String token = r.json().get("token").asString();
        return new Scim(tenant, newClient().bearer(token), token, r.json().get("id").asString());
    }

    /** A linked identity whose email the provider verified (what {@code SsoService} stores at sign-in). */
    private void linked(String email, String identityEmail, boolean verified) {
        OWNER.sql("insert into user_identities (user_id, provider_id, issuer, subject, email, email_verified)"
                        + " values (:u, 'corp', 'https://id.example.test', :s, :e, :v)")
                .param("u", userId(email)).param("s", UUID.randomUUID().toString()).param("e", identityEmail)
                .param("v", verified).update();
    }

    /** A signed-up user that SCIM may add although registration is open in these tests. */
    private Client proven() {
        Client c = signedUp(uniqueEmail());
        linked(c.email, c.email, true);
        return c;
    }

    private static String json(Object value) {
        return JSON.writeValueAsString(value);
    }

    private static Map<String, Object> userBody(String email) {
        return Map.of("schemas", List.of("urn:ietf:params:scim:schemas:core:2.0:User"), "userName", email,
                "emails", List.of(Map.of("value", email, "type", "work", "primary", true)), "active", true);
    }

    private static String provision(Scim s, String email) {
        Response r = s.idp().post("/scim/v2/Users", json(userBody(email)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private static Response setActive(Client idp, String id, boolean active) {
        return idp.patch("/scim/v2/Users/" + id, json(Map.of("Operations",
                List.of(Map.of("op", "replace", "value", Map.of("active", active))))));
    }

    private static String group(Scim s, String name, String... members) {
        List<Map<String, String>> values = Stream.of(members).map(m -> Map.of("value", m)).toList();
        Response r = s.idp().post("/scim/v2/Groups", json(Map.of("displayName", name, "members", values)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    private static Response map(Client session, Scim s, String groupId, String role) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("groupId", groupId);
        body.put("role", role);
        return session.put(s.admin() + "/group-roles", json(body));
    }

    private static String role(Scim s, String userId) {
        return OWNER.sql("select role from memberships where workspace_id = :w and user_id = :u")
                .param("w", workspaceId(s.slug())).param("u", UUID.fromString(userId))
                .query(String.class).optional().orElse(null);
    }

    private static List<String> audited(String slug, String action) {
        return ownerTx(workspaceId(slug), j -> j.sql("select details::text from audit_events where workspace_id = :w"
                        + " and action = :a order by id")
                .param("w", workspaceId(slug)).param("a", action).query(String.class).list());
    }

    private static long sessions(String userId) {
        return OWNER.sql("select count(*) from spring_session where principal_name = :u").param("u", userId)
                .query(Long.class).single();
    }

    /** A signed-up user who is an operator through SCIM, with a session, a personal access token and an API key. */
    private record Member(Client session, String id, Client pat, Client key) {}

    private Member equippedMember(Scim s) {
        Client session = proven();
        String id = provision(s, session.email);
        assertThat(map(s.owner(), s, group(s, "admins-" + UUID.randomUUID(), id), "admin").status()).isEqualTo(200);
        Response token = session.post("/api/v1/workspaces/" + s.slug() + "/tokens",
                json(Map.of("name", "laptop", "role", "viewer")));
        assertThat(token.status()).as(token.body()).isEqualTo(201);
        return new Member(session, id, newClient().bearer(token.json().get("token").asString()),
                newClient().bearer(apiKey(session, s.slug(), "viewer")));
    }

    private static void assertIntact(Scim s, Member m) {
        String ws = "/api/v1/workspaces/" + s.slug();
        assertThat(role(s, m.id())).isEqualTo("admin");
        assertThat(m.pat().get(ws).status()).isEqualTo(200);
        assertThat(m.key().get(ws).status()).isEqualTo(200);
        assertThat(m.session().get(ws).status()).isEqualTo(200);
        assertThat(sessions(m.id())).isPositive();
    }

    private static void assertDeprovisioned(Scim s, Member m) {
        String ws = "/api/v1/workspaces/" + s.slug();
        assertThat(role(s, m.id())).isNull();
        assertThat(m.pat().get(ws).status()).isEqualTo(401);
        assertThat(m.key().get(ws).status()).isEqualTo(401);
        assertThat(OWNER.sql("select count(*) from api_keys where created_by = :u and workspace_id = :w"
                        + " and revoked_at is null")
                .param("u", UUID.fromString(m.id())).param("w", workspaceId(s.slug())).query(Long.class).single()).isZero();
        Long tokens = ownerTx(workspaceId(s.slug()), j -> j.sql("select count(*) from access_tokens where user_id = :u"
                        + " and workspace_id = :w and revoked_at is null")
                .param("u", UUID.fromString(m.id())).param("w", workspaceId(s.slug())).query(Long.class).single());
        assertThat(tokens).isZero();
    }

    // ---- discovery and resources ------------------------------------------------------------------------------

    @Test
    void discoveryDescribesWhatIsSupported() {
        Scim s = scim();
        Response config = s.idp().get("/scim/v2/ServiceProviderConfig");
        assertThat(config.status()).isEqualTo(200);
        assertThat(config.header("Content-Type")).startsWith("application/scim+json");
        assertThat(config.header("Cache-Control")).isEqualTo("no-store");
        assertThat(config.json().get("patch").get("supported").asBoolean()).isTrue();
        assertThat(config.json().get("bulk").get("supported").asBoolean()).isFalse();
        assertThat(s.idp().get("/scim/v2/ResourceTypes").json().get("totalResults").asInt()).isEqualTo(2);
        assertThat(s.idp().get("/scim/v2/ResourceTypes/User").json().get("endpoint").asString()).isEqualTo("/Users");
        assertThat(s.idp().get("/scim/v2/Schemas").json().get("totalResults").asInt()).isEqualTo(2);
        assertThat(s.idp().get("/scim/v2/Schemas/urn:ietf:params:scim:schemas:core:2.0:Group").status()).isEqualTo(200);
    }

    @Test
    void aNewUserHasNoPasswordAndIsAViewer() {
        Scim s = scim();
        String email = uniqueEmail();
        String id = provision(s, email.toUpperCase());
        assertThat(OWNER.sql("select password_hash from users where id = :id and email = :e")
                .param("id", UUID.fromString(id)).param("e", email)
                .query((rs, i) -> java.util.Optional.ofNullable(rs.getString(1))).single()).isEmpty();
        assertThat(role(s, id)).isEqualTo("viewer");
        assertThat(s.idp().get("/scim/v2/Users/" + id).json().get("userName").asString()).isEqualTo(email.toUpperCase());
        // userName ignores case (RFC 7643).
        JsonNode found = s.idp().get("/scim/v2/Users?filter=" + URLEncoder.encode("userName eq \"" + email + "\"",
                StandardCharsets.UTF_8)).json();
        assertThat(found.get("totalResults").asInt()).isEqualTo(1);
        assertThat(found.get("Resources").get(0).get("id").asString()).isEqualTo(id);
        assertThat(s.idp().get("/scim/v2/Users?filter=userName%20eq%20%22nobody%22").json().get("totalResults").asInt())
                .isZero();
        Response duplicate = s.idp().post("/scim/v2/Users", json(userBody(email)));
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.json().get("scimType").asString()).isEqualTo("uniqueness");
        assertThat(duplicate.json().get("schemas").get(0).asString()).isEqualTo(ERROR);

        provision(s, uniqueEmail());
        JsonNode page = s.idp().get("/scim/v2/Users?startIndex=2&count=1").json();
        assertThat(page.get("totalResults").asInt()).isEqualTo(2);
        assertThat(page.get("startIndex").asInt()).isEqualTo(2);
        assertThat(page.get("Resources")).hasSize(1);
        assertThat(page.get("Resources").get(0).get("id").asString()).isNotEqualTo(id);
        Response bad = s.idp().get("/scim/v2/Users?filter=active%20eq%20%22true%22");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.json().get("scimType").asString()).isEqualTo("invalidFilter");
        assertThat(audited(s.slug(), "scim.user_created")).hasSize(2);
    }

    @Test
    void anExistingAccountIsAddedAndNeverModified() {
        Scim s = scim();
        Client existing = proven();
        Map<String, Object> before = OWNER.sql("select email, display_name, password_hash from users where email = :e")
                .param("e", existing.email).query().singleRow();
        String id = provision(s, existing.email.toUpperCase());
        assertThat(id).isEqualTo(userId(existing.email).toString());
        String other = uniqueEmail();
        Response patched = s.idp().patch("/scim/v2/Users/" + id, json(Map.of("Operations", List.of(
                Map.of("op", "Replace", "path", "emails[type eq \"work\"].value", "value", other),
                Map.of("op", "Replace", "path", "name.givenName", "value", "Renamed"),
                Map.of("op", "Replace", "path", "userName", "value", other),
                Map.of("op", "Add", "path", "password", "value", "another-password-123")))));
        assertThat(patched.status()).as(patched.body()).isEqualTo(200);
        assertThat(patched.json().get("name").get("givenName").asString()).isEqualTo("Renamed");
        assertThat(OWNER.sql("select email, display_name, password_hash from users where id = :id")
                .param("id", UUID.fromString(id)).query().singleRow()).isEqualTo(before);
        assertThat(newClient().login(existing.email, USER_PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void withOpenRegistrationAnUnprovenAccountIsRefused() {
        Scim s = scim();
        Client passwordOnly = signedUp(uniqueEmail());
        Client unverified = signedUp(uniqueEmail());
        linked(unverified.email, unverified.email, false);
        Client otherAddress = signedUp(uniqueEmail());
        linked(otherAddress.email, uniqueEmail(), true);
        for (Client c : List.of(passwordOnly, unverified, otherAddress)) {
            for (boolean active : List.of(true, false)) {
                Response r = s.idp().post("/scim/v2/Users", json(Map.of("userName", c.email, "active", active)));
                assertThat(r.status()).as(r.body()).isEqualTo(409);
                assertThat(r.json().get("scimType").asString()).isEqualTo("uniqueness");
                assertThat(r.json().get("detail").asString()).contains("link single sign-on");
            }
            assertThat(role(s, userId(c.email).toString())).isNull();
        }
        assertThat(s.idp().get("/scim/v2/Users").json().get("totalResults").asInt()).isZero();
        assertThat(audited(s.slug(), "scim.user_refused")).hasSize(6).first().asString().contains(passwordOnly.email);

        linked(passwordOnly.email, passwordOnly.email, true);
        assertThat(role(s, provision(s, passwordOnly.email))).isEqualTo("viewer");
    }

    @Test
    void anUnmappedGroupKeepsARoleSetByHand() {
        Scim s = scim();
        Client invited = userIn(s.slug(), "admin");
        linked(invited.email, invited.email, true);
        String manual = provision(s, invited.email);
        String created = provision(s, uniqueEmail());
        OWNER.sql("update memberships set role = 'admin' where user_id = :u").param("u", UUID.fromString(created)).update();
        String group = group(s, "unmapped", manual, created);
        assertThat(role(s, manual)).isEqualTo("admin");
        assertThat(role(s, created)).isEqualTo("admin");

        // A mapped group takes over, and leaving the last mapped group lowers the role it gave.
        String ops = group(s, "ops");
        assertThat(map(s.owner(), s, ops, "operator").status()).isEqualTo(200);
        assertThat(s.idp().patch("/scim/v2/Groups/" + ops, json(Map.of("Operations", List.of(Map.of("op", "add",
                "path", "members", "value", List.of(Map.of("value", manual))))))).status()).isEqualTo(200);
        assertThat(role(s, manual)).isEqualTo("operator");
        assertThat(s.idp().delete("/scim/v2/Groups/" + ops).status()).isEqualTo(204);
        assertThat(role(s, manual)).isEqualTo("viewer");
        // Raised by hand again, it is a manual role once more.
        OWNER.sql("update memberships set role = 'admin' where user_id = :u and workspace_id = :w")
                .param("u", UUID.fromString(manual)).param("w", workspaceId(s.slug())).update();
        assertThat(s.idp().delete("/scim/v2/Groups/" + group).status()).isEqualTo(204);
        assertThat(role(s, manual)).isEqualTo("admin");
    }

    // ---- deprovisioning ---------------------------------------------------------------------------------------

    @Test
    void deactivationRevokesEverythingAndEndsSessions() {
        Scim s = scim();
        Member m = equippedMember(s);
        assertIntact(s, m);

        Response r = setActive(s.idp(), m.id(), false);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("active").asBoolean()).isFalse();
        assertDeprovisioned(s, m);
        assertThat(sessions(m.id())).isZero();
        assertThat(m.session().get("/api/v1/me").status()).isEqualTo(401);
        List<String> events = audited(s.slug(), "scim.user_deprovisioned");
        assertThat(events).hasSize(1);
        JsonNode details = JSON.readTree(events.get(0));
        assertThat(details.get("membershipRemoved").asBoolean()).isTrue();
        assertThat(details.get("apiKeysRevoked").asInt()).isEqualTo(1);
        assertThat(details.get("accessTokensRevoked").asInt()).isEqualTo(1);
        assertThat(details.get("sessionsEnded").asInt()).isEqualTo(1);

        // Reactivating gives the membership back with the role of the groups, and nothing that was revoked.
        assertThat(setActive(s.idp(), m.id(), true).status()).isEqualTo(200);
        assertThat(role(s, m.id())).isEqualTo("admin");
        assertThat(m.pat().get("/api/v1/workspaces/" + s.slug()).status()).isEqualTo(401);
        assertThat(audited(s.slug(), "scim.user_reactivated")).hasSize(1);
    }

    @Test
    void aMemberOfAnotherWorkspaceKeepsSessionsAndThatWorkspace() {
        Scim s = scim();
        Member m = equippedMember(s);
        Tenant other = newTenant();
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'admin')")
                .param("w", workspaceId(other.slug())).param("u", UUID.fromString(m.id())).update();
        String otherWs = "/api/v1/workspaces/" + other.slug();
        Response token = m.session().post(otherWs + "/tokens", json(Map.of("name", "other", "role", "viewer")));
        assertThat(token.status()).isEqualTo(201);
        Client otherPat = newClient().bearer(token.json().get("token").asString());
        Client otherKey = newClient().bearer(apiKey(m.session(), other.slug(), "viewer"));

        assertThat(setActive(s.idp(), m.id(), false).status()).isEqualTo(200);

        assertDeprovisioned(s, m);
        assertThat(sessions(m.id())).isPositive();
        assertThat(m.session().get(otherWs).status()).isEqualTo(200);
        assertThat(m.session().get("/api/v1/workspaces/" + s.slug()).status()).isEqualTo(404);
        assertThat(otherPat.get(otherWs).status()).isEqualTo(200);
        assertThat(otherKey.get(otherWs).status()).isEqualTo(200);
    }

    @Test
    void aFailureMidwayChangesNothing() {
        Scim s = scim();
        Member m = equippedMember(s);
        // The audit record is written last, after everything has been revoked.
        OWNER.sql("create function scim_test_fail() returns trigger language plpgsql as"
                + " $$ begin raise exception 'injected'; end $$").update();
        OWNER.sql("create trigger scim_test_fail before insert on audit_events for each row when"
                + " (new.action = 'scim.user_deprovisioned') execute function scim_test_fail()").update();
        try {
            assertThat(setActive(s.idp(), m.id(), false).status()).isEqualTo(500);
            assertThat(s.idp().delete("/scim/v2/Users/" + m.id()).status()).isEqualTo(500);
        } finally {
            OWNER.sql("drop trigger scim_test_fail on audit_events").update();
            OWNER.sql("drop function scim_test_fail").update();
        }
        assertIntact(s, m);
        assertThat(s.idp().get("/scim/v2/Users/" + m.id()).json().get("active").asBoolean()).isTrue();
        assertThat(audited(s.slug(), "api_key.revoked")).isEmpty();
        assertThat(audited(s.slug(), "access_token.revoked")).isEmpty();
    }

    @Test
    void deleteDeprovisionsAndForgetsTheUser() {
        Scim s = scim();
        Member m = equippedMember(s);
        assertThat(s.idp().delete("/scim/v2/Users/" + m.id()).status()).isEqualTo(204);
        assertDeprovisioned(s, m);
        assertThat(sessions(m.id())).isZero();
        assertThat(s.idp().get("/scim/v2/Users/" + m.id()).status()).isEqualTo(404);
        assertThat(audited(s.slug(), "scim.user_deprovisioned")).hasSize(1);
        assertThat(provision(s, m.session().email)).isEqualTo(m.id());
    }

    @Test
    void anOwnerIsNeverChangedOrRemoved() {
        Scim s = scim();
        String id = provision(s, s.owner().email);
        assertThat(role(s, id)).isEqualTo("owner");
        for (Response r : List.of(setActive(s.idp(), id, false), s.idp().delete("/scim/v2/Users/" + id),
                s.idp().put("/scim/v2/Users/" + id, json(Map.of("userName", s.owner().email, "active", false))))) {
            assertThat(r.status()).as(r.body()).isEqualTo(409);
            assertThat(r.json().get("scimType").asString()).isEqualTo("mutability");
        }
        String group = group(s, "viewers", id);
        assertThat(map(s.owner(), s, group, "viewer").status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("owner");
        assertThat(s.owner().get("/api/v1/workspaces/" + s.slug()).status()).isEqualTo(200);
        assertThat(s.idp().get("/scim/v2/Users/" + id).json().get("active").asBoolean()).isTrue();
    }

    // ---- groups -----------------------------------------------------------------------------------------------

    @Test
    void theHighestMappedGroupGivesTheRoleAndUnmappedGivesViewer() {
        Scim s = scim();
        Client member = proven();
        String id = provision(s, member.email);
        String ops = group(s, "ops", id);
        String admins = group(s, "admins");
        group(s, "unmapped", id);
        assertThat(map(s.owner(), s, ops, "operator").status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("operator");
        assertThat(map(s.owner(), s, admins, "admin").status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("operator");
        String add = json(Map.of("Operations", List.of(Map.of("op", "add", "path", "members",
                "value", List.of(Map.of("value", id))))));
        assertThat(s.idp().patch("/scim/v2/Groups/" + admins, add).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("admin");
        Client key = newClient().bearer(apiKey(member, s.slug(), "operator"));
        String remove = json(Map.of("Operations", List.of(Map.of("op", "remove",
                "path", "members[value eq \"" + id + "\"]"))));
        assertThat(s.idp().patch("/scim/v2/Groups/" + admins, remove).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("operator");
        // A lower role revokes the API keys the user created, as when an admin lowers it.
        assertThat(key.get("/api/v1/workspaces/" + s.slug()).status()).isEqualTo(401);
        assertThat(map(s.owner(), s, ops, null).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("viewer");
        assertThat(map(s.owner(), s, ops, "admin").status()).isEqualTo(200);
        assertThat(s.idp().delete("/scim/v2/Groups/" + ops).status()).isEqualTo(204);
        assertThat(role(s, id)).isEqualTo("viewer");
        assertThat(map(s.owner(), s, admins, "owner").status()).isEqualTo(400);
        assertThat(audited(s.slug(), "scim.role_changed")).isNotEmpty();

        JsonNode listed = s.owner().get(s.admin() + "/group-roles").json().get("items");
        assertThat(listed).hasSize(2);
        assertThat(listed.get(0).get("displayName").asString()).isEqualTo("admins");
        assertThat(listed.get(0).get("role").asString()).isEqualTo("admin");
        assertThat(map(userIn(s.slug(), "operator"), s, admins, "viewer").status()).isEqualTo(403);
        assertThat(map(userIn(s.slug(), "admin"), s, admins, "viewer").status()).isEqualTo(200);
    }

    @Test
    void aGroupChangeDoesNotBringBackADeactivatedUserAndPutReplacesMembers() {
        Scim s = scim();
        String id = provision(s, uniqueEmail());
        String group = group(s, "ops", id);
        assertThat(map(s.owner(), s, group, "operator").status()).isEqualTo(200);
        assertThat(setActive(s.idp(), id, false).status()).isEqualTo(200);
        assertThat(map(s.owner(), s, group, "admin").status()).isEqualTo(200);
        assertThat(role(s, id)).isNull();
        // Invited back by hand while the provider still says inactive: group changes leave that role alone.
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'viewer')")
                .param("w", workspaceId(s.slug())).param("u", UUID.fromString(id)).update();
        assertThat(map(s.owner(), s, group, "operator").status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("viewer");
        assertThat(map(s.owner(), s, group, "admin").status()).isEqualTo(200);
        OWNER.sql("delete from memberships where user_id = :u").param("u", UUID.fromString(id)).update();
        assertThat(setActive(s.idp(), id, true).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("admin");
        Response put = s.idp().put("/scim/v2/Groups/" + group, json(Map.of("displayName", "ops2", "members", List.of())));
        assertThat(put.status()).isEqualTo(200);
        assertThat(put.json().get("members")).isEmpty();
        assertThat(role(s, id)).isEqualTo("viewer");
        Response taken = s.idp().post("/scim/v2/Groups", json(Map.of("displayName", "OPS2")));
        assertThat(taken.status()).isEqualTo(409);
    }

    // ---- boundaries -------------------------------------------------------------------------------------------

    @Test
    void anotherWorkspacesTokenSeesNothing() {
        Scim a = scim();
        Scim b = scim();
        String id = provision(a, uniqueEmail());
        String group = group(a, "ops", id);
        assertThat(b.idp().get("/scim/v2/Users/" + id).status()).isEqualTo(404);
        assertThat(b.idp().get("/scim/v2/Users").json().get("totalResults").asInt()).isZero();
        assertThat(b.idp().get("/scim/v2/Groups").json().get("totalResults").asInt()).isZero();
        assertThat(setActive(b.idp(), id, false).status()).isEqualTo(404);
        assertThat(b.idp().delete("/scim/v2/Users/" + id).status()).isEqualTo(404);
        assertThat(b.idp().get("/scim/v2/Groups/" + group).status()).isEqualTo(404);
        assertThat(b.idp().delete("/scim/v2/Groups/" + group).status()).isEqualTo(404);
        Response foreign = b.idp().post("/scim/v2/Groups",
                json(Map.of("displayName", "steal", "members", List.of(Map.of("value", id)))));
        assertThat(foreign.status()).isEqualTo(400);
        assertThat(map(b.owner(), b, group, "admin").status()).isEqualTo(404);
        assertThat(b.owner().delete(b.admin() + "/tokens/" + a.tokenId()).status()).isEqualTo(404);
        assertThat(role(a, id)).isEqualTo("viewer");
        // Row-level security: with no workspace set, the runtime role reads no SCIM row.
        for (String table : List.of("scim_tokens", "scim_users", "scim_groups", "scim_group_members")) {
            assertThat(appCount(null, "select count(*) from " + table, null)).as(table).isZero();
        }
    }

    @Test
    void theScimTokenAndOtherCredentialsDoNotCross() {
        Scim s = scim();
        String ws = "/api/v1/workspaces/" + s.slug();
        assertThat(s.idp().get(ws).status()).isEqualTo(401);
        assertThat(s.idp().get("/api/v1/me").status()).isEqualTo(401);
        assertThat(s.idp().post("/mcp", "{}").status()).isEqualTo(401);

        Client admin = userIn(s.slug(), "admin");
        String pat = admin.post(ws + "/tokens", json(Map.of("name", "p", "role", "admin"))).json().get("token").asString();
        String key = apiKey(admin, s.slug(), "admin");
        assertThat(s.owner().get("/scim/v2/Users").status()).isEqualTo(401);
        assertThat(newClient().get("/scim/v2/Users").status()).isEqualTo(401);
        assertThat(newClient().bearer(pat).get("/scim/v2/Users").status()).isEqualTo(401);
        assertThat(newClient().bearer(key).get("/scim/v2/Users").status()).isEqualTo(401);
        limiter.reset();
        assertThat(newClient().bearer("scim_" + "x".repeat(43)).get("/scim/v2/Users").status()).isEqualTo(401);
        // Nothing outside /scim/v2 falls through to the public file routes.
        assertThat(newClient().get("/scim/anything").status()).isEqualTo(401);

        // Only an owner's console session manages tokens.
        assertThat(admin.post(s.admin() + "/tokens", "{}").status()).isEqualTo(403);
        assertThat(admin.delete(s.admin() + "/tokens/" + s.tokenId()).status()).isEqualTo(403);
        assertThat(newClient().bearer(key).get(s.admin() + "/tokens").status()).isEqualTo(403);
        assertThat(newClient().bearer(pat).get(s.admin() + "/group-roles").status()).isEqualTo(403);

        assertThat(s.owner().post(s.admin() + "/tokens", "{}").status()).isEqualTo(409);
        limiter.reset();
        assertThat(s.idp().get("/scim/v2/Users").status()).isEqualTo(200);
        assertThat(s.owner().delete(s.admin() + "/tokens/" + s.tokenId()).status()).isEqualTo(204);
        assertThat(s.idp().get("/scim/v2/Users").status()).isEqualTo(401);
        assertThat(s.owner().post(s.admin() + "/tokens", "{}").status()).isEqualTo(201);
    }

    @Test
    void tokensAreHashedAndNeverLoggedOrAudited(CapturedOutput output) throws Exception {
        Scim s = scim();
        provision(s, uniqueEmail());
        s.idp().post("/scim/v2/Users", "{not json");
        String secret = s.token().substring(13);
        byte[] stored = ownerTx(workspaceId(s.slug()), j -> j.sql("select token_hash from scim_tokens where id = :id")
                .param("id", UUID.fromString(s.tokenId())).query(byte[].class).single());
        assertThat(stored).isEqualTo(MessageDigest.getInstance("SHA-256")
                .digest(s.token().getBytes(StandardCharsets.UTF_8)));
        assertThat(s.owner().get(s.admin() + "/tokens").body()).doesNotContain(secret);
        List<String> audit = ownerTx(workspaceId(s.slug()), j -> j.sql("select concat(actor_label, target, details::text)"
                        + " from audit_events where workspace_id = :w").param("w", workspaceId(s.slug()))
                .query(String.class).list());
        assertThat(audit).isNotEmpty().noneMatch(a -> a.contains(secret));
        assertThat(audit).anyMatch(a -> a.startsWith(s.token().substring(0, 13)));
        assertThat(output.getAll()).doesNotContain(secret);
    }

    @Test
    void badRequestsGetScimErrors() {
        Scim s = scim();
        Response syntax = s.idp().post("/scim/v2/Users", "{not json");
        assertThat(syntax.status()).isEqualTo(400);
        assertThat(syntax.json().get("scimType").asString()).isEqualTo("invalidSyntax");
        assertThat(s.idp().post("/scim/v2/Users", json(Map.of("userName", "no-address"))).status()).isEqualTo(400);
        assertThat(s.idp().post("/scim/v2/Users", json(Map.of("userName", "a\u0000@b.test"))).status()).isEqualTo(400);
        Response large = s.idp().post("/scim/v2/Users", "{\"userName\":\"" + "a".repeat(256 * 1024) + "\"}");
        assertThat(large.status()).isEqualTo(413);
        assertThat(large.header("Content-Type")).startsWith("application/scim+json");
    }

    @Test
    void eachTokenIsRateLimited() {
        Scim s = scim();
        for (int i = 0; i < 600; i++) {
            assertThat(s.idp().get("/scim/v2/ServiceProviderConfig").status()).isEqualTo(200);
        }
        Response limited = s.idp().get("/scim/v2/ServiceProviderConfig");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.header("Retry-After")).isNotNull();
        assertThat(scim().idp().get("/scim/v2/ServiceProviderConfig").status()).isEqualTo(200);
    }

    // ---- what identity providers send -------------------------------------------------------------------------

    /** Entra ID request shapes, written from memory: not captured from the provider. */
    @Test
    void anEntraStyleSequence() {
        Scim s = scim();
        String email = uniqueEmail();
        assertThat(s.idp().get("/scim/v2/Users?filter=userName+eq+%22" + email + "%22").json().get("totalResults")
                .asInt()).isZero();
        Response created = s.idp().post("/scim/v2/Users", """
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:User",
                            "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User"],
                 "externalId":"0a21f0f2-8d2a-4f8e-bf98-7363c4aed4ef","userName":"%1$s","active":true,
                 "emails":[{"primary":true,"type":"work","value":"%1$s"}],"meta":{"resourceType":"User"},
                 "name":{"formatted":"Given Family","familyName":"Family","givenName":"Given"},"roles":[]}
                """.formatted(email));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String id = created.json().get("id").asString();
        assertThat(s.idp().get("/scim/v2/Users?filter=externalId+eq+%220a21f0f2-8d2a-4f8e-bf98-7363c4aed4ef%22").json()
                .get("totalResults").asInt()).isEqualTo(1);
        Response updated = s.idp().patch("/scim/v2/Users/" + id, """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],"Operations":[
                 {"op":"Replace","path":"name.familyName","value":"Changed"},
                 {"op":"Add","path":"urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department","value":"x"}]}
                """);
        assertThat(updated.json().get("name").get("familyName").asString()).isEqualTo("Changed");

        assertThat(s.idp().get("/scim/v2/Groups?excludedAttributes=members&filter=displayName+eq+%22Engineering%22")
                .json().get("totalResults").asInt()).isZero();
        Response group = s.idp().post("/scim/v2/Groups", """
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:Group",
                            "http://schemas.microsoft.com/2006/11/ResourceManagement/ADSCIM/2.0/Group"],
                 "externalId":"8aa1a0c0-c4c3-4bc0-b4a5-2ef676900159","displayName":"Engineering",
                 "meta":{"resourceType":"Group"}}
                """);
        assertThat(group.status()).as(group.body()).isEqualTo(201);
        String groupId = group.json().get("id").asString();
        assertThat(map(s.owner(), s, groupId, "operator").status()).isEqualTo(200);
        String member = """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 "Operations":[{"op":"%s","path":"members","value":[{"$ref":null,"value":"%s"}]}]}
                """;
        assertThat(s.idp().patch("/scim/v2/Groups/" + groupId, member.formatted("Add", id)).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("operator");
        JsonNode withoutMembers = s.idp().get("/scim/v2/Groups/" + groupId + "?excludedAttributes=members").json();
        assertThat(withoutMembers.has("members")).isFalse();
        assertThat(s.idp().patch("/scim/v2/Groups/" + groupId, member.formatted("Remove", id)).status()).isEqualTo(200);
        assertThat(role(s, id)).isEqualTo("viewer");
        // Without the SCIM compliance flag Entra sends booleans as strings.
        Response off = s.idp().patch("/scim/v2/Users/" + id, """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 "Operations":[{"op":"Replace","path":"active","value":"False"}]}
                """);
        assertThat(off.status()).as(off.body()).isEqualTo(200);
        assertThat(off.json().get("active").asBoolean()).isFalse();
        assertThat(role(s, id)).isNull();
    }

    /** Okta request shapes, written from memory: not captured from the provider. */
    @Test
    void anOktaStyleSequence() {
        Scim s = scim();
        String email = uniqueEmail();
        assertThat(s.idp().get("/scim/v2/Users?filter=userName%20eq%20%22" + email + "%22&startIndex=1&count=100")
                .json().get("totalResults").asInt()).isZero();
        String user = """
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:User"],"userName":"%1$s",
                 "name":{"givenName":"Test","familyName":"User"},"emails":[{"primary":true,"value":"%1$s","type":"work"}],
                 "displayName":"%2$s","locale":"en-US","externalId":"00ujl29u0le5T6Aj10h7","groups":[],
                 "password":"1mz050nq","active":true}
                """;
        Response created = s.idp().post("/scim/v2/Users", user.formatted(email, "Test User"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        assertThat(created.body()).doesNotContain("1mz050nq");
        String id = created.json().get("id").asString();
        assertThat(OWNER.sql("select count(*) from users where id = :id and password_hash is null")
                .param("id", UUID.fromString(id)).query(Long.class).single()).isEqualTo(1);
        Response put = s.idp().put("/scim/v2/Users/" + id, user.formatted(email, "New Name"));
        assertThat(put.status()).as(put.body()).isEqualTo(200);
        assertThat(put.json().get("displayName").asString()).isEqualTo("New Name");

        Response group = s.idp().post("/scim/v2/Groups", """
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:Group"],"displayName":"Test SCIMv2","members":[]}
                """);
        String groupId = group.json().get("id").asString();
        assertThat(map(s.owner(), s, groupId, "admin").status()).isEqualTo(200);
        Response renamed = s.idp().patch("/scim/v2/Groups/" + groupId, """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 "Operations":[{"op":"replace","value":{"id":"%s","displayName":"Renamed"}}]}
                """.formatted(groupId));
        assertThat(renamed.json().get("displayName").asString()).isEqualTo("Renamed");
        s.idp().patch("/scim/v2/Groups/" + groupId, """
                {"Operations":[{"op":"add","path":"members","value":[{"value":"%s","display":"%s"}]}]}
                """.formatted(id, email));
        assertThat(role(s, id)).isEqualTo("admin");
        s.idp().patch("/scim/v2/Groups/" + groupId, """
                {"Operations":[{"op":"remove","path":"members[value eq \\"%s\\"]"}]}
                """.formatted(id));
        assertThat(role(s, id)).isEqualTo("viewer");
        Response off = s.idp().patch("/scim/v2/Users/" + id, """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 "Operations":[{"op":"replace","value":{"active":false}}]}
                """);
        assertThat(off.json().get("active").asBoolean()).isFalse();
        assertThat(role(s, id)).isNull();
    }

    // ---- open streams -----------------------------------------------------------------------------------------

    @Test
    void anOpenStreamEndsWhenTheMembershipIsRemoved() throws Exception {
        cleanClusters();
        String cluster = registerKafka();
        Client viewer = userIn("local", "viewer");
        Client admin = userIn("local", "admin");
        String pat = admin.post("/api/v1/workspaces/local/tokens", json(Map.of("name", "s", "role", "viewer")))
                .json().get("token").asString();
        String path = clusterPath(cluster) + "/stream?intervalSeconds=1";
        HttpClient http = HttpClient.newHttpClient();
        for (Map.Entry<String, String> credential : List.of(Map.entry("Cookie", viewer.cookieHeader()),
                Map.entry("Authorization", "Bearer " + pat))) {
            Client member = credential.getKey().equals("Cookie") ? viewer : admin;
            HttpResponse<Stream<String>> response = http.send(HttpRequest.newBuilder(URI.create(url(path)))
                    .header("Accept", "text/event-stream").header(credential.getKey(), credential.getValue()).build(),
                    BodyHandlers.ofLines());
            assertThat(response.statusCode()).isEqualTo(200);
            var lines = response.body().iterator();
            List<String> seen = new ArrayList<>();
            CompletableFuture.runAsync(() -> {
                while (seen.stream().noneMatch(l -> l.startsWith("event:")) && lines.hasNext()) {
                    seen.add(lines.next());
                }
            }).get(40, TimeUnit.SECONDS);
            assertThat(localOwner().delete("/api/v1/workspaces/local/members/" + userId(member.email)).status())
                    .isEqualTo(204);
            // The next sample notices and completes the response; without the check this waits out the timeout.
            CompletableFuture.runAsync(() -> lines.forEachRemaining(seen::add)).get(20, TimeUnit.SECONDS);
            response.body().close();
        }
    }
}
