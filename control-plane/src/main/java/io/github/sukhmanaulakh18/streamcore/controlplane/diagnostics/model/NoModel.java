package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import java.util.List;

/** The default: no model and no network call. */
public final class NoModel implements DiagnosisModel {

    @Override
    public ModelResult diagnose(DiagnosticSnapshot snapshot, List<Finding> findings) {
        return ModelResult.notConfigured();
    }
}
