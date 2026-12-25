package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Regression for a finding of the M9.5 dynamic scan: a NUL character in a request string reached PostgreSQL, which
 * cannot store it, and the caller got a 500.
 */
class NulCharacterTest extends IntegrationTestBase {

    @Test
    void aNulCharacterInARequestStringIsAValidationErrorNotAServerError() {
        Tenant t = newTenant();
        Client owner = t.owner();
        String ws = "/api/v1/workspaces/" + t.slug();
        for (Response r : java.util.List.of(
                owner.patch(ws, "{\"name\":\"a\\u0000b\"}"),
                owner.post(ws + "/api-keys", "{\"name\":\"a\\u0000\",\"role\":\"viewer\"}"),
                newClient().post("/api/v1/auth/login", "{\"email\":\"a\\u0000@example.com\",\"password\":\"x\"}"),
                owner.get(ws + "/audit-events?action=%00"))) {
            assertThat(r.status()).as(r.body()).isIn(200, 400, 401);
        }
        assertThat(owner.patch(ws, "{\"name\":\"a\\u0000b\"}").status()).isEqualTo(400);
        assertThat(owner.get(ws).status()).isEqualTo(200);
    }
}
