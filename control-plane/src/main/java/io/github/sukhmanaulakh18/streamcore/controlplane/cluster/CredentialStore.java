package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Serialises credentials to JSON and seals or opens them with the envelope cipher (ADR-0017). */
@Component
public class CredentialStore {

    private final CredentialCipher cipher;
    private final JsonMapper json;

    public CredentialStore(CredentialCipher cipher, JsonMapper json) {
        this.cipher = cipher;
        this.json = json;
    }

    StoredCredentials seal(UUID workspaceId, UUID clusterId, ClusterCredentials credentials) {
        byte[] plain = json.writeValueAsBytes(credentials);
        try {
            byte[] envelope = cipher.encrypt(workspaceId, clusterId, plain);
            return new StoredCredentials(envelope, cipher.keyId(envelope));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    ClusterCredentials open(UUID workspaceId, UUID clusterId, StoredCredentials stored) {
        byte[] plain = cipher.decrypt(workspaceId, clusterId, stored.ciphertext());
        try {
            return json.readValue(plain, ClusterCredentials.class);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }
}
