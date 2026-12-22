package io.github.sukhmanaulakh18.streamcore.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class FileSecretsEnvironmentTest {

    @TempDir
    Path dir;

    private void apply(MockEnvironment environment) {
        new FileSecretsEnvironment().postProcessEnvironment(environment, new SpringApplication());
    }

    private String file(String content) throws IOException {
        Path f = Files.createTempFile(dir, "secret", "");
        Files.writeString(f, content);
        return f.toString();
    }

    @Test
    void setsThePropertyToTheTrimmedContentsOverAnExistingDefault() throws IOException {
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.password", "streamcore_app")
                .withProperty("STREAMCORE_DB_PASSWORD_FILE", file("  s3cret-value\n"))
                .withProperty("STREAMCORE_DB_OWNER_PASSWORD_FILE", file("owner-value"))
                .withProperty("STREAMCORE_SETUP_TOKEN_FILE", file("setup-value\n"));
        apply(env);
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("s3cret-value");
        assertThat(env.getProperty("spring.flyway.password")).isEqualTo("owner-value");
        assertThat(env.getProperty("streamcore.auth.setup-token")).isEqualTo("setup-value");
    }

    @Test
    void ignoresNamesOutsideTheAllowlist() throws IOException {
        MockEnvironment env = new MockEnvironment().withProperty("SERVER_PORT_FILE", file("1"));
        apply(env);
        assertThat(env.getProperty("server.port")).isNull();
    }

    @Test
    void refusesBothTheValueAndTheFileWithoutPrintingTheValue() throws IOException {
        MockEnvironment env = new MockEnvironment()
                .withProperty("STREAMCORE_DB_PASSWORD", "inline-value")
                .withProperty("STREAMCORE_DB_PASSWORD_FILE", file("file-value"));
        assertThatThrownBy(() -> apply(env))
                .hasMessage("Set only one of STREAMCORE_DB_PASSWORD and STREAMCORE_DB_PASSWORD_FILE.");
    }

    @Test
    void refusesAMissingOrEmptyFile() throws IOException {
        assertThatThrownBy(() -> apply(new MockEnvironment()
                .withProperty("SPRING_DATASOURCE_PASSWORD_FILE", dir.resolve("absent").toString())))
                .hasMessageContaining("Cannot read the file named by SPRING_DATASOURCE_PASSWORD_FILE");
        String empty = file("\n");
        assertThatThrownBy(() -> apply(new MockEnvironment().withProperty("SPRING_FLYWAY_PASSWORD_FILE", empty)))
                .hasMessageContaining("is empty");
    }
}
