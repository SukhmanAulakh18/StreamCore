package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException.FieldError;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class CredentialValidatorTest {

    static final String CERT = selfSigned();

    /** Throwaway EC P-256 test key (never used anywhere), plain and as openssl PBES2/AES-256 encrypted with "pw-1". */
    static final String EC_KEY = "-----BEGIN PRIVATE KEY-----\n" +
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg56SlZ8HDDp1RWQxm\n" +
            "oKRKsDqGD9eEwJT01HGiquRox2KhRANCAARrMl7Z9M4KjqaThra+OXXxJkNmY4PQ\n" +
            "00p7yyAQA/b4AN+4URv0SR5Azqq5oyP+HWIsHWIfwUInOtBxLnL2Obmj\n" +
            "-----END PRIVATE KEY-----\n";
    static final String EC_KEY_ENCRYPTED = "-----BEGIN ENCRYPTED PRIVATE KEY-----\n" +
            "MIHsMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAihevxcIRQqZgICCAAw\n" +
            "DAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEENIfLlBRBIyQ3bYLILp3JpEEgZBE\n" +
            "9xYZL2qhOhy56Nvul/D8uxLzPxk3/cdck4n4Zf3toq4PxdtMVhniTodVVeRT7rCm\n" +
            "87fAvsYtc6CDx1AOsXfq4kVajZrOpuNv0opV/tqiuDgzPQF+xYqCzCkDy912W4Yx\n" +
            "UWeKG/rMqtqrfPh4PlzceN6zDcbjA3XQMmx2d6FtgfRto6fSkKcXZ3R+YkIJ8BI=\n" +
            "-----END ENCRYPTED PRIVATE KEY-----\n";

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    /** A real certificate without BouncyCastle: the JDK's keytool builds it. */
    static String selfSigned() {
        try {
            Path dir = Files.createTempDirectory("cert");
            Process p = new ProcessBuilder("keytool", "-genkeypair", "-alias", "t", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", dir.resolve("k.p12").toString(),
                    "-storepass", "changeit").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            p.waitFor();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(dir.resolve("k.p12"))) {
                ks.load(in, "changeit".toCharArray());
            }
            return pem("CERTIFICATE", ((X509Certificate) ks.getCertificate("t")).getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<FieldError> run(String protocol, ClusterCredentials c) {
        List<FieldError> errors = new ArrayList<>();
        CredentialValidator.validate(protocol, c, errors);
        return errors;
    }

    private static List<String> fields(List<FieldError> e) {
        return e.stream().map(FieldError::field).toList();
    }

    private static ClusterCredentials sasl(String mech) {
        return new ClusterCredentials(new ClusterCredentials.Sasl(mech, "alice", "pw"), null);
    }

    private static ClusterCredentials tls(String ca, String cert, String key, String pw) {
        return new ClusterCredentials(null, new ClusterCredentials.Tls(ca, cert, key, pw));
    }

    @Test
    void protocolRules() {
        assertThat(run("PLAINTEXT", null)).isEmpty();
        assertThat(run("SSL", null)).isEmpty();
        assertThat(fields(run("SASL_PLAINTEXT", null))).containsExactly("credentials.sasl");
        assertThat(fields(run("SASL_SSL", new ClusterCredentials(null, null)))).containsExactly("credentials.sasl");
        assertThat(run("SASL_SSL", sasl("PLAIN"))).isEmpty();
        assertThat(run("SASL_PLAINTEXT", sasl("SCRAM-SHA-256"))).isEmpty();
        assertThat(fields(run("PLAINTEXT", sasl("PLAIN")))).containsExactly("credentials.sasl");
        assertThat(fields(run("SSL", sasl("PLAIN")))).containsExactly("credentials.sasl");
        assertThat(fields(run("PLAINTEXT", tls(CERT, null, null, null)))).containsExactly("credentials.tls");
        assertThat(run("SSL", tls(CERT, null, null, null))).isEmpty();
    }

    @Test
    void saslFields() {
        assertThat(fields(run("SASL_SSL", sasl("SCRAM-SHA-1")))).containsExactly("credentials.sasl.mechanism");
        assertThat(fields(run("SASL_SSL", new ClusterCredentials(new ClusterCredentials.Sasl("PLAIN", "", "x"), null))))
                .containsExactly("credentials.sasl.username");
        assertThat(fields(run("SASL_SSL", new ClusterCredentials(new ClusterCredentials.Sasl("PLAIN", "u", "a\nb"), null))))
                .containsExactly("credentials.sasl.password");
        assertThat(fields(run("SASL_SSL", new ClusterCredentials(new ClusterCredentials.Sasl("PLAIN", "u", "x".repeat(1025)), null))))
                .containsExactly("credentials.sasl.password");
    }

    @Test
    void pemRules() throws Exception {
        String key = EC_KEY;
        assertThat(run("SSL", tls(CERT, CERT, key, null))).isEmpty();
        assertThat(run("SSL", tls(null, CERT, EC_KEY_ENCRYPTED, "pw-1"))).isEmpty();

        assertThat(fields(run("SSL", tls("junk", null, null, null)))).containsExactly("credentials.tls.caPem");
        assertThat(fields(run("SSL", tls(null, CERT, null, null)))).containsExactly("credentials.tls.clientKeyPem");
        assertThat(fields(run("SSL", tls(null, null, key, null)))).containsExactly("credentials.tls.clientCertPem");
        assertThat(fields(run("SSL", tls(null, CERT, "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----", null))))
                .containsExactly("credentials.tls.clientKeyPem");
        assertThat(fields(run("SSL", tls(null, CERT, EC_KEY_ENCRYPTED, null))))
                .containsExactly("credentials.tls.clientKeyPem");
        assertThat(fields(run("SSL", tls(null, CERT, EC_KEY_ENCRYPTED, "wrong"))))
                .containsExactly("credentials.tls.clientKeyPem");
        assertThat(fields(run("SSL", tls(null, CERT, pem("PRIVATE KEY", new byte[] {1, 2, 3}), null))))
                .containsExactly("credentials.tls.clientKeyPem");
        assertThat(fields(run("SSL", tls(null, null, null, "pw")))).containsExactly("credentials.tls.clientKeyPassword");
    }

    @Test
    void errorMessagesNeverEchoSecrets() {
        String secret = "TOP-SECRET-VALUE";
        List<FieldError> errors = run("SSL", new ClusterCredentials(
                new ClusterCredentials.Sasl("BAD", "u", secret), new ClusterCredentials.Tls(secret, secret, secret, secret)));
        assertThat(errors).isNotEmpty();
        assertThat(errors.toString()).doesNotContain(secret);
    }

    @Test
    void toStringMasksEverything() {
        ClusterCredentials c = new ClusterCredentials(new ClusterCredentials.Sasl("PLAIN", "alice", "pw-secret"),
                new ClusterCredentials.Tls("ca-secret", "cert", "key-secret", "kp-secret"));
        String text = c + " " + c.sasl() + " " + c.tls() + " " + new ClusterCreate("n", "b", "SSL", c, null)
                + " " + new ClusterUpdate("n", "b", "SSL", c, null, null);
        assertThat(text).contains("***").doesNotContain("pw-secret").doesNotContain("alice").doesNotContain("ca-secret")
                .doesNotContain("key-secret").doesNotContain("kp-secret");
    }
}
