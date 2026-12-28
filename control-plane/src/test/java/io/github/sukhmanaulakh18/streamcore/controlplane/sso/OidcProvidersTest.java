package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** A wrong provider configuration stops the application at startup, without any request to a provider. */
class OidcProvidersTest {

    @TempDir
    Path dir;

    private String secret;

    @BeforeEach
    void writeSecret() throws IOException {
        secret = Files.writeString(dir.resolve("secret"), "s3cret\n").toString();
    }

    private OidcProperties.Provider provider(String id, String issuer, String secretFile) {
        return new OidcProperties.Provider(id, null, issuer, "client", secretFile, List.of("Example.COM", " "), null);
    }

    private static OidcProviders load(boolean insecure, OidcProperties.Provider... providers) {
        return new OidcProviders(new OidcProperties(List.of(providers), insecure));
    }

    @Test
    void aValidProviderGetsDefaultsAndItsSecretFromTheFile() {
        OidcProviders.Provider p = load(false, provider("corp", "https://idp.example.com", secret)).all().getFirst();
        assertThat(p.clientSecret()).isEqualTo("s3cret");
        assertThat(p.displayName()).isEqualTo("corp");
        assertThat(p.scopes()).containsExactly("openid", "email", "profile");
        assertThat(p.allowedEmailDomains()).containsExactly("example.com");
        assertThat(p.toString()).doesNotContain("s3cret");
    }

    @Test
    void noProvidersOrOnlyEmptyEntriesMeanOff() {
        assertThat(new OidcProviders(new OidcProperties(null, false)).enabled()).isFalse();
        assertThat(load(false, new OidcProperties.Provider("", "", "", "", "/run/secrets/x", List.of(), null)).enabled())
                .isFalse();
    }

    @Test
    void theEnvironmentVariablesOfTheProductionComposeFileBind() {
        String p = "STREAMCORE_AUTH_OIDC_PROVIDERS_0_";
        var environment = new SystemEnvironmentPropertySource("systemEnvironment", Map.of(
                p + "ID", "corp", p + "DISPLAYNAME", "Corp", p + "ISSUERURI", "https://idp.example.com",
                p + "CLIENTID", "c", p + "CLIENTSECRETFILE", secret, p + "ALLOWEDEMAILDOMAINS", "a.example,b.example"));
        OidcProperties bound = new Binder(ConfigurationPropertySources.from(environment))
                .bind("streamcore.auth.oidc", OidcProperties.class).get();
        OidcProviders.Provider provider = new OidcProviders(bound).all().getFirst();
        assertThat(provider.displayName()).isEqualTo("Corp");
        assertThat(provider.allowedEmailDomains()).containsExactlyInAnyOrder("a.example", "b.example");
    }

    @Test
    void aDuplicateIdFails() {
        var p = provider("corp", "https://idp.example.com", secret);
        assertThatThrownBy(() -> load(false, p, p)).hasMessageContaining("more than one provider");
    }

    @Test
    void anUnreadableOrEmptySecretFileFails() throws IOException {
        assertThatThrownBy(() -> load(false, provider("corp", "https://idp.example.com", dir.resolve("absent").toString())))
                .hasMessageContaining("cannot be read");
        String empty = Files.writeString(dir.resolve("empty"), "\n").toString();
        assertThatThrownBy(() -> load(false, provider("corp", "https://idp.example.com", empty)))
                .hasMessageContaining("is empty");
    }

    @Test
    void theIssuerMustBeHttpsUnlessTheDevelopmentFlagIsSet() {
        var plain = provider("corp", "http://idp.example.com", secret);
        assertThatThrownBy(() -> load(false, plain)).hasMessageContaining("must be an https URL");
        assertThat(load(true, plain).enabled()).isTrue();
    }

    @Test
    void theIdMustBeASlug() {
        assertThatThrownBy(() -> load(false, provider("Corp IdP", "https://idp.example.com", secret)))
                .hasMessageContaining("id must be");
    }
}
