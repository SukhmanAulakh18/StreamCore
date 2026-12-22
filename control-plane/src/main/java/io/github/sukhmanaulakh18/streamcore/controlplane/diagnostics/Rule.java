package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import java.util.List;

/** A pure function from a snapshot to findings: no I/O, no clock, so the same snapshot always gives the same result. */
public interface Rule {

    String id();

    List<Finding> evaluate(DiagnosticSnapshot s, Thresholds t);
}
