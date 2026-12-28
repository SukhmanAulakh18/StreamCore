package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.PasswordService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/** With the default registration mode accounts come from the installation, so SCIM adds an existing one as it is. */
@TestPropertySource(properties = "streamcore.auth.registration=first-user-only")
@DirtiesContext
class ScimFirstUserOnlyTest extends IntegrationTestBase {

    @Autowired
    private PasswordService passwords;

    /** Registration is closed here, so accounts are inserted. */
    private String account() {
        String email = uniqueEmail();
        OWNER.sql("insert into users (email, display_name, password_hash) values (:e, 'Existing', :h)")
                .param("e", email).param("h", passwords.hash(USER_PASSWORD)).update();
        return email;
    }

    @Test
    void anExistingPasswordAccountIsAdded() {
        Client owner = newClient();
        assertThat(owner.get("/api/v1/auth/setup").status()).isEqualTo(200);
        assertThat(owner.login(account(), USER_PASSWORD).status()).isEqualTo(200);
        String slug = "t-" + UUID.randomUUID().toString().substring(0, 8);
        assertThat(owner.post("/api/v1/workspaces", JSON.writeValueAsString(Map.of("slug", slug, "name", slug))).status())
                .isEqualTo(201);
        Response token = owner.post("/api/v1/workspaces/" + slug + "/scim/tokens", "{}");
        assertThat(token.status()).as(token.body()).isEqualTo(201);
        String email = account();

        Response r = newClient().bearer(token.json().get("token").asString()).post("/scim/v2/Users",
                JSON.writeValueAsString(Map.of("userName", email)));

        assertThat(r.status()).as(r.body()).isEqualTo(201);
        assertThat(r.json().get("id").asString()).isEqualTo(userId(email).toString());
    }
}
