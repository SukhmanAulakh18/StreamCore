package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.stereotype.Component;

/**
 * The configured providers. Configuration is checked at startup and a wrong one stops the application. Discovery
 * (the provider's {@code /.well-known/openid-configuration}) happens on first use instead, so a provider outage does not
 * stop the application and owners keep password access.
 */
@Component
public class OidcProviders {

    private static final Logger log = LoggerFactory.getLogger(OidcProviders.class);
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    private static final List<String> DEFAULT_SCOPES = List.of("openid", "email", "profile");

    /** One validated provider. */
    public record Provider(String id, String displayName, String issuerUri, String clientId, String clientSecret,
            Set<String> allowedEmailDomains, List<String> scopes) {

        /** Never print the client secret. */
        @Override
        public String toString() {
            return "Provider[" + id + "]";
        }
    }

    private final Map<String, Provider> providers = new LinkedHashMap<>();
    private final Map<String, ClientRegistration> registrations = new ConcurrentHashMap<>();
    private final boolean allowInsecure;

    public OidcProviders(OidcProperties properties) {
        this.allowInsecure = properties.allowInsecureIssuer();
        List<OidcProperties.Provider> configured = properties.providers() == null ? List.of() : properties.providers();
        for (OidcProperties.Provider p : configured) {
            // Compose passes the variables of an unconfigured provider as empty strings.
            if (blank(p.id()) && blank(p.issuerUri()) && blank(p.clientId())) {
                continue;
            }
            Provider provider = validate(p);
            if (providers.putIfAbsent(provider.id(), provider) != null) {
                throw invalid(provider.id(), "the id is used by more than one provider");
            }
        }
    }

    private Provider validate(OidcProperties.Provider p) {
        String id = blank(p.id()) ? "" : p.id().strip();
        if (!ID.matcher(id).matches()) {
            throw invalid(id, "id must be 1 to 32 lower-case letters, digits or hyphens");
        }
        if (blank(p.clientId())) {
            throw invalid(id, "client-id is required");
        }
        if (blank(p.issuerUri()) || !acceptable(p.issuerUri().strip())) {
            throw invalid(id, "issuer-uri must be an https URL");
        }
        if (blank(p.clientSecretFile())) {
            throw invalid(id, "client-secret-file is required");
        }
        String secret;
        try {
            secret = Files.readString(Path.of(p.clientSecretFile().strip()), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw invalid(id, "client-secret-file cannot be read: " + p.clientSecretFile());
        }
        if (secret.isEmpty()) {
            throw invalid(id, "client-secret-file is empty: " + p.clientSecretFile());
        }
        Set<String> domains = new LinkedHashSet<>();
        if (p.allowedEmailDomains() != null) {
            p.allowedEmailDomains().stream().filter(d -> !blank(d)).forEach(d -> domains.add(d.strip().toLowerCase(Locale.ROOT)));
        }
        List<String> scopes = new ArrayList<>(p.scopes() == null || p.scopes().isEmpty() ? DEFAULT_SCOPES : p.scopes());
        if (!scopes.contains("openid")) {
            scopes.add(0, "openid");
        }
        return new Provider(id, blank(p.displayName()) ? id : p.displayName().strip(), p.issuerUri().strip(),
                p.clientId().strip(), secret, Set.copyOf(domains), List.copyOf(scopes));
    }

    private boolean acceptable(String url) {
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || allowInsecure && "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static IllegalStateException invalid(String id, String why) {
        return new IllegalStateException("streamcore.auth.oidc.providers [" + id + "]: " + why + ".");
    }

    public boolean enabled() {
        return !providers.isEmpty();
    }

    public List<Provider> all() {
        return List.copyOf(providers.values());
    }

    public Optional<Provider> find(String id) {
        return Optional.ofNullable(id == null ? null : providers.get(id));
    }

    /** Spring Security's view of a provider, or null when it is not configured or cannot be discovered now. */
    public ClientRegistration registration(String id) {
        Provider p = id == null ? null : providers.get(id);
        if (p == null) {
            return null;
        }
        ClientRegistration cached = registrations.get(id);
        if (cached != null) {
            return cached;
        }
        try {
            ClientRegistration found = ClientRegistrations.fromIssuerLocation(p.issuerUri())
                    .registrationId(p.id())
                    .clientId(p.clientId())
                    .clientSecret(p.clientSecret())
                    .scope(p.scopes())
                    .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                    .clientSettings(ClientRegistration.ClientSettings.builder().requireProofKey(true).build())
                    .build();
            ClientRegistration.ProviderDetails d = found.getProviderDetails();
            if (!acceptable(d.getAuthorizationUri()) || !acceptable(d.getTokenUri()) || !acceptable(d.getJwkSetUri())) {
                log.warn("Single sign-on provider {} advertises an endpoint that is not https", id);
                return null;
            }
            registrations.put(id, found);
            return found;
        } catch (RuntimeException e) {
            log.warn("Single sign-on provider {} cannot be discovered: {}", id, e.getClass().getSimpleName());
            return null;
        }
    }
}
