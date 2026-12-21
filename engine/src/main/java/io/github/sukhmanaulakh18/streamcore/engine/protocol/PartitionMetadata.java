package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** Leader of one partition; {@code leaderId} -1 means no leader. */
public record PartitionMetadata(int partition, int leaderId, int leaderEpoch) {}
