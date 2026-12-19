package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException.FieldError;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Validates credentials against the security protocol and parses every PEM. Messages never echo a secret or a PEM.
 */
final class CredentialValidator {

    static final Set<String> MECHANISMS = Set.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    private static final int MAX_PEM = 65536;
    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN ([A-Z ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

    private CredentialValidator() {}

    static boolean isSasl(String protocol) {
        return "SASL_PLAINTEXT".equals(protocol) || "SASL_SSL".equals(protocol);
    }

    static boolean isTls(String protocol) {
        return "SSL".equals(protocol) || "SASL_SSL".equals(protocol);
    }

    /** Protocol rules plus content checks for new credentials ({@code creds} may be null for none). */
    static void validate(String protocol, ClusterCredentials creds, List<FieldError> errors) {
        if (creds == null) {
            fits(protocol, false, false, errors, "credentials");
            return;
        }
        fits(protocol, creds.sasl() != null, creds.tls() != null, errors, "credentials");
        validateContent(creds, errors);
    }

    /** Field and PEM checks that do not depend on the security protocol. */
    static void validateContent(ClusterCredentials creds, List<FieldError> errors) {
        if (creds.sasl() != null) {
            validateSasl(creds.sasl(), errors);
        }
        if (creds.tls() != null) {
            validateTls(creds.tls(), errors);
        }
    }

    /** Whether a set of credentials with these parts is allowed with {@code protocol}. */
    static void fits(String protocol, boolean hasSasl, boolean hasTls, List<FieldError> errors, String field) {
        if (isSasl(protocol) && !hasSasl) {
            errors.add(new FieldError(field + ".sasl", protocol + " requires SASL credentials."));
        }
        if (!isSasl(protocol) && hasSasl) {
            errors.add(new FieldError(field + ".sasl", "SASL credentials need securityProtocol SASL_PLAINTEXT or SASL_SSL."));
        }
        if (!isTls(protocol) && hasTls) {
            errors.add(new FieldError(field + ".tls", "TLS settings need securityProtocol SSL or SASL_SSL."));
        }
    }

    private static void validateSasl(ClusterCredentials.Sasl s, List<FieldError> errors) {
        if (s.mechanism() == null || !MECHANISMS.contains(s.mechanism())) {
            errors.add(new FieldError("credentials.sasl.mechanism", "Must be one of PLAIN, SCRAM-SHA-256, SCRAM-SHA-512."));
        }
        text(s.username(), 256, "credentials.sasl.username", errors);
        text(s.password(), 1024, "credentials.sasl.password", errors);
    }

    private static void text(String v, int max, String field, List<FieldError> errors) {
        if (v == null || v.isEmpty() || v.length() > max) {
            errors.add(new FieldError(field, "Must be 1 to " + max + " characters."));
        } else if (v.chars().anyMatch(Character::isISOControl)) {
            errors.add(new FieldError(field, "Must not contain control characters."));
        }
    }

    private static void validateTls(ClusterCredentials.Tls t, List<FieldError> errors) {
        boolean cert = CredentialSummary.present(t.clientCertPem());
        boolean key = CredentialSummary.present(t.clientKeyPem());
        if (cert != key) {
            errors.add(new FieldError(cert ? "credentials.tls.clientKeyPem" : "credentials.tls.clientCertPem",
                    "clientCertPem and clientKeyPem must be set together."));
        }
        if (CredentialSummary.present(t.clientKeyPassword()) && !key) {
            errors.add(new FieldError("credentials.tls.clientKeyPassword", "Needs clientKeyPem."));
        }
        if (t.clientKeyPassword() != null && t.clientKeyPassword().length() > 1024) {
            errors.add(new FieldError("credentials.tls.clientKeyPassword", "Must be at most 1024 characters."));
        }
        if (CredentialSummary.present(t.caPem()) && invalidCerts(t.caPem())) {
            errors.add(new FieldError("credentials.tls.caPem", "Must contain one or more valid PEM certificates."));
        }
        if (cert && invalidCerts(t.clientCertPem())) {
            errors.add(new FieldError("credentials.tls.clientCertPem", "Must contain one or more valid PEM certificates."));
        }
        if (key) {
            String problem = keyProblem(t.clientKeyPem(), t.clientKeyPassword());
            if (problem != null) {
                errors.add(new FieldError("credentials.tls.clientKeyPem", problem));
            }
        }
    }

    static boolean invalidCerts(String pem) {
        if (pem.length() > MAX_PEM || !pem.contains("-----BEGIN CERTIFICATE-----")) {
            return true;
        }
        try {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            return certs.isEmpty();
        } catch (GeneralSecurityException | RuntimeException e) {
            return true;
        }
    }

    /** Null when the key is a usable PKCS#8 PEM (decrypted with {@code password} when encrypted); else a safe message. */
    static String keyProblem(String pem, String password) {
        if (pem.length() > MAX_PEM) {
            return "Is too long.";
        }
        Matcher m = PEM_BLOCK.matcher(pem);
        if (!m.find()) {
            return "Must be a PKCS#8 PEM private key (BEGIN PRIVATE KEY or BEGIN ENCRYPTED PRIVATE KEY).";
        }
        String type = m.group(1);
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(m.group(2));
        } catch (IllegalArgumentException e) {
            return "Is not valid PEM.";
        }
        try {
            byte[] pkcs8;
            if ("PRIVATE KEY".equals(type)) {
                pkcs8 = der;
            } else if ("ENCRYPTED PRIVATE KEY".equals(type)) {
                if (!CredentialSummary.present(password)) {
                    return "Is encrypted; clientKeyPassword is required.";
                }
                pkcs8 = decrypt(der, password);
            } else {
                return "Must be a PKCS#8 PEM private key (BEGIN PRIVATE KEY or BEGIN ENCRYPTED PRIVATE KEY).";
            }
            return parsePkcs8(pkcs8) ? null : "Is not a supported PKCS#8 private key.";
        } catch (GeneralSecurityException | java.io.IOException | RuntimeException e) {
            return "Cannot be read as a PKCS#8 private key (wrong password or unsupported format).";
        }
    }

    private static byte[] decrypt(byte[] der, String password) throws GeneralSecurityException, java.io.IOException {
        EncryptedPrivateKeyInfo info = new EncryptedPrivateKeyInfo(der);
        SecretKey key = SecretKeyFactory.getInstance(info.getAlgName()).generateSecret(new PBEKeySpec(password.toCharArray()));
        Cipher cipher = Cipher.getInstance(info.getAlgName());
        cipher.init(Cipher.DECRYPT_MODE, key, info.getAlgParameters());
        return info.getKeySpec(cipher).getEncoded();
    }

    private static boolean parsePkcs8(byte[] pkcs8) {
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(pkcs8);
        for (String alg : List.of("RSA", "EC", "EdDSA", "DSA", "RSASSA-PSS", "XDH")) {
            try {
                KeyFactory.getInstance(alg).generatePrivate(spec);
                return true;
            } catch (GeneralSecurityException e) {
                // try the next algorithm
            }
        }
        return false;
    }
}
