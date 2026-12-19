package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** One fetched record. key may be null. Arrays are not copied. */
public record FetchedRecord(long offset, long timestamp, byte[] key, byte[] value) {}
