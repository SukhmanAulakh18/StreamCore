package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

/**
 * Write-only Kafka credentials (ADR-0017). Every {@code toString()} prints {@code ***}: these objects must never reach
 * a log line.
 */
public record ClusterCredentials(Sasl sasl, Tls tls) {

    public record Sasl(String mechanism, String username, String password) {
        @Override
        public String toString() {
            return "Sasl[***]";
        }
    }

    public record Tls(String caPem, String clientCertPem, String clientKeyPem, String clientKeyPassword) {
        @Override
        public String toString() {
            return "Tls[***]";
        }
    }

    @Override
    public String toString() {
        return "ClusterCredentials[***]";
    }
}
