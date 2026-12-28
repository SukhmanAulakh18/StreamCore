package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.TestIdp.Fault;
import io.github.sukhmanaulakh18.streamcore.controlplane.TestIdp.Person;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/** OIDC single sign-on (ADR-0029, M12.1) against {@link TestIdp}, following the browser's redirects with its cookies. */
// Its own context; closed afterwards so its connection pool does not add to the others in the shared PostgreSQL.
@DirtiesContext
class SsoTest extends IntegrationTestBase {

    private static final TestIdp IDP = new TestIdp();
    private static final String DOMAIN = "sso.example.test";
    private static final String SUCCESS = "/";

    @DynamicPropertySource
    static void providers(DynamicPropertyRegistry registry) throws IOException {
        Path secret = Files.createTempFile("oidc-client-secret", "");
        secret.toFile().deleteOnExit();
        Files.writeString(secret, TestIdp.CLIENT_SECRET + "\n");
        String p = "streamcore.auth.oidc.providers[0].";
        registry.add("streamcore.auth.oidc.allow-insecure-issuer", () -> "true");
        registry.add(p + "id", () -> "test");
        registry.add(p + "display-name", () -> "Test IdP");
        registry.add(p + "issuer-uri", () -> IDP.issuer);
        registry.add(p + "client-id", () -> TestIdp.CLIENT_ID);
        registry.add(p + "client-secret-file", secret::toString);
        registry.add(p + "allowed-email-domains", () -> DOMAIN);
        // The same provider, registered with no allowed domains: linking is open.
        String open = "streamcore.auth.oidc.providers[2].";
        registry.add(open + "id", () -> "open");
        registry.add(open + "issuer-uri", () -> IDP.issuer);
        registry.add(open + "client-id", () -> TestIdp.CLIENT_ID);
        registry.add(open + "client-secret-file", secret::toString);
        String down = "streamcore.auth.oidc.providers[1].";
        registry.add(down + "id", () -> "down");
        registry.add(down + "issuer-uri", () -> "http://127.0.0.1:1");
        registry.add(down + "client-id", () -> "x");
        registry.add(down + "client-secret-file", secret::toString);
    }

    @BeforeEach
    void idp() {
        IDP.fault = Fault.NONE;
        // At least one account, so single sign-on may create others.
        signedUp(uniqueEmail());
    }

    private static Person person() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        return new Person("sub-" + id, "sso-" + id + "@" + DOMAIN, true, "Sso " + id);
    }

    // ---- the browser -----------------------------------------------------------------------------------------

    private static String pathOf(String location) {
        URI uri = URI.create(location);
        return uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    /** Sends the browser to the app's authorization endpoint and through the provider; returns the callback path. */
    private static String toCallback(Client browser) {
        return toCallback(browser, "test");
    }

    private static String toCallback(Client browser, String provider) {
        Response start = browser.get("/oauth2/authorization/" + provider);
        assertThat(start.status()).as(start.body()).isEqualTo(302);
        try {
            var approved = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(start.header("Location"))).build(), BodyHandlers.discarding());
            return pathOf(approved.headers().firstValue("Location").orElseThrow());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The whole round trip as {@code who}; returns where the console is sent. */
    private static String signIn(Client browser, Person who) {
        return signIn(browser, who, "test");
    }

    private static String signIn(Client browser, Person who, String provider) {
        IDP.person = who;
        Response back = browser.get(toCallback(browser, provider));
        assertThat(back.status()).as(back.body()).isEqualTo(302);
        return pathOf(back.header("Location"));
    }

    private static String link(Client browser, Person who) {
        return link(browser, who, "test");
    }

    private static String link(Client browser, Person who, String provider) {
        Response r = browser.post("/api/v1/auth/identities/" + provider + "/link", null);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("redirectUrl").asString()).isEqualTo("/oauth2/authorization/" + provider);
        return signIn(browser, who, provider);
    }

    private static JsonNode identities(Client browser) {
        Response r = browser.get("/api/v1/auth/identities");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static long accounts(String email) {
        return OWNER.sql("select count(*) from users where email = :e").param("e", email).query(Long.class).single();
    }

    private record Audited(String action, String details) {}

    /** The global audit chain, of one actor or (null) of everyone. */
    private static List<Audited> globalAudit(UUID actor) {
        return ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select action, details::text from audit_events where chain = 'global'"
                            + " and (cast(:a as uuid) is null or actor_id = :a) order by id")
                    .param("a", actor).query((rs, i) -> new Audited(rs.getString(1), rs.getString(2))).list();
        });
    }

    // ---- sign in ---------------------------------------------------------------------------------------------

    @Test
    void aNewVerifiedUserOfAnAllowedDomainGetsAnAccountAndTheSameKindOfSession() {
        Person who = person();
        Client browser = newClient();
        browser.setCookie("SC_SESSION", "Zml4ZWQ=");

        assertThat(signIn(browser, who)).isEqualTo(SUCCESS);

        assertThat(IDP.lastAuthorization).containsEntry("response_type", "code").containsEntry("code_challenge_method", "S256")
                .containsKeys("state", "nonce", "code_challenge");
        assertThat(IDP.lastAuthorization.get("redirect_uri")).isEqualTo(url("/login/oauth2/code/test"));
        assertThat(browser.cookie("SC_SESSION")).isNotNull().isNotEqualTo("Zml4ZWQ=");
        Response me = browser.get("/api/v1/me");
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("user").get("email").asString()).isEqualTo(who.email());
        assertThat(me.json().get("workspaces")).isEmpty();
        assertThat(identities(browser).get("hasPassword").asBoolean()).isFalse();
        assertThat(identities(browser).get("items").get(0).get("providerName").asString()).isEqualTo("Test IdP");
        assertThat(OWNER.sql("select password_hash is null from users where email = :e").param("e", who.email())
                .query(Boolean.class).single()).isTrue();
        assertThat(newClient().login(who.email(), USER_PASSWORD).status()).isEqualTo(401);
        Response password = browser.post("/api/v1/auth/password",
                JSON.writeValueAsString(Map.of("currentPassword", "x", "newPassword", "another-long-password-2")));
        assertThat(password.status()).isEqualTo(400);
        assertThat(password.body()).contains("no password");
        assertThat(globalAudit(userId(who.email()))).extracting(a -> a.action())
                .contains("auth.registered", "auth.sso_login");
        assertThat(globalAudit(userId(who.email()))).extracting(a -> a.details())
                .noneMatch(d -> d.contains("eyJ") || d.contains("test-access-") || d.contains(TestIdp.CLIENT_SECRET));
    }

    @Test
    void theSameSubjectIsTheSameAccountWhateverTheEmailSaysNow() {
        Person first = person();
        assertThat(signIn(newClient(), first)).isEqualTo(SUCCESS);
        UUID id = userId(first.email());

        Client later = newClient();
        Person renamed = new Person(first.sub(), "renamed-" + first.email(), false, first.name());
        assertThat(signIn(later, renamed)).isEqualTo(SUCCESS);

        assertThat(later.get("/api/v1/me").json().get("user").get("id").asString()).isEqualTo(id.toString());
        assertThat(accounts(renamed.email())).isZero();
    }

    private void refused(Person who, String code) {
        Client browser = newClient();
        assertThat(signIn(browser, who)).isEqualTo("/login?sso=" + code);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(OWNER.sql("select count(*) from user_identities where subject = :s").param("s", who.sub())
                .query(Long.class).single()).isZero();
    }

    @Test
    void anUnverifiedEmailIsRefused() {
        Person p = person();
        Person unverified = new Person(p.sub(), p.email(), false, p.name());
        refused(unverified, "email_unverified");
        assertThat(accounts(p.email())).isZero();
        assertThat(globalAudit(null)).anyMatch(a -> a.action().equals("auth.sso_refused") && a.details().contains("email_unverified"));
    }

    @Test
    void aDomainOutsideTheListIsRefused() {
        Person p = person();
        String outside = p.sub() + "@evil" + DOMAIN;
        refused(new Person(p.sub(), outside, true, p.name()), "domain_not_allowed");
        assertThat(accounts(outside)).isZero();
    }

    @Test
    void anExistingLocalEmailIsNeverLinkedByEmail() {
        String email = "local-" + UUID.randomUUID().toString().substring(0, 8) + "@" + DOMAIN;
        signedUp(email);
        refused(new Person("sub-" + email, email, true, "N"), "account_exists");
        assertThat(accounts(email)).isOne();
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
    void aBadIdTokenIsRefused(Fault fault) {
        Person p = person();
        IDP.fault = fault;
        refused(p, "failed");
        assertThat(accounts(p.email())).isZero();
    }

    @Test
    void aWrongOrReplayedStateIsRefused() {
        IDP.person = person();
        Client browser = newClient();
        String callback = toCallback(browser);
        Response forged = browser.get(callback.replaceAll("state=[^&]*", "state=forged"));
        assertThat(pathOf(forged.header("Location"))).isEqualTo("/login?sso=failed");
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(401);

        // A callback that another browser started.
        String other = toCallback(newClient());
        assertThat(pathOf(newClient().get(other).header("Location"))).isEqualTo("/login?sso=failed");
    }

    @Test
    void theProvidersOwnErrorTextIsNotReflected() {
        Client browser = newClient();
        String state = TestIdp.form(URI.create(browser.get("/oauth2/authorization/test").header("Location")).getRawQuery())
                .get("state");
        Response back = browser.get("/login/oauth2/code/test?error=%3Cscript%3E&error_description=oops&state="
                + java.net.URLEncoder.encode(state, java.nio.charset.StandardCharsets.UTF_8));
        assertThat(pathOf(back.header("Location"))).isEqualTo("/login?sso=failed");
        assertThat(globalAudit(null)).filteredOn(a -> a.action().equals("auth.sso_refused"))
                .noneMatch(a -> a.details().contains("script") || a.details().contains("oops"));
    }

    @Test
    void failedCallbacksCountAgainstTheLoginLimiterOfTheAddress() {
        for (int i = 0; i < 5; i++) {
            assertThat(pathOf(newClient().get("/login/oauth2/code/test?code=x&state=y").header("Location")))
                    .isEqualTo("/login?sso=failed");
        }
        assertThat(pathOf(newClient().get("/login/oauth2/code/test?code=x&state=y").header("Location")))
                .isEqualTo("/login?sso=rate_limited");
        assertThat(newClient().login(uniqueEmail(), USER_PASSWORD).status()).isEqualTo(429);
    }

    private static long sessionRows() {
        return OWNER.sql("select count(*) from spring_session").query(Long.class).single();
    }

    @Test
    void startsAreLimitedPerAddressSoAnonymousHitsCannotPileUpSessions() {
        for (int i = 0; i < 30; i++) {
            assertThat(newClient().get("/oauth2/authorization/test").status()).isEqualTo(302);
        }
        long rows = sessionRows();

        for (String path : List.of("/oauth2/authorization/test", "/oauth2/%61uthorization/test")) {
            Response refused = newClient().get(path);
            assertThat(refused.status()).as(path).isEqualTo(429);
            assertThat(Long.parseLong(refused.header("Retry-After"))).isBetween(1L, 900L);
        }

        assertThat(sessionRows()).isEqualTo(rows);
        // Its own bucket: password login from the address is not affected.
        Client user = signedUp(uniqueEmail());
        assertThat(newClient().login(user.email, USER_PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void noAccountIsCreatedBeforeTheFirstOneExists() {
        OWNER.sql("truncate users cascade").update();
        Person p = person();
        refused(p, "not_ready");
        assertThat(accounts(p.email())).isZero();
    }

    @Test
    void anUnreachableProviderSendsTheBrowserBackToLogin() {
        assertThat(pathOf(newClient().get("/oauth2/authorization/down").header("Location"))).isEqualTo("/login?sso=unavailable");
        assertThat(pathOf(newClient().get("/oauth2/authorization/nope").header("Location"))).isEqualTo("/login?sso=unavailable");
    }

    @Test
    void thePublicListNamesProvidersAndNothingElse() {
        Response r = newClient().get("/api/v1/auth/providers");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json()).isEqualTo(JSON.readTree("""
                {"items":[{"id":"test","displayName":"Test IdP"},{"id":"down","displayName":"down"},{"id":"open","displayName":"open"}]}"""));
    }

    // ---- linking -----------------------------------------------------------------------------------------------

    @Test
    void linkingAttachesTheIdentityToTheSignedInUser() {
        String email = uniqueEmail();
        Client user = signedUp(email);
        // A provider with no allowed domains checks neither the domain nor email_verified on a link.
        Person who = new Person("sub-" + UUID.randomUUID(), "other@elsewhere.test", false, "N");

        assertThat(link(user, who, "open")).isEqualTo("/account?sso=linked");

        assertThat(identities(user).get("items")).hasSize(1);
        assertThat(identities(user).get("hasPassword").asBoolean()).isTrue();
        Client viaSso = newClient();
        assertThat(signIn(viaSso, who)).isEqualTo(SUCCESS);
        assertThat(viaSso.get("/api/v1/me").json().get("user").get("email").asString()).isEqualTo(email);
        assertThat(globalAudit(userId(email))).extracting(a -> a.action()).contains("auth.identity_linked");
    }

    @Test
    void aProviderWithAllowedDomainsLinksOnlyAVerifiedEmailOfOne() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        Client member = userIn(t.slug(), "admin");
        assertThat(t.owner().patch(base + "/settings", "{\"requireSso\":true}").status()).isEqualTo(200);
        String id = UUID.randomUUID().toString();

        assertThat(link(member, new Person("sub-" + id, "me-" + id + "@personal.test", true, "N")))
                .isEqualTo("/account?sso=domain_not_allowed");
        assertThat(link(member, new Person("sub2-" + id, "me-" + id + "@" + DOMAIN, false, "N")))
                .isEqualTo("/account?sso=email_unverified");

        assertThat(identities(member).get("items")).isEmpty();
        Response denied = member.get(base);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.json().get("type").asString()).endsWith("sso-required");
    }

    @Test
    void anIdentityLinkedElsewhereCannotBeLinkedAgain() {
        Person who = person();
        assertThat(signIn(newClient(), who)).isEqualTo(SUCCESS);
        Client other = signedUp(uniqueEmail());

        assertThat(link(other, who)).isEqualTo("/account?sso=identity_in_use");

        assertThat(identities(other).get("items")).isEmpty();
        assertThat(other.get("/api/v1/me").json().get("user").get("email").asString()).isEqualTo(other.email);
    }

    @Test
    void aLinkIntentAppliesToOneRoundTripOnly() {
        Client user = signedUp(uniqueEmail());
        assertThat(user.post("/api/v1/auth/identities/test/link", null).status()).isEqualTo(200);
        toCallback(user); // abandoned at the provider
        Person who = person();

        assertThat(signIn(user, who)).isEqualTo(SUCCESS);

        assertThat(user.get("/api/v1/me").json().get("user").get("email").asString()).isEqualTo(who.email());
    }

    @Test
    void linkingNeedsACsrfTokenAndAKnownProvider() {
        Client user = signedUp(uniqueEmail());
        assertThat(user.post("/api/v1/auth/identities/nope/link", null).status()).isEqualTo(404);
        user.csrf = false;
        assertThat(user.post("/api/v1/auth/identities/test/link", null).status()).isEqualTo(403);
    }

    @Test
    void unlinkingIsRefusedWhenItIsTheOnlyWayInAndOtherwiseEndsOtherSessions() {
        Person who = person();
        Client only = newClient();
        signIn(only, who);
        String onlyId = identities(only).get("items").get(0).get("id").asString();
        Response refused = only.delete("/api/v1/auth/identities/" + onlyId);
        assertThat(refused.status()).isEqualTo(409);

        Client user = signedUp(uniqueEmail());
        Person second = person();
        link(user, new Person(second.sub(), second.email(), true, "N"));
        String id = identities(user).get("items").get(0).get("id").asString();
        assertThat(only.delete("/api/v1/auth/identities/" + id).status()).as("another user's").isEqualTo(404);
        Client viaSso = newClient();
        signIn(viaSso, second);

        assertThat(user.delete("/api/v1/auth/identities/" + id).status()).isEqualTo(204);

        assertThat(identities(user).get("items")).isEmpty();
        assertThat(viaSso.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(identities(only).get("items")).hasSize(1);
        assertThat(globalAudit(userId(user.email))).extracting(a -> a.action()).contains("auth.identity_unlinked");
    }

    // ---- require single sign-on ------------------------------------------------------------------------------

    /** Reads the stream until it ends; false if it is still sending after {@code within}. */
    private static boolean endsWithin(java.io.InputStream stream, java.time.Duration within) {
        var done = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try (stream) {
                stream.transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        try {
            done.get(within.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private java.io.InputStream stream(Client client, String path) throws IOException, InterruptedException {
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url(path)))
                .header("Cookie", client.cookieHeader()).build(), BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    @Test
    void anOpenStreamEndsWhenSingleSignOnBecomesRequired() throws Exception {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        Response cluster = t.owner().post(base + "/clusters", JSON.writeValueAsString(
                Map.of("name", "live", "bootstrapServers", kafkaBootstrap())));
        assertThat(cluster.status()).as(cluster.body()).isEqualTo(201);
        String path = base + "/clusters/" + cluster.json().get("id").asString() + "/stream?intervalSeconds=1";
        java.io.InputStream member = stream(userIn(t.slug(), "viewer"), path);
        java.io.InputStream owner = stream(t.owner(), path);
        assertThat(member.read()).isNotNegative();

        assertThat(t.owner().patch(base + "/settings", "{\"requireSso\":true}").status()).isEqualTo(200);

        assertThat(endsWithin(member, java.time.Duration.ofSeconds(10))).isTrue();
        assertThat(endsWithin(owner, java.time.Duration.ofSeconds(3))).as("the owner's goes on").isFalse();
        owner.close();
    }


    @Test
    void aWorkspaceCanRequireSingleSignOnWithOwnersAsTheAuditedFallback() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        Client owner = t.owner();
        Client admin = userIn(t.slug(), "admin");
        String token = admin.post(base + "/tokens", "{\"name\":\"t\",\"role\":\"viewer\"}").json().get("token").asString();
        String key = admin.post(base + "/api-keys", "{\"name\":\"k\",\"role\":\"viewer\"}").json().get("key").asString();
        assertThat(admin.get(base).status()).isEqualTo(200);

        Response on = owner.patch(base + "/settings", "{\"requireSso\":true}");
        assertThat(on.status()).as(on.body()).isEqualTo(200);
        assertThat(on.json().get("requireSso").asBoolean()).isTrue();

        for (String path : List.of(base, base + "/settings", base + "/members", base + "/invites")) {
            Response denied = admin.get(path);
            assertThat(denied.status()).as(path).isEqualTo(403);
            assertThat(denied.json().get("type").asString()).as(path).endsWith("sso-required");
        }
        assertThat(admin.bearer(token).get(base).status()).isEqualTo(200);
        assertThat(admin.bearer(key).get(base).status()).isEqualTo(200);

        Person who = person();
        assertThat(link(admin, who)).isEqualTo("/account?sso=linked");
        assertThat(admin.get(base).status()).as("linking does not change how this session began").isEqualTo(403);
        Client viaSso = newClient();
        signIn(viaSso, who);
        assertThat(viaSso.get(base).status()).isEqualTo(200);

        assertThat(owner.get(base).status()).isEqualTo(200);
        assertThat(owner.get(base + "/members").status()).isEqualTo(200);
        List<String> breakGlass = ownerTx(workspaceId(t.slug()), j -> j.sql("select actor_label from audit_events"
                + " where action = 'workspace.sso_break_glass' and workspace_id = :w")
                .param("w", workspaceId(t.slug())).query(String.class).list());
        assertThat(breakGlass).containsExactly(owner.email);

        assertThat(owner.patch(base + "/settings", "{\"requireSso\":false}").status()).isEqualTo(200);
        assertThat(admin.get(base).status()).isEqualTo(200);
    }

    @Test
    void aSingleSignOnSessionSatisfiesARequiredSecondFactor() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        Client owner = t.owner();
        Client admin = userIn(t.slug(), "admin");
        Person who = person();
        assertThat(link(admin, who)).isEqualTo("/account?sso=linked");
        String secret = owner.post("/api/v1/auth/totp/enrolment", "{}").json().get("secret").asString();
        assertThat(owner.post("/api/v1/auth/totp/enrolment/confirm",
                "{\"code\":\"" + TotpCodes.code(secret, Instant.now()) + "\"}").status()).isEqualTo(200);
        assertThat(owner.patch(base + "/settings", "{\"requireMfa\":true}").status()).isEqualTo(200);
        assertThat(admin.get(base).status()).isEqualTo(403);

        Client viaSso = newClient();
        signIn(viaSso, who);
        assertThat(viaSso.get(base).status()).isEqualTo(200);
        // The database is shared: later contexts must not find the secret.
        OWNER.sql("delete from user_totp where user_id = :u").param("u", userId(owner.email)).update();
    }

    @Test
    void anAccountProvisionedByScimIsClaimedByTheFirstVerifiedSignInAndOnlyByIt() {
        Tenant tenant = newTenant();
        String token = tenant.owner().post("/api/v1/workspaces/" + tenant.slug() + "/scim/tokens", "{}").json()
                .get("token").asString();
        Person who = person();
        Response created = newClient().bearer(token).post("/scim/v2/Users",
                JSON.writeValueAsString(java.util.Map.of("userName", who.email())));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String id = created.json().get("id").asString();

        Client unverified = newClient();
        signIn(unverified, new Person(who.sub(), who.email(), false, who.name()));
        assertThat(unverified.get("/api/v1/me").status()).isEqualTo(401);

        Client browser = newClient();
        assertThat(signIn(browser, who)).isEqualTo(SUCCESS);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(200);
        assertThat(userId(who.email()).toString()).isEqualTo(id);
        assertThat(browser.get("/api/v1/workspaces/" + tenant.slug()).status()).isEqualTo(200);

        // Now it has an identity: another subject with the same email is refused as before.
        Client second = newClient();
        signIn(second, new Person(who.sub() + "-other", who.email(), true, who.name()));
        assertThat(second.get("/api/v1/me").status()).isEqualTo(401);
    }

    @Test
    void scimAddsAnAccountOnceASignInHasVerifiedItsEmail() {
        Tenant tenant = newTenant();
        String token = tenant.owner().post("/api/v1/workspaces/" + tenant.slug() + "/scim/tokens", "{}").json()
                .get("token").asString();
        Client idp = newClient().bearer(token);

        // Linked through the provider with no domain rule, with an email it does not call verified: not proof.
        Person loose = person();
        Client unproven = signedUp(loose.email());
        IDP.person = new Person(loose.sub(), loose.email(), false, loose.name());
        link(unproven, IDP.person, "open");
        assertThat(provisionStatus(idp, loose.email())).isEqualTo(409);

        // Linking with a verified email is proof.
        Person who = person();
        Client linking = signedUp(who.email());
        link(linking, who, "test");
        assertThat(provisionStatus(idp, who.email())).isEqualTo(201);

        // A later sign-in that verifies the email proves the first account too.
        assertThat(signIn(newClient(), loose, "open")).isEqualTo(SUCCESS);
        assertThat(provisionStatus(idp, loose.email())).isEqualTo(201);
    }

    private static int provisionStatus(Client idp, String email) {
        return idp.post("/scim/v2/Users", JSON.writeValueAsString(java.util.Map.of("userName", email))).status();
    }
}
