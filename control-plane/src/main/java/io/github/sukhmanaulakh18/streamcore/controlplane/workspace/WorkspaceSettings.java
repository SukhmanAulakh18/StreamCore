package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

/**
 * A workspace's guardrails (ADR-0026, ADR-0028) and sign-in requirements (ADR-0029). {@code warning} is set when the
 * settings leave something only partly usable.
 */
public record WorkspaceSettings(boolean requireSecondApprover, String payloadMinRole, boolean requireSso, boolean requireMfa,
        boolean modelProposals, String warning) {}
