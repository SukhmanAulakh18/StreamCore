package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Envelope encryption of one credential set (ADR-0017). Format v1:
 * <pre>
 * [version=1 (1)] [kekIdLen (1)] [kekId (n)] [wrapNonce (12)] [wrappedDek (32+16)] [dataNonce (12)] [ciphertext+tag]
 * </pre>
 * The data is AES-256-GCM under a fresh data key (DEK); the AAD is {@code version || workspaceId || clusterId} (1 + 16 +
 * 16 bytes). The DEK is wrapped with AES-256-GCM under the primary KEK; the wrap AAD is {@code version || kekId}.
 */
public final class CredentialCipher {

    static final String DECRYPT_FAILED =
            "The stored credentials could not be decrypted (wrong key, a different row, or damaged data).";
    static final byte VERSION = 1;
    private static final int NONCE = KeyringKeyWrapper.NONCE_BYTES;
    private static final int DEK_BYTES = 32;
    private static final int TAG = KeyringKeyWrapper.TAG_BITS / 8;
    private static final int WRAPPED = NONCE + DEK_BYTES + TAG;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final KeyWrapper wrapper;

    public CredentialCipher(KeyWrapper wrapper) {
        this.wrapper = wrapper;
    }

    public byte[] encrypt(UUID workspaceId, UUID clusterId, byte[] plaintext) {
        String kekId = wrapper.primaryKeyId();
        byte[] kekIdBytes = kekId.getBytes(StandardCharsets.US_ASCII);
        byte[] dek = new byte[DEK_BYTES];
        RANDOM.nextBytes(dek);
        try {
            byte[] dataNonce = new byte[NONCE];
            RANDOM.nextBytes(dataNonce);
            byte[] ct = gcm(Cipher.ENCRYPT_MODE, dek, dataNonce, dataAad(workspaceId, clusterId), plaintext, 0, plaintext.length);
            byte[] wrapped = wrapper.wrap(kekId, dek, wrapAad(kekIdBytes));
            if (wrapped.length != WRAPPED) {
                throw new CredentialCryptoException("The key wrapper returned an unexpected length.");
            }
            ByteBuffer out = ByteBuffer.allocate(2 + kekIdBytes.length + WRAPPED + NONCE + ct.length);
            out.put(VERSION).put((byte) kekIdBytes.length).put(kekIdBytes).put(wrapped).put(dataNonce).put(ct);
            return out.array();
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    public byte[] decrypt(UUID workspaceId, UUID clusterId, byte[] envelope) {
        Parsed p = parse(envelope);
        byte[] dek = wrapper.unwrap(p.kekId, p.wrapped, wrapAad(p.kekId.getBytes(StandardCharsets.US_ASCII)));
        try {
            return gcm(Cipher.DECRYPT_MODE, dek, p.dataNonce, dataAad(workspaceId, clusterId),
                    envelope, p.ctOffset, envelope.length - p.ctOffset);
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    /** The KEK id recorded in the envelope (not authenticated until decrypt succeeds). */
    public String keyId(byte[] envelope) {
        return parse(envelope).kekId;
    }

    /** Re-wraps the data key under the primary KEK. The data nonce and ciphertext are copied unchanged. */
    public byte[] rewrap(byte[] envelope) {
        Parsed p = parse(envelope);
        String newId = wrapper.primaryKeyId();
        byte[] dek = wrapper.unwrap(p.kekId, p.wrapped, wrapAad(p.kekId.getBytes(StandardCharsets.US_ASCII)));
        try {
            byte[] newIdBytes = newId.getBytes(StandardCharsets.US_ASCII);
            byte[] wrapped = wrapper.wrap(newId, dek, wrapAad(newIdBytes));
            int tail = envelope.length - p.dataNonceOffset;
            ByteBuffer out = ByteBuffer.allocate(2 + newIdBytes.length + WRAPPED + tail);
            out.put(VERSION).put((byte) newIdBytes.length).put(newIdBytes).put(wrapped)
                    .put(envelope, p.dataNonceOffset, tail);
            return out.array();
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    private record Parsed(String kekId, byte[] wrapped, byte[] dataNonce, int dataNonceOffset, int ctOffset) {}

    private Parsed parse(byte[] e) {
        if (e == null || e.length < 2) {
            throw new CredentialCryptoException(DECRYPT_FAILED);
        }
        if (e[0] != VERSION) {
            throw new CredentialCryptoException("Unsupported credential format version " + (e[0] & 0xff) + ".");
        }
        int idLen = e[1] & 0xff;
        int wrappedOff = 2 + idLen;
        int dataNonceOff = wrappedOff + WRAPPED;
        int ctOff = dataNonceOff + NONCE;
        if (idLen == 0 || e.length < ctOff + TAG) {
            throw new CredentialCryptoException(DECRYPT_FAILED);
        }
        String kekId = new String(e, 2, idLen, StandardCharsets.US_ASCII);
        if (!wrapper.hasKey(kekId)) {
            throw new CredentialCryptoException(
                    "The credentials were encrypted with key id '" + sanitize(kekId) + "', which is not in the keyring.");
        }
        return new Parsed(kekId, Arrays.copyOfRange(e, wrappedOff, dataNonceOff),
                Arrays.copyOfRange(e, dataNonceOff, ctOff), dataNonceOff, ctOff);
    }

    private static String sanitize(String id) {
        return id.replaceAll("[^A-Za-z0-9_-]", "?");
    }

    private static byte[] gcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] in, int off, int len) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(KeyringKeyWrapper.TAG_BITS, nonce));
            c.updateAAD(aad);
            return c.doFinal(in, off, len);
        } catch (GeneralSecurityException ex) {
            if (mode == Cipher.DECRYPT_MODE) {
                throw new CredentialCryptoException(DECRYPT_FAILED);
            }
            throw new CredentialCryptoException("Could not encrypt the credentials.", ex);
        }
    }

    private static byte[] dataAad(UUID workspaceId, UUID clusterId) {
        return ByteBuffer.allocate(33).put(VERSION)
                .putLong(workspaceId.getMostSignificantBits()).putLong(workspaceId.getLeastSignificantBits())
                .putLong(clusterId.getMostSignificantBits()).putLong(clusterId.getLeastSignificantBits()).array();
    }

    private static byte[] wrapAad(byte[] kekIdBytes) {
        return ByteBuffer.allocate(1 + kekIdBytes.length).put(VERSION).put(kekIdBytes).array();
    }
}
