package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A handler that personal access tokens may not call, because it could be used to mint access or to get around the
 * human confirmation of a production replay (ADR-0024). API keys and sessions are not affected.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface NoAccessToken {}
