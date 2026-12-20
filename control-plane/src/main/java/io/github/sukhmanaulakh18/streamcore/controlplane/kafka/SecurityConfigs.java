package io.github.sukhmanaulakh18.streamcore.controlplane.kafka;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterCredentials;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the security part of a Kafka client config from decrypted credentials. This is the only place credentials
 * become client config. Never log the result. {@code ssl.endpoint.identification.algorithm} is left at the client
 * default (https), so hostnames are verified.
 */
public final class SecurityConfigs {

    private SecurityConfigs() {}

    public static Map<String, Object> build(ClusterConnection c) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("security.protocol", c.securityProtocol());
        ClusterCredentials creds = c.credentials();
        if (creds == null) {
            return p;
        }
        if (creds.sasl() != null) {
            p.put("sasl.mechanism", creds.sasl().mechanism());
            p.put("sasl.jaas.config", jaas(creds.sasl().mechanism(), creds.sasl().username(), creds.sasl().password()));
        }
        if (creds.tls() != null) {
            ClusterCredentials.Tls t = creds.tls();
            if (present(t.caPem())) {
                p.put("ssl.truststore.type", "PEM");
                p.put("ssl.truststore.certificates", t.caPem());
            }
            if (present(t.clientCertPem()) && present(t.clientKeyPem())) {
                p.put("ssl.keystore.type", "PEM");
                p.put("ssl.keystore.certificate.chain", t.clientCertPem());
                p.put("ssl.keystore.key", t.clientKeyPem());
                if (present(t.clientKeyPassword())) {
                    p.put("ssl.key.password", t.clientKeyPassword());
                }
            }
        }
        return p;
    }

    static String jaas(String mechanism, String username, String password) {
        String module = "PLAIN".equals(mechanism)
                ? "org.apache.kafka.common.security.plain.PlainLoginModule"
                : "org.apache.kafka.common.security.scram.ScramLoginModule";
        return module + " required username=\"" + escape(username) + "\" password=\"" + escape(password) + "\";";
    }

    /** JAAS quoted strings: backslash and double quote are escaped with a backslash. */
    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }
}
