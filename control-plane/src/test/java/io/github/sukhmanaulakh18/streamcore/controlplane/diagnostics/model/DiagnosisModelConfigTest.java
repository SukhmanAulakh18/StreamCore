package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties.Diagnostics.Model;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class DiagnosisModelConfigTest {

    private static Model model(Model.Provider provider, int maxTurns) {
        return new Model(provider, "claude-opus-5-6", "medium", maxTurns, 16000, Duration.ofSeconds(120), true, null, 2);
    }

    @Test
    void theDefaultNeedsNoKeyAndUsesNoModel() {
        DiagnosisModel none = DiagnosisModelConfig.create(model(Model.Provider.NONE, 8), name -> {
            throw new AssertionError("the environment must not be read");
        });

        assertThat(none).isInstanceOf(NoModel.class);
        assertThat(none.diagnose(null, null).status()).isEqualTo(ModelResult.Status.SKIPPED);
    }

    @Test
    void anthropicWithoutAKeyFailsNamingTheVariable() {
        assertThatThrownBy(() -> DiagnosisModelConfig.create(model(Model.Provider.ANTHROPIC, 8), name -> null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    @Test
    void turnsAreCappedAtSixteen() {
        assertThatThrownBy(() -> model(Model.Provider.NONE, 17)).hasMessageContaining("max-turns");
    }
}
