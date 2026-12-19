package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

/** Argon2id hashing (Spring Security's current recommended defaults) and the password policy (12-128, not common). */
@Component
public class PasswordService {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;

    private final Argon2PasswordEncoder encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final CommonPasswords common;
    private final String dummyHash;

    public PasswordService(CommonPasswords common) {
        this.common = common;
        byte[] noise = new byte[24];
        new SecureRandom().nextBytes(noise);
        this.dummyHash = encoder.encode(Base64.getEncoder().encodeToString(noise));
    }

    /** Throws a 400 with a {@code field} error when the password breaks the policy. */
    public void requireAcceptable(String field, String password) {
        if (password == null) {
            throw ApiException.validation(field, "Is required.");
        }
        if (password.length() < MIN_LENGTH || password.length() > MAX_LENGTH) {
            throw ApiException.validation(field, "Must be " + MIN_LENGTH + " to " + MAX_LENGTH + " characters.");
        }
        if (common.contains(password)) {
            throw ApiException.validation(field, "Is too common. Choose a different password.");
        }
    }

    public String hash(String password) {
        return encoder.encode(password);
    }

    public boolean matches(String password, String hash) {
        return encoder.matches(password, hash);
    }

    /** Burns the same time as a real check, for logins whose email does not exist (no timing oracle). */
    public void matchAgainstDummy(String password) {
        encoder.matches(password, dummyHash);
    }
}
