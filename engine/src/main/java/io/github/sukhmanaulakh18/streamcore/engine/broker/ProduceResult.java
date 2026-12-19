package io.github.sukhmanaulakh18.streamcore.engine.broker;

/** Where an acknowledged record landed: its partition and the offset within that partition. */
public record ProduceResult(int partition, long offset) {}
