package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** One record to append. key may be null. Arrays are not copied. */
public record ProduceRecord(long timestamp, byte[] key, byte[] value) {}
