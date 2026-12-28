package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** With no provider configured, single sign-on is off and nothing else changes. */
class SsoDisabledTest extends IntegrationTestBase {

    @Test
    void thereIsNoProviderNoEndpointAndNoWayToRequireIt() {
        Response r = newClient().get("/api/v1/auth/providers");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("items")).isEmpty();
        assertThat(newClient().get("/oauth2/authorization/test").status()).isNotEqualTo(302);
        // The console's own login page, not one that Spring Security generates.
        assertThat(newClient().get("/login").body()).doesNotContain("Please sign in");

        Tenant t = newTenant();
        Response required = t.owner().patch("/api/v1/workspaces/" + t.slug() + "/settings", "{\"requireSso\":true}");
        assertThat(required.status()).isEqualTo(400);
        assertThat(required.body()).contains("requireSso");
    }
}
