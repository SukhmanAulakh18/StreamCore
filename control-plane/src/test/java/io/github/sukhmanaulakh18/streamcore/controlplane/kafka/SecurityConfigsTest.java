package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterCredentials;
import java.util.List;
import java.util.Map;
import javax.security.auth.login.AppConfigurationEntry;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.security.JaasContext;
import org.junit.jupiter.api.Test;

class SecurityConfigsTest {

    private static ClusterConnection conn(String protocol, ClusterCredentials c) {
        return new ClusterConnection("localhost:9092", protocol, c);
    }

    @Test
    void plaintextHasOnlyTheProtocol() {
        assertThat(SecurityConfigs.build(ClusterConnection.plaintext("localhost:9092")))
                .containsExactly(Map.entry("security.protocol", "PLAINTEXT"));
    }

    @Test
    void jaasEscapesQuotesAndBackslashesAndKafkaParsesThemBack() {
        String user = "al\"ice\\x";
        String password = "p\"w\\\"d\\\\ ;=#'";
        for (String mech : List.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512")) {
            Map<String, Object> cfg = SecurityConfigs.build(conn("SASL_PLAINTEXT",
                    new ClusterCredentials(new ClusterCredentials.Sasl(mech, user, password), null)));
            assertThat(cfg).containsEntry("security.protocol", "SASL_PLAINTEXT").containsEntry("sasl.mechanism", mech);
            JaasContext ctx = JaasContext.loadClientContext(
                    Map.of("sasl.jaas.config", new Password((String) cfg.get("sasl.jaas.config"))));
            AppConfigurationEntry entry = ctx.configurationEntries().get(0);
            assertThat(entry.getOptions().get("username")).isEqualTo(user);
            assertThat(entry.getOptions().get("password")).isEqualTo(password);
            assertThat(entry.getLoginModuleName()).endsWith(mech.equals("PLAIN") ? "PlainLoginModule" : "ScramLoginModule");
        }
    }

    @Test
    void tlsUsesPemStoresAndKeepsHostnameVerificationAtItsDefault() {
        Map<String, Object> cfg = SecurityConfigs.build(conn("SASL_SSL", new ClusterCredentials(
                new ClusterCredentials.Sasl("PLAIN", "u", "p"),
                new ClusterCredentials.Tls("CA-PEM", "CERT-PEM", "KEY-PEM", "KEY-PW"))));
        assertThat(cfg).containsEntry("ssl.truststore.type", "PEM").containsEntry("ssl.truststore.certificates", "CA-PEM")
                .containsEntry("ssl.keystore.type", "PEM").containsEntry("ssl.keystore.certificate.chain", "CERT-PEM")
                .containsEntry("ssl.keystore.key", "KEY-PEM").containsEntry("ssl.key.password", "KEY-PW")
                .doesNotContainKey("ssl.endpoint.identification.algorithm");

        Map<String, Object> caOnly = SecurityConfigs.build(conn("SSL",
                new ClusterCredentials(null, new ClusterCredentials.Tls("CA-PEM", null, null, null))));
        assertThat(caOnly).containsEntry("ssl.truststore.certificates", "CA-PEM")
                .doesNotContainKeys("ssl.keystore.type", "ssl.keystore.key", "ssl.key.password", "sasl.jaas.config");

        assertThat(SecurityConfigs.build(conn("SSL", null))).containsExactly(Map.entry("security.protocol", "SSL"));
    }

    @Test
    void connectionToStringHidesCredentials() {
        String text = conn("SASL_SSL", new ClusterCredentials(new ClusterCredentials.Sasl("PLAIN", "u", "hunter2"), null)).toString();
        assertThat(text).contains("localhost:9092").doesNotContain("hunter2");
    }
}
