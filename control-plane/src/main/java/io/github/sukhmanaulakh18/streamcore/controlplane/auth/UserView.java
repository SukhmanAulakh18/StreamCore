package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.UUID;

/** A user as the API shows them. Never carries the password hash. */
public record UserView(UUID id, String email, String displayName) {}
