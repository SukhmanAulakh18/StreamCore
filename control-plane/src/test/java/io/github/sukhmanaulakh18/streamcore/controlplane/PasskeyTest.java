package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import com.webauthn4j.data.AttestationConveyancePreference;
import com.webauthn4j.data.AuthenticatorSelectionCriteria;
import com.webauthn4j.data.PublicKeyCredentialCreationOptions;
import com.webauthn4j.data.PublicKeyCredentialDescriptor;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialRequestOptions;
import com.webauthn4j.data.PublicKeyCredentialRpEntity;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.PublicKeyCredentialUserEntity;
import com.webauthn4j.data.ResidentKeyRequirement;
import com.webauthn4j.data.UserVerificationRequirement;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.test.authenticator.webauthn.NoneAttestationAuthenticator;
import com.webauthn4j.test.authenticator.webauthn.WebAuthnAuthenticatorAdaptor;
import com.webauthn4j.test.client.ClientPlatform;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpCodes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** Passkeys as a second factor (ADR-0037), against webauthn4j's software authenticator, not a real device. */
@DirtiesContext
@TestPropertySource(properties = {"streamcore.auth.passkeys.rp-id=" + PasskeyTest.RP_ID,
        "streamcore.auth.passkeys.origins=" + PasskeyTest.ORIGIN})
class PasskeyTest extends IntegrationTestBase {

    static final String RP_ID = "console.example.test";
    static final String ORIGIN = "https://console.example.test";

    private static final String PASSKEYS = "/api/v1/me/second-factor/passkeys";
    private static final String LOGIN = "/api/v1/auth/login/passkey";

    /** The database is shared: later contexts with other keyrings must not find these secrets. */
    @AfterAll
    static void removeSecrets() {
        OWNER.sql("delete from webauthn_credentials").update();
        OWNER.sql("delete from user_totp").update();
    }

    /** A signed-in user with TOTP on, and their software authenticator. */
    private record Person(Client client, String secret, List<String> recoveryCodes, ClientPlatform device) {}

    private static ClientPlatform device(String origin, NoneAttestationAuthenticator authenticator) {
        return new ClientPlatform(new Origin(origin), new WebAuthnAuthenticatorAdaptor(authenticator));
    }

    private Person person() {
        Client c = signedUp(uniqueEmail());
        Response started = c.post("/api/v1/auth/totp/enrolment", "{}");
        String secret = started.json().get("secret").asString();
        Response confirmed = c.post("/api/v1/auth/totp/enrolment/confirm",
                json(Map.of("code", TotpCodes.code(secret, Instant.now()))));
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
        List<String> codes = new ArrayList<>();
        confirmed.json().get("recoveryCodes").forEach(n -> codes.add(n.asString()));
        return new Person(c, secret, codes, device(ORIGIN, new NoneAttestationAuthenticator()));
    }

    /** The next time step: confirming the enrolment used up the current one. */
    private static String nextCode(Person p) {
        return TotpCodes.code(p.secret(), Instant.now().plusSeconds(30));
    }

    private static String json(Object value) {
        return JSON.writeValueAsString(value);
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] bytes(JsonNode node) {
        return Base64.getUrlDecoder().decode(node.asString());
    }

    private static List<PublicKeyCredentialDescriptor> descriptors(JsonNode array) {
        List<PublicKeyCredentialDescriptor> out = new ArrayList<>();
        array.forEach(d -> out.add(new PublicKeyCredentialDescriptor(PublicKeyCredentialType.PUBLIC_KEY,
                bytes(d.get("id")), null)));
        return out;
    }

    /** What the browser would send back for these creation options. */
    private static Map<String, Object> create(ClientPlatform device, JsonNode o) {
        var created = device.create(new PublicKeyCredentialCreationOptions(
                new PublicKeyCredentialRpEntity(o.get("rp").get("id").asString(), o.get("rp").get("name").asString()),
                new PublicKeyCredentialUserEntity(bytes(o.get("user").get("id")), o.get("user").get("name").asString(),
                        o.get("user").get("displayName").asString()),
                new DefaultChallenge(bytes(o.get("challenge"))),
                List.of(new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY,
                        COSEAlgorithmIdentifier.ES256)),
                o.get("timeout").asLong(), descriptors(o.get("excludeCredentials")),
                new AuthenticatorSelectionCriteria(null, ResidentKeyRequirement.PREFERRED,
                        UserVerificationRequirement.REQUIRED),
                AttestationConveyancePreference.NONE, null));
        return Map.of("id", b64(created.getRawId()), "rawId", b64(created.getRawId()), "type", "public-key",
                "response", Map.of("clientDataJSON", b64(created.getResponse().getClientDataJSON()),
                        "attestationObject", b64(created.getResponse().getAttestationObject())));
    }

    private static Map<String, Object> get(ClientPlatform device, JsonNode o, UserVerificationRequirement uv) {
        var got = device.get(new PublicKeyCredentialRequestOptions(new DefaultChallenge(bytes(o.get("challenge"))),
                o.get("timeout").asLong(), o.get("rpId").asString(), descriptors(o.get("allowCredentials")), uv, null));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("clientDataJSON", b64(got.getResponse().getClientDataJSON()));
        response.put("authenticatorData", b64(got.getResponse().getAuthenticatorData()));
        response.put("signature", b64(got.getResponse().getSignature()));
        byte[] handle = got.getResponse().getUserHandle();
        if (handle != null) {
            response.put("userHandle", b64(handle));
        }
        return Map.of("id", b64(got.getRawId()), "rawId", b64(got.getRawId()), "type", "public-key",
                "response", response);
    }

    private static Response add(Person p, ClientPlatform device, String code) {
        Response options = p.client().post(PASSKEYS + "/options", "{}");
        assertThat(options.status()).as(options.body()).isEqualTo(200);
        return p.client().post(PASSKEYS,
                json(Map.of("name", "Laptop", "code", code, "credential", create(device, options.json()))));
    }

    private String registered(Person p) {
        Response added = add(p, p.device(), nextCode(p));
        assertThat(added.status()).as(added.body()).isEqualTo(201);
        return added.json().get("id").asString();
    }

    private Client passwordStep(Person p, boolean passkey) {
        Client browser = newClient();
        Response r = browser.login(p.client().email, USER_PASSWORD);
        assertThat(r.status()).as(r.body()).isEqualTo(202);
        assertThat(r.json().get("passkey").asBoolean()).isEqualTo(passkey);
        return browser;
    }

    private static JsonNode loginOptions(Client browser) {
        Response r = browser.post(LOGIN + "/options", "{}");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static Response assertion(Client browser, Map<String, Object> credential) {
        return browser.post(LOGIN, json(Map.of("credential", credential)));
    }

    private static Response signIn(Client browser, ClientPlatform device) {
        return assertion(browser, get(device, loginOptions(browser), UserVerificationRequirement.REQUIRED));
    }

    private static void assertProblem(Response r, int status, String type) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.json().get("type").asString()).endsWith("/" + type);
    }

    private static List<String> audited(String email, String action) {
        return ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select details::text from audit_events where actor_label = :who and action = :a order by id")
                    .param("who", email).param("a", action).query(String.class).list();
        });
    }

    private long passkeyRows(String email) {
        return OWNER.sql("select count(*) from webauthn_credentials where user_id = :u").param("u", userId(email))
                .query(Long.class).single();
    }

    @Test
    void aRegisteredPasskeyFinishesASignIn() {
        Person p = person();
        String email = p.client().email;
        assertThat(newClient().get("/api/v1/auth/setup").json().get("passkeys").get("available").asBoolean()).isTrue();
        passwordStep(p, false);

        JsonNode options = p.client().post(PASSKEYS + "/options", "{}").json();
        assertThat(options.get("rp").get("id").asString()).isEqualTo(RP_ID);
        assertThat(options.get("attestation").asString()).isEqualTo("none");
        assertThat(options.get("authenticatorSelection").get("userVerification").asString()).isEqualTo("required");
        assertThat(options.get("pubKeyCredParams")).hasSize(2);
        String id = registered(p);
        JsonNode list = p.client().get(PASSKEYS).json();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("id").asString()).isEqualTo(id);
        assertThat(list.get(0).get("name").asString()).isEqualTo("Laptop");
        assertThat(list.get(0).get("lastUsedAt").isNull()).isTrue();
        assertThat(p.client().post(PASSKEYS + "/options", "{}").json().get("excludeCredentials")).hasSize(1);
        assertThat(audited(email, "auth.passkey_added")).singleElement().asString().contains(id)
                .doesNotContain("credential");

        Client browser = passwordStep(p, true);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(401);
        browser.csrf = false;
        assertThat(browser.post(LOGIN + "/options", "{}").status()).as("CSRF").isEqualTo(403);
        browser.csrf = true;
        Response done = signIn(browser, p.device());
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(done.json().get("user").get("email").asString()).isEqualTo(email);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(200);
        assertThat(audited(email, "auth.login")).last().asString().contains("\"passkey\"");
        assertThat(p.client().get(PASSKEYS).json().get(0).get("lastUsedAt").isNull()).isFalse();

        // A workspace that requires a second factor accepts the passkey.
        String slug = newTenant().slug();
        OWNER.sql("insert into memberships (workspace_id, user_id, role) values (:w, :u, 'viewer')")
                .param("w", workspaceId(slug)).param("u", userId(email)).update();
        OWNER.sql("update workspaces set require_mfa = true where slug = :s").param("s", slug).update();
        Response clusters = browser.get("/api/v1/workspaces/" + slug + "/clusters");
        assertThat(clusters.status()).as(clusters.body()).isEqualTo(200);
    }

    @Test
    void aResponseFromAnotherOriginIsRefused() {
        Person p = person();
        NoneAttestationAuthenticator authenticator = new NoneAttestationAuthenticator();
        ClientPlatform phishing = device("https://console.example.test.evil.test", authenticator);
        Response refused = add(p, phishing, nextCode(p));
        assertProblem(refused, 400, "validation");
        assertThat(passkeyRows(p.client().email)).isZero();

        // The refused attempt used up the code; a real user would wait for the next one.
        OWNER.sql("update user_totp set last_step = 0 where user_id = :u").param("u", userId(p.client().email)).update();
        registered(p);
        Client browser = passwordStep(p, true);
        p.device().setOrigin(new Origin("https://evil.test"));
        assertProblem(signIn(browser, p.device()), 401, "invalid-passkey");
        p.device().setOrigin(new Origin(ORIGIN));
        assertThat(signIn(browser, p.device()).status()).isEqualTo(200);
    }

    @Test
    void anAssertionWithoutUserVerificationIsRefused() {
        Person p = person();
        registered(p);
        Client browser = passwordStep(p, true);
        assertProblem(assertion(browser,
                get(p.device(), loginOptions(browser), UserVerificationRequirement.DISCOURAGED)),
                401, "invalid-passkey");
    }

    @Test
    void aChallengeWorksOnce() {
        Person p = person();
        registered(p);
        Client first = passwordStep(p, true);
        Map<String, Object> credential = get(p.device(), loginOptions(first), UserVerificationRequirement.REQUIRED);
        assertThat(assertion(first, credential).status()).isEqualTo(200);

        Client second = passwordStep(p, true);
        assertProblem(assertion(second, credential), 401, "invalid-passkey");
        loginOptions(second);
        assertProblem(assertion(second, credential), 401, "invalid-passkey");
        assertThat(second.get("/api/v1/me").status()).isEqualTo(401);

        // An expired challenge is no better than none.
        Map<String, Object> late = get(p.device(), loginOptions(second), UserVerificationRequirement.REQUIRED);
        OWNER.sql("update webauthn_challenges set expires_at = now() - interval '1 second' where user_id = :u")
                .param("u", userId(p.client().email)).update();
        assertProblem(assertion(second, late), 401, "invalid-passkey");
    }

    @Test
    void aCounterThatGoesBackwardsIsRefusedAndAudited() {
        Person p = person();
        String id = registered(p);
        OWNER.sql("update webauthn_credentials set sign_count = 1000 where user_id = :u")
                .param("u", userId(p.client().email)).update();
        Client browser = passwordStep(p, true);
        assertProblem(signIn(browser, p.device()), 401, "invalid-passkey");
        assertThat(audited(p.client().email, "auth.passkey_counter_regressed")).singleElement().asString().contains(id);
        assertThat(audited(p.client().email, "auth.second_factor_failed")).hasSize(1);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(401);
    }

    @Test
    void fiveFailuresEndThePendingLogin() {
        Person p = person();
        registered(p);
        Client browser = passwordStep(p, true);
        p.device().setOrigin(new Origin("https://evil.test"));
        for (int i = 0; i < 4; i++) {
            assertProblem(signIn(browser, p.device()), 401, "invalid-passkey");
        }
        assertProblem(signIn(browser, p.device()), 401, "login-expired");
        limiter.reset();
        p.device().setOrigin(new Origin(ORIGIN));
        assertProblem(signIn(browser, p.device()), 401, "login-expired");
    }

    @Test
    void passkeysNeedTotpFirst() {
        Client c = signedUp(uniqueEmail());
        assertProblem(c.post(PASSKEYS + "/options", "{}"), 409, "conflict");
        assertProblem(c.post(PASSKEYS, json(Map.of("name", "x", "code", "000000", "credential",
                Map.of("rawId", "AA", "response", Map.of())))), 409, "conflict");
        assertProblem(newClient().post(LOGIN + "/options", "{}"), 401, "login-expired");
    }

    @Test
    void addingAndRemovingNeedACode() {
        Person p = person();
        String email = p.client().email;
        String wrong = "000000".equals(nextCode(p)) ? "111111" : "000000";
        assertProblem(add(p, p.device(), wrong), 400, "validation");
        assertThat(passkeyRows(email)).isZero();
        String id = registered(p);
        Client pending = passwordStep(p, true);
        JsonNode options = loginOptions(pending);

        String path = PASSKEYS + "/" + id;
        assertProblem(p.client().send("DELETE", path, json(Map.of("code", wrong))), 400, "validation");
        assertThat(p.client().send("DELETE", path, json(Map.of("code", p.recoveryCodes().get(0)))).status())
                .isEqualTo(204);
        assertThat(audited(email, "auth.passkey_removed")).singleElement().asString().contains(id);
        assertThat(passkeyRows(email)).isZero();
        passwordStep(p, false);
        assertProblem(assertion(pending, get(p.device(), options, UserVerificationRequirement.REQUIRED)),
                401, "login-expired");
    }

    @Test
    void turningTheSecondFactorOffRemovesThePasskeys() {
        Person p = person();
        registered(p);
        Response off = p.client().send("DELETE", "/api/v1/auth/totp",
                json(Map.of("password", USER_PASSWORD, "code", p.recoveryCodes().get(0))));
        assertThat(off.status()).as(off.body()).isEqualTo(204);
        assertThat(passkeyRows(p.client().email)).isZero();
        assertThat(newClient().login(p.client().email, USER_PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void anotherUsersPasskeyCannotBeUsedOrRemoved() {
        Person owner = person();
        String id = registered(owner);
        Person other = person();
        registered(other);

        assertThat(other.client().get(PASSKEYS).body()).doesNotContain(id);
        assertProblem(other.client().send("DELETE", PASSKEYS + "/" + id,
                json(Map.of("code", other.recoveryCodes().get(0)))), 404, "not-found");
        assertThat(passkeyRows(owner.client().email)).isEqualTo(1);

        Client browser = passwordStep(other, true);
        JsonNode options = loginOptions(browser);
        Client ownerBrowser = passwordStep(owner, true);
        JsonNode ownerOptions = loginOptions(ownerBrowser);
        // The owner's authenticator answering the other user's challenge.
        var stolen = JSON.valueToTree(ownerOptions);
        ((tools.jackson.databind.node.ObjectNode) stolen).set("challenge", options.get("challenge"));
        assertProblem(assertion(browser, get(owner.device(), stolen, UserVerificationRequirement.REQUIRED)),
                401, "invalid-passkey");
    }
}
