package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Wraps data keys with AES-256-GCM under a keyring key. Blob layout: {@code nonce(12) || ciphertext+tag}. */
public final class KeyringKeyWrapper implements KeyWrapper {

    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Keyring keyring;

    public KeyringKeyWrapper(Keyring keyring) {
        this.keyring = keyring;
    }

    @Override
    public String primaryKeyId() {
        String id = keyring.primaryId();
        if (id == null) {
            throw new CredentialCryptoException(
                    "No encryption key is configured. Set STREAMCORE_KEYRING (see docs/deploy/compose.md).");
        }
        return id;
    }

    @Override
    public boolean hasKey(String keyId) {
        return keyring.contains(keyId);
    }

    @Override
    public byte[] wrap(String keyId, byte[] dataKey, byte[] aad) {
        byte[] kek = keyring.key(keyId);
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(dataKey);
            byte[] out = new byte[NONCE_BYTES + ct.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new CredentialCryptoException("Could not wrap the data key.", e);
        } finally {
            Arrays.fill(kek, (byte) 0);
        }
    }

    @Override
    public byte[] unwrap(String keyId, byte[] wrapped, byte[] aad) {
        byte[] kek = keyring.key(keyId);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"),
                    new GCMParameterSpec(TAG_BITS, wrapped, 0, NONCE_BYTES));
            c.updateAAD(aad);
            return c.doFinal(wrapped, NONCE_BYTES, wrapped.length - NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            throw new CredentialCryptoException(CredentialCipher.DECRYPT_FAILED);
        } finally {
            Arrays.fill(kek, (byte) 0);
        }
    }
}
