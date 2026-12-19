package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import java.time.Instant;

public record Member(UserView user, String role, Instant joinedAt) {}
