package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpCodes;
import io.github.sukhmanaulakh18.streamcore.controlplane.operator.OperatorCommand;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

/** The operator command (second factor and password reset) and the password policy on every path that sets one. */
@DirtiesContext
class AccountRecoveryTest extends IntegrationTestBase {

    private static final String RESET = "/api/v1/auth/password-reset";
    private static final String NEW_PASSWORD = "a-much-better-passphrase-7";

    private record Run(int code, String out, String err) {}

    private static Run operator(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = OperatorCommand.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=streamcore_app", "--spring.datasource.password=" + APP_PASSWORD,
                // Keep this JVM's logging as the other tests expect it.
                "--logging.level.root=INFO");
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static String json(Object... pairs) {
        var map = new java.util.LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return JSON.writeValueAsString(map);
    }

    private List<String> auditActors(String action, UUID user) {
        return ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select actor_label from audit_events where action = :a and target = :t")
                    .param("a", action).param("t", user.toString()).query(String.class).list();
        });
    }

    private long rows(String table, UUID user) {
        return OWNER.sql("select count(*) from " + table + " where user_id = :u").param("u", user)
                .query(Long.class).single();
    }

    private static String linkToken(Run run) {
        assertThat(run.code()).as(run.err()).isZero();
        String link = run.out().lines().findFirst().orElseThrow();
        assertThat(link).startsWith("https://streamcore.example/reset-password#token=");
        return link.substring(link.indexOf('=') + 1);
    }

    private Run resetLink(String email) {
        return operator("reset-password-link", email, "--by", "ops", "--url", "https://streamcore.example/");
    }

    @Test
    void anOperatorTurnsALostSecondFactorOff() {
        Client user = signedUp(uniqueEmail());
        UUID id = userId(user.email);
        String secret = user.post("/api/v1/auth/totp/enrolment", "{}").json().get("secret").asString();
        assertThat(user.post("/api/v1/auth/totp/enrolment/confirm",
                json("code", TotpCodes.code(secret, Instant.now()))).status()).isEqualTo(200);
        assertThat(rows("totp_recovery_codes", id)).isEqualTo(10);

        Run run = operator("reset-second-factor", user.email.toUpperCase(java.util.Locale.ROOT), "--by", "ops");

        assertThat(run.code()).as(run.err()).isZero();
        assertThat(rows("user_totp", id)).isZero();
        assertThat(rows("totp_recovery_codes", id)).isZero();
        assertThat(user.get("/api/v1/me").status()).as("sessions ended").isEqualTo(401);
        assertThat(newClient().login(user.email, USER_PASSWORD).body()).doesNotContain("secondFactorRequired");
        assertThat(auditActors("auth.second_factor_reset", id)).containsExactly("operator:ops");

        Run again = operator("reset-second-factor", user.email, "--by", "ops");
        assertThat(again.code()).isEqualTo(1);
        assertThat(again.err()).contains("no second factor");
    }

    @Test
    void theOperatorCommandNeedsAKnownAccountAndSaysWhoRunsIt() {
        Client user = signedUp(uniqueEmail());
        assertThat(operator("reset-password-link", user.email).code()).isEqualTo(2);
        assertThat(operator("delete-everything", user.email, "--by", "ops").code()).isEqualTo(2);
        assertThat(resetLink("nobody@example.test").code()).isEqualTo(1);
        OWNER.sql("update users set password_hash = null where email = :e").param("e", user.email).update();
        assertThat(resetLink(user.email).err()).contains("single sign-on");
    }

    @Test
    void aResetLinkWorksOnceAndEndsEverySession() {
        Client user = userIn("local", "operator");
        UUID id = userId(user.email);
        Response created = user.post("/api/v1/workspaces/local/tokens", json("name", "laptop", "role", "viewer"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Client withToken = newClient().bearer(created.json().get("token").asString());
        Client withKey = newClient().bearer(apiKey(localOwner(), "local", "viewer"));
        String clusters = "/api/v1/workspaces/local/clusters";
        assertThat(withToken.get(clusters).status()).isEqualTo(200);
        String token = linkToken(resetLink(user.email));
        byte[] stored = OWNER.sql("select token_hash from password_reset_tokens where user_id = :u").param("u", id)
                .query((rs, i) -> rs.getBytes(1)).single();
        assertThat(stored).hasSize(32);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(token);

        Response weak = newClient().post(RESET, json("token", token, "newPassword", "password1234"));
        assertThat(weak.status()).isEqualTo(400);
        assertThat(weak.body()).contains("too common");
        assertThat(user.get("/api/v1/me").status()).as("a refused password changes nothing").isEqualTo(200);

        Response done = newClient().post(RESET, json("token", token, "newPassword", NEW_PASSWORD));
        assertThat(done.status()).as(done.body()).isEqualTo(204);
        assertThat(user.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(withToken.get(clusters).status()).as("personal access tokens are revoked").isEqualTo(401);
        assertThat(withKey.get(clusters).status()).as("workspace API keys stay").isEqualTo(200);
        assertThat(newClient().login(user.email, USER_PASSWORD).status()).isEqualTo(401);
        assertThat(newClient().login(user.email, NEW_PASSWORD).status()).isEqualTo(200);
        assertThat(newClient().post(RESET, json("token", token, "newPassword", NEW_PASSWORD + "x")).status())
                .as("single use").isEqualTo(400);
        assertThat(auditActors("auth.password_reset_link_created", id)).containsExactly("operator:ops");
        assertThat(auditActors("auth.password_reset", id)).containsExactly(user.email);
    }

    @Test
    void anExpiredOrReplacedResetLinkIsRefused() {
        Client user = signedUp(uniqueEmail());
        String first = linkToken(resetLink(user.email));
        String second = linkToken(resetLink(user.email));
        assertThat(newClient().post(RESET, json("token", first, "newPassword", NEW_PASSWORD)).status()).isEqualTo(400);

        long minutes = OWNER.sql("select round(extract(epoch from expires_at - created_at) / 60)::bigint"
                        + " from password_reset_tokens where user_id = :u")
                .param("u", userId(user.email)).query(Long.class).single();
        assertThat(minutes).isBetween(29L, 30L);
        OWNER.sql("update password_reset_tokens set expires_at = now() - interval '1 second' where user_id = :u")
                .param("u", userId(user.email)).update();
        assertThat(newClient().post(RESET, json("token", second, "newPassword", NEW_PASSWORD)).status()).isEqualTo(400);
        assertThat(user.get("/api/v1/me").status()).isEqualTo(200);
    }

    @Test
    void aDressedUpCommonPasswordIsRefusedOnRegistrationAndPasswordChange() {
        List<Integer> statuses = new ArrayList<>();
        Response register = newClient().post("/api/v1/auth/register",
                JSON.writeValueAsString(Map.of("email", uniqueEmail(), "password", "password1234", "displayName", "T")));
        assertThat(register.body()).contains("too common");
        statuses.add(register.status());

        Client user = signedUp(uniqueEmail());
        statuses.add(user.post("/api/v1/auth/password",
                json("currentPassword", USER_PASSWORD, "newPassword", "password1234")).status());
        assertThat(statuses).containsExactly(400, 400);
    }
}
