package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CryptoStartup;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.Keyring;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.KeyringKeyWrapper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ADR-0017: startup refuses unreadable credentials; the admin re-wrap moves every data key to the primary key. */
class CryptoStartupTest {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static UUID LOCAL;
    private static final byte[] PLAIN = "{\"sasl\":{\"mechanism\":\"PLAIN\",\"username\":\"u\",\"password\":\"pw\"}}"
            .getBytes(StandardCharsets.UTF_8);

    private final String oldKey = key();
    private final String newKey = key();
    private final UUID clusterId = UUID.randomUUID();
    private static final List<Integer> EXITS = new ArrayList<>();

    private static String key() {
        byte[] k = new byte[32];
        RANDOM.nextBytes(k);
        return Base64.getEncoder().encodeToString(k);
    }

    @Configuration(proxyBeanMethods = false)
    static class RecordExit {
        @Bean
        CryptoStartup.Exit exit() {
            return EXITS::add;
        }
    }

    @BeforeAll
    static void migrateOnce() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ControlPlaneApplication.class, RecordExit.class)
                .run(baseArgs().stream().map(x -> "--" + x).toArray(String[]::new))) {
            assertThat(ctx.isRunning()).isTrue();
        }
        LOCAL = IntegrationTestBase.workspaceId("local");
    }

    @BeforeEach
    void seedRowEncryptedWithTheOldKey() {
        EXITS.clear();
        IntegrationTestBase.cleanClusters();
        byte[] envelope = new CredentialCipher(new KeyringKeyWrapper(Keyring.parse("old:" + oldKey)))
                .encrypt(LOCAL, clusterId, PLAIN);
        IntegrationTestBase.ownerTx(LOCAL, j -> j.sql(
                "insert into clusters (id, workspace_id, name, bootstrap_servers, security_protocol, credentials_ciphertext,"
                        + " credentials_key_id, credential_summary, created_at, updated_at)"
                        + " values (:id, :ws, 'crypto-row', 'localhost:9092', 'SASL_PLAINTEXT', :ct, 'old',"
                        + " cast('{\"saslMechanism\":\"PLAIN\",\"saslUsername\":\"u\",\"tlsCa\":false,\"tlsClientCert\":false}' as jsonb),"
                        + " :now, :now)")
                .param("id", clusterId).param("ws", LOCAL).param("ct", envelope)
                .param("now", Timestamp.from(Instant.now())).update());
    }

    private static List<String> baseArgs() {
        return new ArrayList<>(List.of(
                "server.port=0",
                "spring.datasource.url=" + IntegrationTestBase.POSTGRES.getJdbcUrl(),
                "spring.datasource.username=streamcore_app",
                "spring.datasource.password=" + IntegrationTestBase.APP_PASSWORD,
                "spring.flyway.url=" + IntegrationTestBase.POSTGRES.getJdbcUrl(),
                "spring.flyway.user=streamcore_owner",
                "spring.flyway.password=" + IntegrationTestBase.OWNER_PASSWORD));
    }

    private ConfigurableApplicationContext start(String... extra) {
        List<String> props = baseArgs();
        props.addAll(List.of(extra));
        return new SpringApplicationBuilder(ControlPlaneApplication.class, RecordExit.class)
                .run(props.stream().map(x -> "--" + x).toArray(String[]::new));
    }

    private byte[] stored() {
        return IntegrationTestBase.ownerTx(LOCAL, j -> j.sql("select credentials_ciphertext from clusters where id = :id")
                .param("id", clusterId).query(byte[].class).single());
    }

    private String storedKeyId() {
        return IntegrationTestBase.ownerTx(LOCAL, j -> j.sql("select credentials_key_id from clusters where id = :id")
                .param("id", clusterId).query(String.class).single());
    }

    @Test
    void refusesToStartWhenTheKeyIdIsMissingFromTheKeyring() {
        assertThatThrownBy(() -> start("streamcore.keyring=new:" + newKey))
                .hasMessage("Cluster credentials were encrypted with key id 'old', which is not in the keyring ([new])."
                        + " Add that key back, or re-enter the credentials. A streamcore.crypto.dev-key is regenerated on every"
                        + " start and cannot read credentials written by an earlier run.");
    }

    @Test
    void refusesToStartWithAnEmptyKeyringWhenCredentialsExist() {
        assertThatThrownBy(() -> start())
                .hasMessage("Cluster credentials are stored but no keyring is configured."
                        + " Set STREAMCORE_KEYRING or STREAMCORE_KEYRING_FILE with the key(s) that encrypted them.");
    }

    @Test
    void aDevKeyCannotReadCredentialsWrittenByAnotherKey() {
        assertThatThrownBy(() -> start("streamcore.crypto.dev-key=true"))
                .hasMessageContaining("key id 'old'").hasMessageContaining("dev-key");
    }

    @Test
    void emptyKeyringStartsWhenNoCredentialsExist() {
        IntegrationTestBase.cleanClusters();
        try (ConfigurableApplicationContext ctx = start()) {
            assertThat(ctx.isRunning()).isTrue();
        }
    }

    @Test
    void bothKeyringSourcesOrDevKeyPlusKeyringAreRefused() {
        assertThatThrownBy(() -> start("streamcore.keyring=old:" + oldKey, "streamcore.keyring-file=/nonexistent"))
                .hasRootCauseMessage("Set only one of STREAMCORE_KEYRING and STREAMCORE_KEYRING_FILE, not both.");
        assertThatThrownBy(() -> start("streamcore.keyring=old:" + oldKey, "streamcore.crypto.dev-key=true"))
                .rootCause().hasMessageContaining("dev-key");
    }

    @Test
    void rotationStartsWithBothKeysThenRewrapMovesTheRowAndTheOldKeyCanGo() {
        String ring = "new:" + newKey + ",old:" + oldKey;
        byte[] before = stored();
        try (ConfigurableApplicationContext ctx = start("streamcore.keyring=" + ring)) {
            assertThat(ctx.isRunning()).isTrue();
        }
        assertThat(storedKeyId()).isEqualTo("old");

        // admin flag: re-wrap, then exit
        try (ConfigurableApplicationContext ctx = start("streamcore.keyring=" + ring, "streamcore.crypto.rewrap=true")) {
            assertThat(EXITS).containsExactly(0);
            assertThat(ctx.isActive()).isFalse();
        }
        assertThat(storedKeyId()).isEqualTo("new");
        byte[] after = stored();
        assertThat(after).isNotEqualTo(before);
        // data untouched: same trailing nonce + ciphertext
        int tail = before.length - (2 + 3 + 60);
        assertThat(java.util.Arrays.copyOfRange(after, after.length - tail, after.length))
                .isEqualTo(java.util.Arrays.copyOfRange(before, before.length - tail, before.length));
        assertThat(new CredentialCipher(new KeyringKeyWrapper(Keyring.parse("new:" + newKey))).decrypt(LOCAL, clusterId, after))
                .isEqualTo(PLAIN);

        // the old key can now be removed
        try (ConfigurableApplicationContext ctx = start("streamcore.keyring=new:" + newKey)) {
            assertThat(ctx.isRunning()).isTrue();
        }
        // a second re-wrap changes nothing
        try (ConfigurableApplicationContext ctx = start("streamcore.keyring=new:" + newKey, "streamcore.crypto.rewrap=true")) {
            assertThat(ctx.isActive()).isFalse();
        }
        assertThat(stored()).isEqualTo(after);
    }
}
