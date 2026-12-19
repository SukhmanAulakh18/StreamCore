package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CredentialCipherTest {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final UUID WS = UUID.randomUUID();
    private static final UUID CLUSTER = UUID.randomUUID();
    private static final byte[] PLAIN = "{\"sasl\":{\"password\":\"s3cr3t\"}}".getBytes(StandardCharsets.UTF_8);

    private static String b64() {
        byte[] k = new byte[32];
        RANDOM.nextBytes(k);
        return Base64.getEncoder().encodeToString(k);
    }

    private static CredentialCipher cipher(Keyring ring) {
        return new CredentialCipher(new KeyringKeyWrapper(ring));
    }

    private final String keyA = b64();
    private final String keyB = b64();

    @Test
    void roundTrip() {
        CredentialCipher c = cipher(Keyring.parse("a:" + keyA));
        byte[] env = c.encrypt(WS, CLUSTER, PLAIN);
        assertThat(c.decrypt(WS, CLUSTER, env)).isEqualTo(PLAIN);
        assertThat(c.keyId(env)).isEqualTo("a");
        assertThat(new String(env, StandardCharsets.ISO_8859_1)).doesNotContain("s3cr3t");
        // fresh data key and nonce every time
        assertThat(c.encrypt(WS, CLUSTER, PLAIN)).isNotEqualTo(env);
    }

    @Test
    void envelopeLayoutIsDocumented() {
        CredentialCipher c = cipher(Keyring.parse("key-1:" + keyA));
        byte[] env = c.encrypt(WS, CLUSTER, PLAIN);
        assertThat(env[0]).isEqualTo((byte) 1);
        assertThat(env[1]).isEqualTo((byte) 5);
        assertThat(new String(env, 2, 5, StandardCharsets.US_ASCII)).isEqualTo("key-1");
        assertThat(env.length).isEqualTo(2 + 5 + 12 + 48 + 12 + PLAIN.length + 16);
    }

    @Test
    void flippingAnyBitOfAnyFieldFailsDecryption() {
        CredentialCipher c = cipher(Keyring.parse("a:" + keyA));
        byte[] env = c.encrypt(WS, CLUSTER, PLAIN);
        int idLen = 1;
        int wrapNonce = 2 + idLen;
        int wrappedDek = wrapNonce + 12;
        int dataNonce = 2 + idLen + 60; // wrap blob = nonce(12) + dek(32) + tag(16) = 60 bytes
        int ciphertext = dataNonce + 12;
        int tag = env.length - 1;
        int[][] fields = {
            {0, 0}, {2, 0}, {wrapNonce, 1}, {wrappedDek, 1}, {dataNonce, 1}, {ciphertext, 1}, {tag, 1}};
        String[] names = {"version", "key id", "wrap nonce", "wrapped DEK", "data nonce", "ciphertext", "tag"};
        for (int i = 0; i < fields.length; i++) {
            byte[] copy = env.clone();
            copy[fields[i][0]] ^= 0x01;
            int idx = i;
            assertThatThrownBy(() -> c.decrypt(WS, CLUSTER, copy)).as(names[idx])
                    .isInstanceOf(CredentialCryptoException.class);
        }
        // the length byte and truncation too
        byte[] lenFlip = env.clone();
        lenFlip[1] ^= 0x01;
        assertThatThrownBy(() -> c.decrypt(WS, CLUSTER, lenFlip)).isInstanceOf(CredentialCryptoException.class);
        assertThatThrownBy(() -> c.decrypt(WS, CLUSTER, Arrays.copyOf(env, env.length - 1)))
                .isInstanceOf(CredentialCryptoException.class);
        assertThatThrownBy(() -> c.decrypt(WS, CLUSTER, new byte[0])).isInstanceOf(CredentialCryptoException.class);
        assertThat(c.decrypt(WS, CLUSTER, env)).isEqualTo(PLAIN);
    }

    @Test
    void aadBindsTheCiphertextToItsRow() {
        CredentialCipher c = cipher(Keyring.parse("a:" + keyA));
        byte[] env = c.encrypt(WS, CLUSTER, PLAIN);
        assertThatThrownBy(() -> c.decrypt(WS, UUID.randomUUID(), env)).isInstanceOf(CredentialCryptoException.class);
        assertThatThrownBy(() -> c.decrypt(UUID.randomUUID(), CLUSTER, env)).isInstanceOf(CredentialCryptoException.class);
    }

    @Test
    void unknownKeyIdIsAClearError() {
        byte[] env = cipher(Keyring.parse("a:" + keyA)).encrypt(WS, CLUSTER, PLAIN);
        CredentialCipher other = cipher(Keyring.parse("b:" + keyB));
        assertThatThrownBy(() -> other.decrypt(WS, CLUSTER, env))
                .isInstanceOf(CredentialCryptoException.class)
                .hasMessageContaining("key id 'a'").hasMessageContaining("not in the keyring");
    }

    @Test
    void wrongKeyMaterialUnderTheSameIdFails() {
        byte[] env = cipher(Keyring.parse("a:" + keyA)).encrypt(WS, CLUSTER, PLAIN);
        assertThatThrownBy(() -> cipher(Keyring.parse("a:" + keyB)).decrypt(WS, CLUSTER, env))
                .isInstanceOf(CredentialCryptoException.class);
    }

    @Test
    void emptyKeyringCannotEncrypt() {
        assertThatThrownBy(() -> cipher(Keyring.empty()).encrypt(WS, CLUSTER, PLAIN))
                .isInstanceOf(CredentialCryptoException.class).hasMessageContaining("STREAMCORE_KEYRING");
    }

    @Test
    void rotationOldKeyStillDecryptsNewWritesUseThePrimaryAndRewrapMovesRows() {
        byte[] old = cipher(Keyring.parse("a:" + keyA)).encrypt(WS, CLUSTER, PLAIN);
        CredentialCipher rotated = cipher(Keyring.parse("b:" + keyB + ",a:" + keyA));
        assertThat(rotated.decrypt(WS, CLUSTER, old)).isEqualTo(PLAIN);
        byte[] fresh = rotated.encrypt(WS, CLUSTER, PLAIN);
        assertThat(rotated.keyId(fresh)).isEqualTo("b");

        byte[] moved = rotated.rewrap(old);
        assertThat(rotated.keyId(moved)).isEqualTo("b");
        assertThat(rotated.decrypt(WS, CLUSTER, moved)).isEqualTo(PLAIN);
        // data untouched: the nonce and ciphertext tail is byte-identical
        int tail = old.length - (2 + 1 + 60);
        assertThat(Arrays.copyOfRange(moved, moved.length - tail, moved.length))
                .isEqualTo(Arrays.copyOfRange(old, old.length - tail, old.length));
        // once re-wrapped, the old key can be dropped
        assertThat(cipher(Keyring.parse("b:" + keyB)).decrypt(WS, CLUSTER, moved)).isEqualTo(PLAIN);
        // and the row binding still holds
        assertThatThrownBy(() -> rotated.decrypt(WS, UUID.randomUUID(), moved)).isInstanceOf(CredentialCryptoException.class);
    }

    @Test
    void keyringParsing(@TempDir Path dir) throws Exception {
        assertThat(Keyring.parse("a:" + keyA + ", b:" + keyB).ids()).containsExactly("a", "b");
        assertThat(Keyring.parse("a:" + keyA).primaryId()).isEqualTo("a");
        assertThatThrownBy(() -> Keyring.parse("a:" + Base64.getEncoder().encodeToString(new byte[16])))
                .hasMessageContaining("exactly 32 bytes").hasMessageNotContaining(keyA);
        assertThatThrownBy(() -> Keyring.parse("a:%%%not-base64%%%")).hasMessageContaining("not valid base64");
        assertThatThrownBy(() -> Keyring.parse("a:" + keyA + ",a:" + keyB)).hasMessageContaining("more than once");
        assertThatThrownBy(() -> Keyring.parse("bad id:" + keyA)).hasMessageContaining("key id must be");
        assertThatThrownBy(() -> Keyring.parse("x".repeat(33) + ":" + keyA)).hasMessageContaining("key id must be");
        assertThatThrownBy(() -> Keyring.parse(keyA)).hasMessageContaining("id:base64key");

        Path file = dir.resolve("keyring");
        Files.write(file, List.of("# primary", "", "p:" + keyA, "  # retired", "o:" + keyB));
        assertThat(Keyring.parseFile(file).ids()).containsExactly("p", "o");
        assertThatThrownBy(() -> Keyring.parseFile(dir.resolve("missing"))).isInstanceOf(CredentialCryptoException.class);
        assertThat(Keyring.parse("a:" + keyA).toString()).doesNotContain(keyA).contains("***");
        assertThat(Keyring.generatedDevKey().primaryId()).startsWith("dev-");
    }
}
