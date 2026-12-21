package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** Records from {@code firstOffset} up to the next boundary were written in {@code epoch}. */
public record EpochBoundary(int epoch, long firstOffset) {}
