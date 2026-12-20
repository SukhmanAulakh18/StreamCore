package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.Map;

/** Serialises to the {@code InvariantResult} schema; {@code invariant} is the wire id. */
public record InvariantResult(String invariant, boolean passed, Map<String, Object> evidence) {}
