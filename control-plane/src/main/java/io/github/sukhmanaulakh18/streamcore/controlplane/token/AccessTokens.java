package io.github.sukhmanaulakh18.streamcore.controlplane.token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * The format of a personal access token (ADR-0024): {@code sct_} followed by 32 random bytes in base64url (43
 * characters). The prefix lets secret scanners recognise a leaked token. Because the secret has 256 random bits, the
 * database keeps a plain SHA-256 of the whole token: a slow password hash would only protect guessable secrets.
 */
public final class AccessTokens {

    public static final String PREFIX = "sct_";
    private static final int DISPLAY_CHARS = 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    private AccessTokens() {}

    static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The part of a generated token that is stored in clear, to tell tokens apart. */
    static String displayPrefix(String token) {
        return token.substring(PREFIX.length(), PREFIX.length() + DISPLAY_CHARS);
    }

    static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }
}
