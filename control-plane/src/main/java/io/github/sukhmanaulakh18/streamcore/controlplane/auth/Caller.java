package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.UUID;

/** Who is making a request: a signed-in user (session) or a workspace API key. */
public sealed interface Caller {

    /** One of {@code user}, {@code api_key}; recorded in the audit log. */
    String actorType();

    UUID actorId();

    /** Email or key prefix at the time of the event. */
    String actorLabel();

    record User(UUID id, String email, String displayName) implements Caller {
        @Override public String actorType() { return "user"; }
        @Override public UUID actorId() { return id; }
        @Override public String actorLabel() { return email; }
    }

    /** {@code id} is the api_keys row id; the key is valid for {@code workspaceId} only, with {@code role}. */
    record Key(UUID id, String prefix, UUID workspaceId, Role role) implements Caller {
        @Override public String actorType() { return "api_key"; }
        @Override public UUID actorId() { return id; }
        @Override public String actorLabel() { return prefix; }
    }
}
