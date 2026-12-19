package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

/** Encryption, decryption or keyring failure. Messages never contain key material or plaintext. */
public class CredentialCryptoException extends RuntimeException {

    public CredentialCryptoException(String message) {
        super(message);
    }

    public CredentialCryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
