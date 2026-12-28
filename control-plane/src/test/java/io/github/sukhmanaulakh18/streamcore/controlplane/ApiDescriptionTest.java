package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The running app serves the committed API description. */
class ApiDescriptionTest extends IntegrationTestBase {

    @Test
    void theCommittedDescriptionIsServedToAnyoneAndRevalidated() throws IOException {
        Response r = newClient().get("/openapi.yaml");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(Files.readString(Path.of(System.getProperty("openapi.path"))));
        assertThat(r.header("Content-Type")).startsWith("text/yaml");
        assertThat(r.header("Cache-Control")).isEqualTo("no-cache");
        assertThat(r.header("Content-Security-Policy")).isNotBlank();
    }
}
