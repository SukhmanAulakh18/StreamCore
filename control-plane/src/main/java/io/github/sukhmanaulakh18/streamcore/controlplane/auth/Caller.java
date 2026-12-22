package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.UUID;

/** Who is making a request: a signed-in user (session), a personal access token or a workspace API key. */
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

    /**
     * A personal access token (ADR-0024). {@code role} is the effective role of this request: the lower of the token's
     * role and the user's current membership role. {@code id} is the access_tokens row id.
     */
    record Token(UUID id, String prefix, UUID userId, String email, UUID workspaceId, Role role) implements Caller {
        @Override public String actorType() { return "access_token"; }
        @Override public UUID actorId() { return id; }
        @Override public String actorLabel() { return prefix + " (" + email + ")"; }
    }

    /** {@code id} is the api_keys row id; the key is valid for {@code workspaceId} only, with {@code role}. */
    record Key(UUID id, String prefix, UUID workspaceId, Role role) implements Caller {
        @Override public String actorType() { return "api_key"; }
        @Override public UUID actorId() { return id; }
        @Override public String actorLabel() { return prefix; }
    }
}
