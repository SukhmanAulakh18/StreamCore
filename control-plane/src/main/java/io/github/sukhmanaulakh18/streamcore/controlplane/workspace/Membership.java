package io.github.sukhmanaulakh18.streamcore.controlplane.workspace;

/** A workspace and the caller's role in it ({@code role} is the lower-case API value). */
public record Membership(Workspace workspace, String role) {}
