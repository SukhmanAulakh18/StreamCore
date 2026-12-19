package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Builds the keyring from {@code STREAMCORE_KEYRING} or {@code STREAMCORE_KEYRING_FILE} (exactly one) or a dev key. */
@Configuration(proxyBeanMethods = false)
public class CryptoConfig {

    private static final Logger log = LoggerFactory.getLogger(CryptoConfig.class);

    @Bean
    Keyring keyring(StreamcoreProperties props) {
        boolean inline = props.keyring() != null && !props.keyring().isBlank();
        boolean file = props.keyringFile() != null && !props.keyringFile().isBlank();
        boolean dev = props.crypto().devKey();
        if (inline && file) {
            throw new CredentialCryptoException(
                    "Set only one of STREAMCORE_KEYRING and STREAMCORE_KEYRING_FILE, not both.");
        }
        if (dev && (inline || file)) {
            throw new CredentialCryptoException(
                    "streamcore.crypto.dev-key=true cannot be combined with a configured keyring.");
        }
        if (inline) {
            return Keyring.parse(props.keyring());
        }
        if (file) {
            return Keyring.parseFile(Path.of(props.keyringFile()));
        }
        if (dev) {
            Keyring k = Keyring.generatedDevKey();
            log.warn("##########################################################################################");
            log.warn("# streamcore.crypto.dev-key=true: using a random IN-MEMORY encryption key ({}).", k.primaryId());
            log.warn("# Stored cluster credentials become unreadable after a restart. NEVER use this in production.");
            log.warn("# Set STREAMCORE_KEYRING instead (see docs/deploy/compose.md).");
            log.warn("##########################################################################################");
            return k;
        }
        return Keyring.empty();
    }

    @Bean
    KeyWrapper keyWrapper(Keyring keyring) {
        return new KeyringKeyWrapper(keyring);
    }

    @Bean
    CredentialCipher credentialCipher(KeyWrapper wrapper) {
        return new CredentialCipher(wrapper);
    }
}
