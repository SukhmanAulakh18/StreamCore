package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the minimum workspace role of a handler under {@code /api/v1/workspaces/{ws}}. Resolved and enforced in one
 * place, {@link WorkspaceAccessInterceptor}; it must equal {@code x-streamcore-min-role} in the OpenAPI contract.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface MinRole {
    Role value();
}
