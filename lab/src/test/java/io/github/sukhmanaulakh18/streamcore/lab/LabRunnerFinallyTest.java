package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Cleanup must run however a step ends. No Docker: the steps are fakes. */
class LabRunnerFinallyTest {

    private static LabRunner.Run runWhere(Runnable step, AtomicBoolean cleaned) {
        Target target = new Target("localhost:1", Map.of(), "jdbc:none", "u", "p", null);
        LabRunRequest req = LabRunRequest.of(ExperimentId.DUPLICATE, Map.of(), Set.of());
        RunConfig cfg = ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of());
        return new LabRunner.Run(req, target, cfg, ProgressListener.NONE, CancellationToken.NONE) {
            @Override
            Map<String, Object> setup() {
                step.run();
                return Map.of();
            }

            @Override
            String cleanup() {
                cleaned.set(true);
                return "done";
            }
        };
    }

    @Test
    void cleanupRunsWhenAStepThrowsAnError() {
        AtomicBoolean cleaned = new AtomicBoolean();
        LabRunner.Run run = runWhere(() -> {
            throw new OutOfMemoryError("simulated");
        }, cleaned);
        assertThatThrownBy(run::execute).isInstanceOf(OutOfMemoryError.class);
        assertThat(cleaned).isTrue();
    }

    @Test
    void cleanupRunsWhenAStepThrowsARuntimeException() {
        AtomicBoolean cleaned = new AtomicBoolean();
        LabRunner.Run run = runWhere(() -> {
            throw new IllegalStateException("boom");
        }, cleaned);
        assertThatThrownBy(run::execute).isInstanceOf(LabException.class);
        assertThat(cleaned).isTrue();
    }
}
