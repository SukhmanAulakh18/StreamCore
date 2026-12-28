package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code streamcore.auth.oidc.*} (ADR-0029). No providers: single sign-on is off. {@code allowInsecureIssuer} permits an
 * {@code http} issuer for development and tests only; the production guard refuses it.
 */
@ConfigurationProperties("streamcore.auth.oidc")
public record OidcProperties(List<Provider> providers, @DefaultValue("false") boolean allowInsecureIssuer) {

    /** The secret is read from {@code clientSecretFile}; there is deliberately no property that holds it. */
    public record Provider(String id, String displayName, String issuerUri, String clientId, String clientSecretFile,
            List<String> allowedEmailDomains, List<String> scopes) {}
}
