package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.time.Instant;

/** What an authenticator app would show, for tests in other packages. */
public final class TotpCodes {

    private TotpCodes() {}

    public static String code(String base32Secret, Instant at) {
        return Totp.code(Totp.fromBase32(base32Secret), Totp.step(at), Totp.DIGITS);
    }
}
