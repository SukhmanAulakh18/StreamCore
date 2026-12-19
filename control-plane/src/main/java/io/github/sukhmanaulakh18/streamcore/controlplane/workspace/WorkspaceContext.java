package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import java.util.UUID;

/** The resolved workspace of a request and the caller's effective role in it. Controllers receive this, never the slug. */
public record WorkspaceContext(UUID id, String slug, Role role, Caller caller) {}
