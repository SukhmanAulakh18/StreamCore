package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

/** A workspace's guardrails (ADR-0026). {@code warning} is set when the settings leave something only partly usable. */
public record WorkspaceSettings(boolean requireSecondApprover, String payloadMinRole, String warning) {}
