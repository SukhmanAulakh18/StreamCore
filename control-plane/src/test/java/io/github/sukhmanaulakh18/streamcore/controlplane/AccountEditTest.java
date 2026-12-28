package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Changing the display name and the email address (threat T-33). */
class AccountEditTest extends IntegrationTestBase {

    private static final String ME = "/api/v1/me";

    private static String json(Map<String, String> body) {
        return JSON.writeValueAsString(body);
    }

    @Test
    void theDisplayNameChangesWithoutAPassword() {
        Client c = signedUp(uniqueEmail());

        Response r = c.patch(ME, json(Map.of("displayName", "  New Name  ")));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("displayName").asString()).isEqualTo("New Name");
        assertThat(c.get(ME).json().get("user").get("displayName").asString()).isEqualTo("New Name");
        assertThat(c.patch(ME, json(Map.of("displayName", " "))).status()).isEqualTo(400);
        assertThat(c.patch(ME, "{}").status()).isEqualTo(400);
    }

    @Test
    void anEmailChangeNeedsThePasswordEndsOtherSessionsAndIsAudited() {
        String old = uniqueEmail();
        Client c = signedUp(old);
        Client other = newClient();
        assertThat(other.login(old, USER_PASSWORD).status()).isEqualTo(200);
        String next = uniqueEmail();

        assertThat(c.patch(ME, json(Map.of("email", next))).status()).isEqualTo(400);
        Response wrong = c.patch(ME, json(Map.of("email", next, "currentPassword", "not-the-password-1")));
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.body()).contains("currentPassword");
        assertThat(other.get(ME).status()).isEqualTo(200);

        Response r = c.patch(ME, json(Map.of("email", next.toUpperCase(), "currentPassword", USER_PASSWORD)));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("email").asString()).isEqualTo(next);
        assertThat(c.get(ME).status()).isEqualTo(200);
        assertThat(other.get(ME).status()).isEqualTo(401);
        assertThat(newClient().login(old, USER_PASSWORD).status()).isEqualTo(401);
        assertThat(newClient().login(next, USER_PASSWORD).status()).isEqualTo(200);
        String details = emailChangeDetails(userId(next).toString());
        assertThat(details).contains(old).contains(next);
    }

    private String emailChangeDetails(String target) {
        return ownerTx(null, j -> {
            j.sql("select set_config('streamcore.global_audit', 'on', true)").query((rs, i) -> 1).single();
            return j.sql("select details::text from audit_events where action = 'auth.email_changed' and target = :t")
                    .param("t", target).query(String.class).single();
        });
    }

    @Test
    void theNewAddressMustBeValidAndUnused() {
        String taken = uniqueEmail();
        signedUp(taken);
        Client c = signedUp(uniqueEmail());

        assertThat(c.patch(ME, json(Map.of("email", "nonsense", "currentPassword", USER_PASSWORD))).status())
                .isEqualTo(400);
        Response r = c.patch(ME, json(Map.of("email", taken.toUpperCase(), "currentPassword", USER_PASSWORD,
                "displayName", "Not applied")));
        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(c.get(ME).json().get("user").get("displayName").asString()).isNotEqualTo("Not applied");
    }

    @Test
    void anAccountWithoutAPasswordCannotChangeItsEmail() {
        String email = uniqueEmail();
        Client c = signedUp(email);
        OWNER.sql("update users set password_hash = null where email = :e").param("e", email).update();

        Response r = c.patch(ME, json(Map.of("email", uniqueEmail(), "currentPassword", USER_PASSWORD)));

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body()).contains("single sign-on");
    }

    @Test
    void aUserProvisionedByScimInAnyWorkspaceCannotChangeTheEmail() {
        String email = uniqueEmail();
        Client c = signedUp(email);
        Tenant t = newTenant();
        ownerTx(workspaceId(t.slug()), j -> j.sql("insert into scim_users (workspace_id, user_id, user_name, email,"
                        + " active, created_at, updated_at) values (:w, :u, :n, :n, false, now(), now())")
                .param("w", workspaceId(t.slug())).param("u", userId(email)).param("n", email).update());

        Response r = c.patch(ME, json(Map.of("email", uniqueEmail(), "currentPassword", USER_PASSWORD)));

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(c.patch(ME, json(Map.of("displayName", "Still mine"))).status()).isEqualTo(200);
    }

    @Test
    void machineCredentialsCannotEditAnAccount() {
        Client key = newClient().bearer(apiKey(localOwner(), "local", "admin"));
        assertThat(key.patch(ME, json(Map.of("displayName", "x"))).status()).isEqualTo(403);
        assertThat(newClient().patch(ME, json(Map.of("displayName", "x"))).status()).isIn(401, 403);
    }
}
