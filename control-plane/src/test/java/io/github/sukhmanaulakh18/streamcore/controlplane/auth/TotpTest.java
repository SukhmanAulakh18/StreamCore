package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TotpTest {

    /** RFC 6238 Appendix B, the SHA-1 rows. */
    private static final byte[] SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @ParameterizedTest
    @CsvSource({"59,94287082", "1111111109,07081804", "1111111111,14050471", "1234567890,89005924",
            "2000000000,69279037", "20000000000,65353130"})
    void matchesTheRfcVectors(long time, String expected) {
        long step = Totp.step(Instant.ofEpochSecond(time));
        assertThat(Totp.code(SECRET, step, 8)).isEqualTo(expected);
        assertThat(Totp.code(SECRET, step, Totp.DIGITS)).isEqualTo(expected.substring(2));
    }

    /** RFC 4648 section 10, without the padding. */
    @ParameterizedTest
    @CsvSource({"'',''", "f,MY", "fo,MZXQ", "foo,MZXW6", "foob,MZXW6YQ", "fooba,MZXW6YTB", "foobar,MZXW6YTBOI"})
    void encodesAndDecodesBase32(String text, String encoded) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        assertThat(Totp.base32(bytes)).isEqualTo(encoded);
        assertThat(Totp.fromBase32(encoded)).isEqualTo(bytes);
        assertThat(Totp.fromBase32(encoded.toLowerCase())).isEqualTo(bytes);
        assertThat(Totp.fromBase32(encoded + "=".repeat((8 - encoded.length() % 8) % 8))).isEqualTo(bytes);
    }

    @Test
    void refusesWhatIsNotBase32() {
        assertThatThrownBy(() -> Totp.fromBase32("MZXW1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsOneStepOfSkewEachWayAndNoMore() {
        Instant now = Instant.ofEpochSecond(1_111_111_111);
        long step = Totp.step(now);
        for (long offset = -2; offset <= 2; offset++) {
            assertThat(Totp.matchingStep(SECRET, Totp.code(SECRET, step + offset, 6), now).isPresent())
                    .as("offset %d", offset).isEqualTo(Math.abs(offset) <= 1);
        }
    }

    @Test
    void theUriNamesTheIssuerAndTheAccount() {
        assertThat(Totp.uri("a+b@example.test", "MZXW6")).isEqualTo("otpauth://totp/StreamCore:a%2Bb%40example.test"
                + "?secret=MZXW6&issuer=StreamCore&algorithm=SHA1&digits=6&period=30");
    }
}
