package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.LoginRateLimiter;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.PasswordService;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.TestPropertySource;

/** The default registration mode (ADR-0016). Runs in its own application context against an emptied users table. */
@TestPropertySource(properties = "streamcore.auth.registration=first-user-only")
class FirstUserOnlyTest extends IntegrationTestBase {

    @MockitoSpyBean
    PasswordService passwords;

    @Autowired
    LoginRateLimiter registrationLimiter;

    @BeforeEach
    void noUsers() {
        OWNER.sql("truncate users cascade").update();
    }

    private static String registration(String email, String token) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(Map.of("email", email, "password", USER_PASSWORD, "displayName", "N"));
        if (token != null) {
            m.put("inviteToken", token);
        }
        return JSON.writeValueAsString(m);
    }

    @Test
    void firstUserOwnsEveryWorkspaceThenSelfRegistrationIsClosedButInvitesWork() {
        assertThat(newClient().get("/api/v1/auth/setup").json().get("registrationOpen").asBoolean()).isTrue();
        Client first = newClient();
        Response r = first.post("/api/v1/auth/register", registration("first@example.test", null));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("workspaces")).isNotEmpty();
        r.json().get("workspaces").forEach(m -> assertThat(m.get("role").asString()).isEqualTo("owner"));
        assertThat(r.json().get("workspaces").toString()).contains("\"slug\":\"local\"");

        assertThat(newClient().get("/api/v1/auth/setup").json().get("registrationOpen").asBoolean()).isFalse();
        assertThat(newClient().post("/api/v1/auth/register", registration("second@example.test", null)).status()).isEqualTo(403);
        // does not reveal whether the email exists
        assertThat(newClient().post("/api/v1/auth/register", registration("first@example.test", null)).status()).isEqualTo(403);

        Response invite = first.post("/api/v1/workspaces/local/invites", "{\"role\":\"operator\",\"note\":\"for second\"}");
        assertThat(invite.status()).isEqualTo(201);
        String token = invite.json().get("token").asString();
        assertThat(invite.json().get("url").asString()).isEqualTo("/invite/" + token);
        assertThat(OWNER.sql("select count(*) from invites where token_hash = decode(:t, 'hex')")
                .param("t", java.util.HexFormat.of().formatHex(
                        io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeys.sha256(token.getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .query(Long.class).single()).isEqualTo(1L);

        Client second = newClient();
        Response joined = second.post("/api/v1/auth/register", registration("second@example.test", token));
        assertThat(joined.status()).isEqualTo(201);
        assertThat(joined.json().get("workspaces").get(0).get("role").asString()).isEqualTo("operator");
        // an invite is single use, and a used one looks like an unknown one
        Response used = newClient().post("/api/v1/auth/register", registration("third@example.test", token));
        Response unknown = newClient().post("/api/v1/auth/register", registration("third@example.test", "x".repeat(43)));
        assertThat(used.status()).isEqualTo(404);
        assertThat(used.body()).isEqualTo(unknown.body());
        // 409 for an existing email only with a valid invite
        String token2 = first.post("/api/v1/workspaces/local/invites", "{\"role\":\"viewer\"}").json().get("token").asString();
        assertThat(newClient().post("/api/v1/auth/register", registration("second@example.test", token2)).status()).isEqualTo(409);
    }

    @Test
    void closedRegistrationIsRefusedBeforeHashingAndRepeatedRefusalsAreRateLimited() {
        assertThat(newClient().post("/api/v1/auth/register", registration("first@example.test", null)).status()).isEqualTo(201);
        Mockito.clearInvocations(passwords);
        registrationLimiter.reset();

        assertThat(newClient().post("/api/v1/auth/register", registration("second@example.test", null)).status()).isEqualTo(403);
        assertThat(newClient().post("/api/v1/auth/register", registration("third@example.test", "y".repeat(43))).status()).isEqualTo(404);
        Mockito.verify(passwords, Mockito.never()).hash(Mockito.anyString());

        for (int i = 0; i < 3; i++) {
            assertThat(newClient().post("/api/v1/auth/register", registration("second@example.test", null)).status()).isEqualTo(403);
        }
        assertThat(newClient().post("/api/v1/auth/register", registration("second@example.test", null)).status()).isEqualTo(429);
        Mockito.verify(passwords, Mockito.never()).hash(Mockito.anyString());
    }
}
