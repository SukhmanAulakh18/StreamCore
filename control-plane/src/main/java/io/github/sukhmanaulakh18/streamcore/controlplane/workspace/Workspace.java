package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import java.time.Instant;
import java.util.UUID;

public record Workspace(UUID id, String slug, String name, Instant createdAt) {}
