package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Runs before every other runner: refuses to start when stored credentials cannot be read, and with
 * {@code --streamcore.crypto.rewrap=true} re-wraps all data keys under the primary key and exits (admin-only; run it
 * from a shell on the host, there is no API for it).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CryptoStartup implements ApplicationRunner {

    /** Replaceable in tests. */
    public interface Exit {
        void exit(int code);
    }

    private final CredentialMaintenance maintenance;
    private final StreamcoreProperties properties;
    private final ConfigurableApplicationContext context;
    private final Exit exit;

    public CryptoStartup(CredentialMaintenance maintenance, StreamcoreProperties properties,
            ConfigurableApplicationContext context, java.util.Optional<Exit> exit) {
        this.maintenance = maintenance;
        this.properties = properties;
        this.context = context;
        this.exit = exit.orElse(System::exit);
    }

    @Override
    public void run(ApplicationArguments args) {
        maintenance.verifyKeyring();
        if (properties.crypto().rewrap()) {
            maintenance.rewrapAll();
            exit.exit(SpringApplication.exit(context, () -> 0));
        }
    }
}
