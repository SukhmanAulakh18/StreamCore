package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import java.util.List;

/** The optional model of ADR-0023. It sees one stored snapshot and the rule findings; nothing it returns is executed. */
public interface DiagnosisModel {

    /** Never throws for a failing model: the outcome is in the result's status and fixed error text. */
    ModelResult diagnose(DiagnosticSnapshot snapshot, List<Finding> findings);
}
