package io.github.sukhmanaulakh18.streamcore.engine.broker;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;

/**
 * Chooses a partition for a record. Keyed records use CRC32C of the key bytes modulo the partition
 * count. CRC32C is fully specified, so the mapping is stable across JVMs and versions. It is
 * deliberately not Kafka's murmur2, so the same key may map to a different partition than in Kafka;
 * no compatibility is claimed. Null keys are spread round robin per Partitioner instance.
 */
public final class Partitioner {
    private final AtomicInteger counter = new AtomicInteger();

    public static int forKey(byte[] key, int partitionCount) {
        if (key == null) throw new IllegalArgumentException("key must not be null");
        if (partitionCount < 1) throw new IllegalArgumentException("partitionCount must be >= 1");
        CRC32C crc = new CRC32C();
        crc.update(key, 0, key.length);
        return (int) (crc.getValue() % partitionCount);
    }

    public int nextRoundRobin(int partitionCount) {
        if (partitionCount < 1) throw new IllegalArgumentException("partitionCount must be >= 1");
        return Math.floorMod(counter.getAndIncrement(), partitionCount);
    }
}
