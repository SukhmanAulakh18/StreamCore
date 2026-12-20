package io.github.sukhmanaulakh18.streamcore.lab;

/** One row of the effects table: what the consumer did for one record. */
record Effect(long id, String key, long seq, String checksum, int partition, long offset, long producedAtMs,
        long processedAtMs) {}
