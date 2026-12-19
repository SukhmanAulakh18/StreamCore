package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

/** What is stored, without any secret (the API's {@code credentialSummary}). */
public record CredentialSummary(String saslMechanism, String saslUsername, boolean tlsCa, boolean tlsClientCert) {

    public static CredentialSummary of(ClusterCredentials c) {
        return new CredentialSummary(
                c.sasl() == null ? null : c.sasl().mechanism(),
                c.sasl() == null ? null : c.sasl().username(),
                c.tls() != null && present(c.tls().caPem()),
                c.tls() != null && present(c.tls().clientCertPem()));
    }

    boolean hasSasl() {
        return saslMechanism != null;
    }

    boolean hasTls() {
        return tlsCa || tlsClientCert;
    }

    static boolean present(String s) {
        return s != null && !s.isBlank();
    }
}
