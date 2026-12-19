package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

/**
 * Wraps and unwraps data keys under a key-encryption key. The only implementation today is {@link KeyringKeyWrapper};
 * a Vault or cloud KMS implementation can replace it without touching the envelope format (ADR-0017).
 */
public interface KeyWrapper {

    /** The key id used for new writes. Throws {@link CredentialCryptoException} when no key is configured. */
    String primaryKeyId();

    boolean hasKey(String keyId);

    /** Returns an opaque blob that {@link #unwrap} reverses; {@code aad} is authenticated but not stored. */
    byte[] wrap(String keyId, byte[] dataKey, byte[] aad);

    byte[] unwrap(String keyId, byte[] wrapped, byte[] aad);
}
