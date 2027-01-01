package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticationRequest;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.RegistrationRequest;
import com.webauthn4j.data.attestation.authenticator.AAGUID;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.COSEKey;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The WebAuthn side of passkeys (ADR-0037): the options sent to the browser and the checks on what comes back, with
 * webauthn4j. Attestation is not required or trusted; user verification is required.
 */
@Component
public class Passkeys {

    /** What {@code navigator.credentials} returned, binary fields as base64url. */
    public record CredentialJson(String id, String rawId, String type, ResponseJson response) {}

    public record ResponseJson(String clientDataJSON, String attestationObject, String authenticatorData,
            String signature, String userHandle) {}

    record NewCredential(byte[] credentialId, byte[] publicKey, long signCount) {}

    private static final List<PublicKeyCredentialParameters> ALGORITHMS = List.of(
            new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256),
            new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.RS256));

    private final String rpId;
    private final String rpName;
    private final Set<Origin> origins;
    private final ObjectConverter converter = new ObjectConverter();
    private final WebAuthnManager webAuthn = WebAuthnManager.createNonStrictWebAuthnManager(converter);

    Passkeys(StreamcoreProperties properties) {
        StreamcoreProperties.Auth.Passkeys settings = properties.auth().passkeys();
        this.rpId = settings.rpId() == null ? "" : settings.rpId().strip();
        this.rpName = settings.rpName();
        this.origins = settings.origins() == null ? Set.of() : settings.origins().stream().map(String::strip)
                .filter(o -> !o.isEmpty()).map(o -> new Origin(o.replaceAll("/+$", "")))
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean enabled() {
        return !rpId.isEmpty() && !origins.isEmpty();
    }

    /** The passkey endpoints do not exist until passkeys are configured. */
    void requireEnabled() {
        if (!enabled()) {
            throw ApiException.notFound("Passkeys");
        }
    }

    Map<String, Object> creationOptions(Caller.User user, byte[] challenge, List<byte[]> exclude, Duration timeout) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("challenge", encode(challenge));
        options.put("rp", Map.of("id", rpId, "name", rpName));
        options.put("user", Map.of("id", encode(userHandle(user.id())), "name", user.email(),
                "displayName", user.email()));
        options.put("pubKeyCredParams", ALGORITHMS.stream()
                .map(p -> Map.of("type", "public-key", "alg", p.getAlg().getValue())).toList());
        options.put("excludeCredentials", descriptors(exclude));
        options.put("authenticatorSelection",
                Map.of("residentKey", "preferred", "userVerification", "required"));
        options.put("attestation", "none");
        options.put("timeout", timeout.toMillis());
        return options;
    }

    Map<String, Object> requestOptions(byte[] challenge, List<byte[]> allow, Duration timeout) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("challenge", encode(challenge));
        options.put("rpId", rpId);
        options.put("allowCredentials", descriptors(allow));
        options.put("userVerification", "required");
        options.put("timeout", timeout.toMillis());
        return options;
    }

    /** Empty when the response does not answer the challenge for this site, or is not well formed. */
    Optional<NewCredential> verifyRegistration(CredentialJson credential, byte[] challenge) {
        try {
            RegistrationData data = webAuthn.verify(
                    new RegistrationRequest(decode(credential.response().attestationObject()),
                            decode(credential.response().clientDataJSON())),
                    new RegistrationParameters(server(challenge), ALGORITHMS, true, true));
            var authenticator = data.getAttestationObject().getAuthenticatorData();
            AttestedCredentialData attested = authenticator.getAttestedCredentialData();
            return Optional.of(new NewCredential(attested.getCredentialId(),
                    converter.getCborMapper().writeValueAsBytes(attested.getCOSEKey()),
                    authenticator.getSignCount()));
        } catch (RuntimeException e) {
            // The library's messages can quote the input: nothing is logged or returned.
            return Optional.empty();
        }
    }

    /** The credential id the browser says it used. */
    Optional<byte[]> credentialId(CredentialJson credential) {
        try {
            return Optional.of(decode(credential.rawId()));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The new signature counter of a valid assertion by this credential, or empty. The counter is not compared here:
     * the caller does that atomically with storing it ({@link PasskeyRepository#used}).
     */
    OptionalLong verifyAssertion(UUID userId, CredentialJson credential, PasskeyRepository.Credential stored,
            byte[] challenge) {
        try {
            ResponseJson response = credential.response();
            if (response.userHandle() != null && !response.userHandle().isEmpty()
                    && !Arrays.equals(decode(response.userHandle()), userHandle(userId))) {
                return OptionalLong.empty();
            }
            COSEKey key = converter.getCborMapper().readValue(stored.publicKey(), COSEKey.class);
            var record = new CredentialRecordImpl(new NoneAttestationStatement(), null, null, null, 0,
                    new AttestedCredentialData(AAGUID.ZERO, stored.credentialId(), key), null, null, null, null);
            AuthenticationData data = webAuthn.verify(
                    new AuthenticationRequest(stored.credentialId(), decode(response.authenticatorData()),
                            decode(response.clientDataJSON()), decode(response.signature())),
                    new AuthenticationParameters(server(challenge), record, List.of(stored.credentialId()), true, true));
            return OptionalLong.of(data.getAuthenticatorData().getSignCount());
        } catch (RuntimeException e) {
            return OptionalLong.empty();
        }
    }

    private ServerProperty server(byte[] challenge) {
        return ServerProperty.builder().origins(origins).rpId(rpId).challenge(new DefaultChallenge(challenge)).build();
    }

    /** The account's id: stable, and says nothing about the person. */
    private static byte[] userHandle(UUID userId) {
        return ByteBuffer.allocate(16).putLong(userId.getMostSignificantBits())
                .putLong(userId.getLeastSignificantBits()).array();
    }

    private static List<Map<String, String>> descriptors(List<byte[]> ids) {
        return ids.stream().map(id -> Map.of("type", "public-key", "id", encode(id))).toList();
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] decode(String base64url) {
        return Base64.getUrlDecoder().decode(base64url);
    }
}
