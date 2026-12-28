package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CommonPasswords;
import org.junit.jupiter.api.Test;

class CommonPasswordsTest {

    private final CommonPasswords common = new CommonPasswords();

    @Test
    void passwordsBuiltFromSomethingGuessableAreCommon() {
        for (String guessable : new String[] {"password1234", "PassWord1234!", "1234password", "P@ssw0rd1234",
                "passwordpassword", "aaaaaaaaaaaa", "abcabcabcabc", "123123123123", "123456789012", "abcdefghijkl",
                "zyxwvutsrqpo"}) {
            assertThat(common.contains(guessable)).as(guessable).isTrue();
        }
    }

    @Test
    void passphrasesAndRandomPasswordsAreNot() {
        for (String fine : new String[] {"correct-horse-battery-1", "a-much-better-passphrase-7", "tq7#Lm2$vX9!",
                "staple-orbit-lantern", "918273645546"}) {
            assertThat(common.contains(fine)).as(fine).isFalse();
        }
    }
}
