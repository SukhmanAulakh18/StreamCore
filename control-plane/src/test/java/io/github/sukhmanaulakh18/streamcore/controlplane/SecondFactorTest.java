package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpCodes;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialMaintenance;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.KeyringKeyWrapper;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceAccessInterceptor;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;

/** The TOTP second factor (ADR-0029, M12.2): enrolment, the second login step, recovery codes and require-MFA. */
// Its own context (a controllable clock); closed afterwards so its connection pool does not add to the others.
@DirtiesContext
@Import(SecondFactorTest.TestClock.class)
@ExtendWith(OutputCaptureExtension.class)
class SecondFactorTest extends IntegrationTestBase {

    private static final String TOTP = "/api/v1/auth/totp";
    private static final String LOGIN_TOTP = "/api/v1/auth/login/totp";

    /** Stands still unless a test moves it, so no code straddles a 30 second step by chance. */
    static final class SteppedClock extends Clock {
        private volatile Instant now = Instant.now();

        void reset() {
            now = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 30 * 30 + 15);
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now.truncatedTo(ChronoUnit.MICROS);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @TestConfiguration
    static class TestClock {
        @Bean
        @Primary
        SteppedClock steppedClock() {
            return new SteppedClock();
        }
    }

    @Autowired
    SteppedClock clock;
    @Autowired
    ClusterRepository clusters;
    @Autowired
    WorkspaceRepository workspaces;
    @Autowired
    WorkspaceTx tx;
    @Autowired
    WebhookRepository webhooks;
    @Autowired
    TotpRepository totp;
    @Autowired
    WorkspaceAccessInterceptor access;

    @BeforeEach
    void resetClock() {
        clock.reset();
    }

    /** The database is shared: later contexts with other keyrings must not find these secrets. */
    @AfterAll
    static void removeSecrets() {
        OWNER.sql("delete from user_totp").update();
    }

    private record Factor(String secret, List<String> recoveryCodes) {}

    private String code(Factor f) {
        return code(f.secret(), 0);
    }

    private String code(String secret, int stepsFromNow) {
        return TotpCodes.code(secret, clock.instant().plusSeconds(30L * stepsFromNow));
    }

    /** A code the server has not seen: the next time step. */
    private String fresh(Factor f) {
        clock.advance(Duration.ofSeconds(30));
        return code(f);
    }

    private String wrong(Factor f) {
        List<String> right = List.of(code(f.secret(), -1), code(f.secret(), 0), code(f.secret(), 1));
        return List.of("000000", "111111", "222222", "333333").stream().filter(c -> !right.contains(c)).findFirst()
                .orElseThrow();
    }

    private static String body(Object... pairs) {
        var map = new java.util.LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return JSON.writeValueAsString(map);
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    private static String type(Response r) {
        String type = r.json().get("type").asString();
        return type.substring(type.lastIndexOf('/') + 1);
    }

    private Factor enrol(Client c) {
        Response started = c.post(TOTP + "/enrolment", "{}");
        assertThat(started.status()).as(started.body()).isEqualTo(200);
        String secret = started.json().get("secret").asString();
        Response confirmed = c.post(TOTP + "/enrolment/confirm", body("code", code(secret, 0)));
        assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
        return new Factor(secret, strings(confirmed.json().get("recoveryCodes")));
    }

    /** A password login that must stop at the second factor. */
    private Client passwordStep(String email) {
        Client c = newClient();
        Response r = c.login(email, USER_PASSWORD);
        assertThat(r.status()).as(r.body()).isEqualTo(202);
        assertThat(r.json().get("secondFactorRequired").asBoolean()).isTrue();
        return c;
    }

    private Response second(Client c, String field, String value) {
        return c.post(LOGIN_TOTP, body(field, value));
    }

    private List<String> audited(String email, String action) {
        return globalAudit("select details::text from audit_events where actor_label = :who and action = '" + action
                + "' order by id", email);
    }

    /** Sign-in events are on the global chain, which row-level security shows only on request. */
    private static List<String> globalAudit(String sql, Object who) {
        return ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql(sql).param("who", who).query(String.class).list();
        });
    }

    @Test
    void passkeyEndpointsDoNotExistUntilPasskeysAreConfigured() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        String passkeys = "/api/v1/me/second-factor/passkeys";
        String credential = body("credential", Map.of("rawId", "AA", "response", Map.of()));

        assertThat(user.get("/api/v1/auth/setup").json().get("passkeys").get("available").asBoolean()).isFalse();
        assertThat(user.get(passkeys).status()).isEqualTo(404);
        assertThat(user.post(passkeys + "/options", "{}").status()).isEqualTo(404);
        assertThat(user.post(passkeys, body("name", "x", "code", "000000")).status()).isEqualTo(404);
        assertThat(user.send("DELETE", passkeys + "/" + java.util.UUID.randomUUID(), body("code", "000000")).status())
                .isEqualTo(404);
        Client browser = passwordStep(user.email);
        assertThat(browser.post("/api/v1/auth/login/passkey/options", "{}").status()).isEqualTo(404);
        assertThat(browser.post("/api/v1/auth/login/passkey", credential).status()).isEqualTo(404);
        assertThat(second(browser, "recoveryCode", f.recoveryCodes().get(0)).status()).isEqualTo(200);
    }

    // ---- enrolment -------------------------------------------------------------------------------------------

    @Test
    void enrolmentTakesEffectOnlyAfterACodeFromTheNewSecret() {
        Client user = signedUp(uniqueEmail());
        assertThat(user.get(TOTP).json().get("enabled").asBoolean()).isFalse();

        JsonNode started = user.post(TOTP + "/enrolment", "{}").json();
        String secret = started.get("secret").asString();
        assertThat(secret).matches("[A-Z2-7]{32}");
        assertThat(started.get("otpauthUri").asString()).startsWith("otpauth://totp/StreamCore:")
                .contains(user.email.replace("@", "%40"), "secret=" + secret, "issuer=StreamCore");
        assertThat(newClient().login(user.email, USER_PASSWORD).status()).as("still pending").isEqualTo(200);
        assertThat(user.get(TOTP).json().get("enabled").asBoolean()).isFalse();

        Response bad = user.post(TOTP + "/enrolment/confirm", body("code", wrong(new Factor(secret, List.of()))));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body()).contains("\"code\"");

        Response done = user.post(TOTP + "/enrolment/confirm", body("code", code(secret, 0)));
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        List<String> codes = strings(done.json().get("recoveryCodes"));
        assertThat(codes).hasSize(10).doesNotHaveDuplicates()
                .allMatch(c -> c.matches("[A-Z2-7]{4}(-[A-Z2-7]{4}){3}"));
        JsonNode status = user.get(TOTP).json();
        assertThat(status.get("enabled").asBoolean()).isTrue();
        assertThat(status.get("recoveryCodesRemaining").asInt()).isEqualTo(10);
        byte[] stored = OWNER.sql("select secret_ciphertext from user_totp where user_id = :u")
                .param("u", userId(user.email)).query((rs, i) -> rs.getBytes(1)).single();
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret);
    }

    // ---- the second login step -------------------------------------------------------------------------------

    @Test
    void aPasswordAloneDoesNotSignIn() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        clock.advance(Duration.ofSeconds(30));

        Client browser = passwordStep(user.email);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(401);
        String pending = browser.cookie("SC_SESSION");

        browser.csrf = false;
        assertThat(second(browser, "code", code(f)).status()).as("CSRF").isEqualTo(403);
        browser.csrf = true;
        Response bad = second(browser, "code", wrong(f));
        assertThat(bad.status()).isEqualTo(401);
        assertThat(type(bad)).isEqualTo("invalid-code");
        assertThat(second(newClient(), "code", code(f)).status()).as("another browser").isEqualTo(401);
        assertThat(browser.post(LOGIN_TOTP, "{}").status()).isEqualTo(400);

        Response ok = second(browser, "code", code(f));
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(ok.json().get("user").get("email").asString()).isEqualTo(user.email);
        assertThat(browser.get("/api/v1/me").status()).isEqualTo(200);
        assertThat(browser.cookie("SC_SESSION")).isNotEqualTo(pending);
        Client old = newClient();
        old.setCookie("SC_SESSION", pending);
        assertThat(old.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(audited(user.email, "auth.login")).singleElement().asString().contains("totp");
    }

    @Test
    void aCodeWorksOnceAndOnlyWithinOneStepOfNow() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        clock.advance(Duration.ofSeconds(90));

        String used = code(f);
        assertThat(second(passwordStep(user.email), "code", used).status()).isEqualTo(200);
        Response replay = second(passwordStep(user.email), "code", used);
        assertThat(replay.status()).isEqualTo(401);
        assertThat(type(replay)).isEqualTo("invalid-code");

        for (int offset : new int[] {-1, 1}) {
            limiter.reset();
            clock.advance(Duration.ofSeconds(90));
            assertThat(second(passwordStep(user.email), "code", code(f.secret(), offset)).status())
                    .as("offset %d", offset).isEqualTo(200);
        }
        for (int offset : new int[] {-2, 2}) {
            limiter.reset();
            clock.advance(Duration.ofSeconds(150));
            assertThat(second(passwordStep(user.email), "code", code(f.secret(), offset)).status())
                    .as("offset %d", offset).isEqualTo(401);
        }
    }

    @Test
    void aRecoveryCodeWorksOnce() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        String recovery = f.recoveryCodes().get(0);

        Client browser = passwordStep(user.email);
        Response ok = second(browser, "recoveryCode", recovery.toLowerCase().replace("-", " "));
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(browser.get(TOTP).json().get("recoveryCodesRemaining").asInt()).isEqualTo(9);
        assertThat(audited(user.email, "auth.recovery_code_used")).hasSize(1);

        assertThat(second(passwordStep(user.email), "recoveryCode", recovery).status()).isEqualTo(401);
        assertThat(second(passwordStep(user.email), "recoveryCode", "AAAA-AAAA-AAAA-AAAA").status()).isEqualTo(401);
        assertThat(second(passwordStep(user.email), "recoveryCode", f.recoveryCodes().get(1)).status()).isEqualTo(200);
    }

    @Test
    void fiveFailuresEndThePendingLogin() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        clock.advance(Duration.ofSeconds(30));
        Client browser = passwordStep(user.email);
        for (int i = 1; i <= 5; i++) {
            limiter.reset();
            Response r = second(browser, "code", wrong(f));
            assertThat(r.status()).isEqualTo(401);
            assertThat(type(r)).as("failure %d", i).isEqualTo(i < 5 ? "invalid-code" : "login-expired");
        }
        limiter.reset();
        Response right = second(browser, "code", code(f));
        assertThat(right.status()).isEqualTo(401);
        assertThat(type(right)).isEqualTo("login-expired");
    }

    @Test
    void aPendingLoginExpiresAfterFiveMinutes() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        Client early = passwordStep(user.email);
        Client late = passwordStep(user.email);
        clock.advance(Duration.ofMinutes(5).minusSeconds(1));
        assertThat(second(early, "code", code(f)).status()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(31));
        Response r = second(late, "code", code(f));
        assertThat(r.status()).isEqualTo(401);
        assertThat(type(r)).isEqualTo("login-expired");
    }

    @Test
    void wrongCodesCountAgainstTheAccountAndTheAddress() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        Client other = signedUp(uniqueEmail());
        limiter.reset();
        clock.advance(Duration.ofSeconds(30));

        // The address counter is removed each time, so only the account's can refuse. A right password in between does
        // not wipe it.
        for (int i = 0; i < 5; i++) {
            assertThat(second(passwordStep(user.email), "code", wrong(f)).status()).isEqualTo(401);
            OWNER.sql("delete from login_attempts where kind = 'ip'").update();
        }
        assertThat(newClient().login(user.email, USER_PASSWORD).status()).as("account").isEqualTo(429);
        assertThat(newClient().login(other.email, USER_PASSWORD).status()).isEqualTo(200);

        // And the other way round: only the address counter is left.
        limiter.reset();
        for (int i = 0; i < 5; i++) {
            assertThat(second(passwordStep(user.email), "code", wrong(f)).status()).isEqualTo(401);
            OWNER.sql("delete from login_attempts where kind = 'email'").update();
        }
        assertThat(newClient().login(other.email, USER_PASSWORD).status()).as("address").isEqualTo(429);
    }

    @Test
    void aPasswordChangeEndsPendingLogins() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        clock.advance(Duration.ofSeconds(30));
        Client pending = passwordStep(user.email);
        assertThat(user.post("/api/v1/auth/password",
                body("currentPassword", USER_PASSWORD, "newPassword", "another-long-password-2")).status())
                .isEqualTo(204);
        assertThat(second(pending, "code", code(f)).status()).isEqualTo(401);
    }

    // ---- changing the factor ---------------------------------------------------------------------------------

    @Test
    void replacingRegeneratingAndTurningOffNeedProof() {
        Client user = signedUp(uniqueEmail());
        Factor first = enrol(user);
        Client elsewhere = passwordStep(user.email);
        assertThat(second(elsewhere, "code", fresh(first)).status()).isEqualTo(200);

        assertThat(user.post(TOTP + "/enrolment", "{}").status()).isEqualTo(400);
        assertThat(user.post(TOTP + "/enrolment", body("code", wrong(first))).status()).isEqualTo(400);
        limiter.reset();
        Response again = user.post(TOTP + "/enrolment", body("code", fresh(first)));
        assertThat(again.status()).as(again.body()).isEqualTo(200);
        String secret = again.json().get("secret").asString();
        assertThat(secret).isNotEqualTo(first.secret());
        // The old one still works until the new one is confirmed.
        assertThat(second(passwordStep(user.email), "code", fresh(first)).status()).isEqualTo(200);
        Response confirmed = user.post(TOTP + "/enrolment/confirm", body("code", code(secret, 0)));
        assertThat(confirmed.status()).isEqualTo(200);
        Factor next = new Factor(secret, strings(confirmed.json().get("recoveryCodes")));
        assertThat(second(passwordStep(user.email), "recoveryCode", first.recoveryCodes().get(0)).status())
                .isEqualTo(401);

        limiter.reset();
        assertThat(user.post(TOTP + "/recovery-codes", body("code", wrong(next))).status()).isEqualTo(400);
        Response regenerated = user.post(TOTP + "/recovery-codes", body("code", fresh(next)));
        assertThat(regenerated.status()).as(regenerated.body()).isEqualTo(200);
        List<String> codes = strings(regenerated.json().get("recoveryCodes"));
        assertThat(codes).hasSize(10).doesNotContainAnyElementsOf(next.recoveryCodes());
        assertThat(second(passwordStep(user.email), "recoveryCode", next.recoveryCodes().get(0)).status())
                .isEqualTo(401);

        limiter.reset();
        Response noPassword = user.send("DELETE", TOTP, body("password", "not-the-password", "code", fresh(next)));
        assertThat(noPassword.status()).isEqualTo(400);
        assertThat(noPassword.body()).contains("\"password\"");
        Response noCode = user.send("DELETE", TOTP, body("password", USER_PASSWORD, "code", wrong(next)));
        assertThat(noCode.status()).isEqualTo(400);
        assertThat(noCode.body()).contains("\"code\"");
        limiter.reset();
        assertThat(elsewhere.get("/api/v1/me").status()).isEqualTo(200);
        // A recovery code serves when the device is lost.
        assertThat(user.send("DELETE", TOTP, body("password", USER_PASSWORD, "code", codes.get(0))).status())
                .isEqualTo(204);

        assertThat(elsewhere.get("/api/v1/me").status()).as("other sessions end").isEqualTo(401);
        assertThat(user.get(TOTP).json().get("enabled").asBoolean()).isFalse();
        assertThat(newClient().login(user.email, USER_PASSWORD).status()).isEqualTo(200);
        assertThat(audited(user.email, "auth.totp_disabled")).hasSize(1);
        assertThat(audited(user.email, "auth.recovery_codes_regenerated")).hasSize(1);
    }

    @Test
    void codeChecksByASignedInUserAreRateLimited() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        limiter.reset();
        String right = fresh(f);
        for (int i = 0; i < 5; i++) {
            assertThat(user.post(TOTP + "/recovery-codes", body("code", wrong(f))).status()).isEqualTo(400);
        }
        assertThat(user.post(TOTP + "/recovery-codes", body("code", right)).status()).isEqualTo(429);
    }

    // ---- require-MFA ------------------------------------------------------------------------------------------

    @Test
    void aWorkspaceCanRequireASecondFactorWithOwnersAsTheAuditedFallback() {
        Tenant t = newTenant();
        String base = "/api/v1/workspaces/" + t.slug();
        Client owner = t.owner();
        Client secondOwner = userIn(t.slug(), "owner");
        Client admin = userIn(t.slug(), "admin");
        String token = admin.post(base + "/tokens", "{\"name\":\"t\",\"role\":\"viewer\"}").json().get("token").asString();
        String key = admin.post(base + "/api-keys", "{\"name\":\"k\",\"role\":\"viewer\"}").json().get("key").asString();

        Response refused = owner.patch(base + "/settings", "{\"requireMfa\":true}");
        assertThat(refused.status()).as(refused.body()).isEqualTo(409);
        assertThat(refused.body()).contains("second factor");
        assertThat(owner.get(base + "/settings").json().get("requireMfa").asBoolean()).isFalse();

        enrol(owner);
        BooleanSupplier stream = continuing(t.slug(), admin);
        assertThat(stream.getAsBoolean()).isTrue();
        Response on = owner.patch(base + "/settings", "{\"requireMfa\":true}");
        assertThat(on.status()).as(on.body()).isEqualTo(200);
        assertThat(on.json().get("requireMfa").asBoolean()).isTrue();
        assertThat(stream.getAsBoolean()).as("an open stream of a member without a factor ends").isFalse();

        for (String path : List.of(base, base + "/settings", base + "/members", base + "/invites")) {
            Response denied = admin.get(path);
            assertThat(denied.status()).as(path).isEqualTo(403);
            assertThat(type(denied)).as(path).isEqualTo("mfa-required");
        }
        assertThat(admin.bearer(token).get(base).status()).isEqualTo(200);
        assertThat(admin.bearer(key).get(base).status()).isEqualTo(200);

        // Enrolling satisfies the requirement in the session that did it.
        Factor f = enrol(admin);
        assertThat(admin.get(base).status()).isEqualTo(200);
        for (var login : List.of(Map.entry("code", fresh(f)), Map.entry("recoveryCode", f.recoveryCodes().get(0)))) {
            Client browser = passwordStep(admin.email);
            assertThat(second(browser, login.getKey(), login.getValue()).status()).isEqualTo(200);
            assertThat(browser.get(base).status()).as(login.getKey()).isEqualTo(200);
        }

        assertThat(owner.get(base).status()).isEqualTo(200);
        assertThat(breakGlass(t.slug())).as("an owner with a factor is not a fallback").isEmpty();
        assertThat(secondOwner.get(base).status()).isEqualTo(200);
        assertThat(secondOwner.get(base + "/members").status()).isEqualTo(200);
        assertThat(breakGlass(t.slug())).containsExactly(secondOwner.email);

        assertThat(secondOwner.patch(base + "/settings", "{\"requireMfa\":false}").status()).isEqualTo(200);
    }

    private List<String> breakGlass(String slug) {
        return ownerTx(workspaceId(slug), j -> j.sql("select actor_label from audit_events"
                        + " where action = 'workspace.mfa_break_glass' and workspace_id = :w")
                .param("w", workspaceId(slug)).query(String.class).list());
    }

    private BooleanSupplier continuing(String slug, Client member) {
        var user = new Caller.User(userId(member.email), member.email, "x");
        return access.continuingAccess(new MockHttpServletRequest(),
                new WorkspaceContext(workspaceId(slug), slug, Role.ADMIN, user));
    }

    // ---- keys, logs, audit ------------------------------------------------------------------------------------

    private CredentialMaintenance maintenance(String keys) {
        Keyring keyring = Keyring.parse(keys);
        return new CredentialMaintenance(keyring, new CredentialCipher(new KeyringKeyWrapper(keyring)), clusters,
                workspaces, tx, webhooks, totp);
    }

    private List<String> keyIds(String email) {
        return OWNER.sql("select concat_ws(',', secret_key_id, pending_key_id) from user_totp where user_id = :u")
                .param("u", userId(email)).query(String.class).list();
    }

    @Test
    void keyRotationRewrapsActiveAndPendingSecrets() {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        Client waiting = signedUp(uniqueEmail());
        String pending = waiting.post(TOTP + "/enrolment", "{}").json().get("secret").asString();
        String rotated = "test-2:" + java.util.Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes());
        try {
            maintenance(rotated + "," + TEST_KEYRING).rewrapAll();
            assertThat(keyIds(user.email)).containsExactly("test-2");
            assertThat(keyIds(waiting.email)).containsExactly("test-2");
        } finally {
            maintenance(TEST_KEYRING + "," + rotated).rewrapAll();
        }
        assertThat(keyIds(user.email)).containsExactly("test-1");
        assertThat(second(passwordStep(user.email), "code", fresh(f)).status()).isEqualTo(200);
        assertThat(waiting.post(TOTP + "/enrolment/confirm", body("code", code(pending, 0))).status()).isEqualTo(200);
    }

    @Test
    void startupRefusesAKeyringThatCannotReadATotpSecret() {
        Client user = signedUp(uniqueEmail());
        enrol(user);
        maintenance(TEST_KEYRING).verifyKeyring();
        OWNER.sql("update user_totp set secret_key_id = 'gone' where user_id = :u").param("u", userId(user.email)).update();
        try {
            assertThatThrownBy(() -> maintenance(TEST_KEYRING).verifyKeyring())
                    .isInstanceOf(CredentialCryptoException.class).hasMessageContaining("'gone'");
        } finally {
            OWNER.sql("delete from user_totp where user_id = :u").param("u", userId(user.email)).update();
        }
    }

    @Test
    void secretsAndCodesStayOutOfLogsAndTheAuditLog(CapturedOutput output) {
        Client user = signedUp(uniqueEmail());
        Factor f = enrol(user);
        String bad = wrong(f);
        String good = fresh(f);
        Client browser = passwordStep(user.email);
        second(browser, "code", bad);
        assertThat(second(browser, "code", good).status()).isEqualTo(200);
        assertThat(second(passwordStep(user.email), "recoveryCode", f.recoveryCodes().get(0)).status()).isEqualTo(200);
        String regenerating = fresh(f);
        List<String> codes = strings(browser.post(TOTP + "/recovery-codes", body("code", regenerating)).json()
                .get("recoveryCodes"));
        assertThat(codes).hasSize(10);
        assertThat(browser.send("DELETE", TOTP, body("password", USER_PASSWORD, "code", fresh(f))).status())
                .isEqualTo(204);

        List<String> rows = globalAudit("select concat_ws(' ', actor_label, action, target, details::text)"
                + " from audit_events where actor_id = :who order by id", userId(user.email));
        String auditText = String.join("\n", rows);
        assertThat(auditText).contains("auth.totp_enrolment_started", "auth.totp_enabled", "auth.second_factor_failed",
                "auth.login", "auth.recovery_code_used", "auth.recovery_codes_regenerated", "auth.totp_disabled");
        List<String> secrets = new ArrayList<>(List.of(f.secret(), bad, good, regenerating, USER_PASSWORD));
        secrets.addAll(f.recoveryCodes());
        secrets.addAll(codes);
        f.recoveryCodes().forEach(c -> secrets.add(c.replace("-", "")));
        // Timestamps, ids and ports hold digit runs, so a six digit code is looked for as a word on its own.
        for (String secret : secrets) {
            String word = "(?s).*(?<![\\w.])" + java.util.regex.Pattern.quote(secret) + "(?![\\w.]).*";
            assertThat(auditText.matches(word)).as("audit holds %s", secret).isFalse();
            assertThat(output.getAll().matches(word)).as("logs hold %s", secret).isFalse();
        }
    }
}
