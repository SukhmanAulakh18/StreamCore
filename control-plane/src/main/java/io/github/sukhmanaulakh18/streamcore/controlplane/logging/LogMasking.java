package io.github.sukhmanaulakh18.streamcore.controlplane.logging;

import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

/** Installs {@link SecretMaskingFilter} when the application starts. */
@Component
class LogMasking {

    @PostConstruct
    void install() {
        SecretMaskingFilter.install();
    }
}
