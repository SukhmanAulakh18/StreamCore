package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.LoginRateLimiter;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** The one-time setup token of the first account (ADR-0024, threat T-21), against an emptied users table. */
@TestPropertySource(properties = {
        "streamcore.auth.registration=first-user-only",
        "streamcore.auth.setup-token=" + SetupTokenTest.TOKEN})
class SetupTokenTest extends IntegrationTestBase {

    static final String TOKEN = "setup-token-for-tests-0123456789abcdef";

    @Autowired
    LoginRateLimiter registrationLimiter;

    @BeforeEach
    void noUsers() {
        OWNER.sql("truncate users cascade").update();
        registrationLimiter.reset();
    }

    private static String registration(String email, String setupToken, String inviteToken) {
        Map<String, Object> m = new LinkedHashMap<>(Map.of("email", email, "password", USER_PASSWORD, "displayName", "N"));
        if (setupToken != null) {
            m.put("setupToken", setupToken);
        }
        if (inviteToken != null) {
            m.put("inviteToken", inviteToken);
        }
        return JSON.writeValueAsString(m);
    }

    private Response register(Client client, String email, String setupToken) {
        return client.post("/api/v1/auth/register", registration(email, setupToken, null));
    }

    private String status() {
        Response r = newClient().get("/api/v1/auth/setup");
        assertThat(r.status()).isEqualTo(200);
        return r.body();
    }

    private static long users() {
        return OWNER.sql("select count(*) from users").query(Long.class).single();
    }

    @Test
    void theFirstAccountNeedsTheTokenAndAfterItTheTokenDoesNothing() {
        assertThat(status()).isEqualTo("{\"setupTokenRequired\":true,\"registrationOpen\":true,\"passkeys\":{\"available\":false}}");

        Response missing = register(newClient(), "first@example.test", null);
        Response wrong = register(newClient(), "first@example.test", TOKEN + "x");
        assertThat(missing.status()).isEqualTo(403);
        assertThat(wrong.status()).isEqualTo(403);
        assertThat(wrong.body()).isEqualTo(missing.body()).doesNotContain(TOKEN);
        assertThat(users()).isZero();

        Client owner = newClient();
        Response first = register(owner, "first@example.test", TOKEN);
        assertThat(first.status()).as(first.body()).isEqualTo(201);
        first.json().get("workspaces").forEach(m -> assertThat(m.get("role").asString()).isEqualTo("owner"));
        assertThat(status()).isEqualTo("{\"setupTokenRequired\":false,\"registrationOpen\":false,\"passkeys\":{\"available\":false}}");

        // The token cannot open a second account: registration is closed, with or without it.
        assertThat(register(newClient(), "second@example.test", TOKEN).status()).isEqualTo(403);
        assertThat(users()).isEqualTo(1);

        // Invitations work as before, without the token (or with a wrong one, which is not looked at).
        String invite = owner.post("/api/v1/workspaces/local/invites", "{\"role\":\"viewer\"}").json().get("token").asString();
        Response joined = newClient().post("/api/v1/auth/register",
                registration("second@example.test", "not-the-token", invite));
        assertThat(joined.status()).as(joined.body()).isEqualTo(201);
    }

    @Test
    void wrongTokensAreRateLimited() {
        for (int i = 0; i < 5; i++) {
            assertThat(register(newClient(), "guess@example.test", "guess-" + i).status()).isEqualTo(403);
        }
        assertThat(register(newClient(), "guess@example.test", TOKEN).status()).isEqualTo(429);
        assertThat(users()).isZero();
    }
}
