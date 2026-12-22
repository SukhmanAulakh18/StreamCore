package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import java.util.UUID;

/** Who an audit event is attributed to. {@code type} is {@code user}, {@code api_key}, {@code access_token} or {@code system}. */
public record AuditActor(String type, UUID id, String label) {

    public static AuditActor of(Caller caller) {
        return new AuditActor(caller.actorType(), caller.actorId(), caller.actorLabel());
    }

    public static AuditActor system(String label) {
        return new AuditActor("system", null, label);
    }

    /** The caller of the current request, or the system when there is none (startup seeding). */
    public static AuditActor current() {
        return CallerAuthentication.current().map(AuditActor::of).orElseGet(() -> system("system"));
    }
}
