package io.github.sukhmanaulakh18.streamcore.controlplane.apikey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/** The API key format (ADR-0016): {@code sc_<8 chars [A-Za-z0-9]>_<43 chars base64url of 32 random bytes>}. */
public final class ApiKeys {

    public static final int LENGTH = 3 + 8 + 1 + 43;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Generated(String keyId, String secret) {
        public String full() { return "sc_" + keyId + "_" + secret; }
        public String prefix() { return "sc_" + keyId; }
    }

    public record Parsed(String keyId, String secret) {}

    private ApiKeys() {}

    public static Generated generate() {
        StringBuilder id = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            id.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return new Generated(id.toString(), Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
    }

    /** Null when the text is not shaped like a key. */
    public static Parsed parse(String token) {
        if (token == null || token.length() != LENGTH || !token.startsWith("sc_") || token.charAt(11) != '_') {
            return null;
        }
        String id = token.substring(3, 11);
        String secret = token.substring(12);
        for (int i = 0; i < id.length(); i++) {
            if (ALPHABET.indexOf(id.charAt(i)) < 0) {
                return null;
            }
        }
        for (int i = 0; i < secret.length(); i++) {
            char c = secret.charAt(i);
            if (ALPHABET.indexOf(c) < 0 && c != '-' && c != '_') {
                return null;
            }
        }
        return new Parsed(id, secret);
    }

    public static byte[] hash(String secret) {
        return sha256(secret.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
