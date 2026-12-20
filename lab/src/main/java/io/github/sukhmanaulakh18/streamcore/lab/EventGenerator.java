package io.github.sukhmanaulakh18.streamcore.lab;

import io.github.sukhmanaulakh18.streamcore.labsample.OrderEvent;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Random;
import org.apache.kafka.common.utils.Utils;

/**
 * The synthetic workload. Deterministic for a seed: the same options give the same keys, sequence numbers, faults and
 * schedule. Every valid event carries the experiment id, its key, a per-key sequence number (0, 1, 2, ... without
 * gaps) and a checksum; invalid events use the key {@code bad-<n>} and are never counted in any key's sequence.
 */
final class EventGenerator implements Iterator<Planned> {

    /** Which faults to inject. All ratios are 0 for a clean workload. */
    record Faults(double duplicateRatio, double delayedRatio, long delayMs, double invalidRatio, double splitKeyRatio,
            long reorderDelayMs) {
        static final Faults NONE = new Faults(0, 0, 0, 0, 0, 0);
    }

    private final String experimentId;
    private final String keyPrefix;
    private final int keyCount;
    private final int partitions;
    private final Faults faults;
    private final Schedule schedule;
    private final Random rng;
    private final long[] nextSeq;
    private final int splitKeys;
    private long index;
    private Planned pendingDuplicate;

    EventGenerator(String experimentId, String keyPrefix, int keyCount, int partitions, long seed, Schedule schedule,
            Faults faults) {
        this.experimentId = experimentId;
        this.keyPrefix = keyPrefix;
        this.keyCount = keyCount;
        this.partitions = partitions;
        this.faults = faults;
        this.schedule = schedule;
        this.rng = new Random(seed);
        this.nextSeq = new long[keyCount];
        this.splitKeys = partitions < 2 ? 0 : (int) Math.round(keyCount * faults.splitKeyRatio());
    }

    String keyName(int keyIndex) {
        return keyPrefix + "k" + keyIndex;
    }

    /** Deterministic order content for (key, seq). */
    static OrderEvent event(String experimentId, String key, long seq) {
        int h = Math.floorMod(31 * key.hashCode() + Long.hashCode(seq), 1_000_003);
        return OrderEvent.create(experimentId, key, seq, "sku-" + (h % 50), 1 + (h % 5), 0L);
    }

    static String expectedChecksum(String experimentId, String key, long seq) {
        return event(experimentId, key, seq).checksum();
    }

    @Override
    public boolean hasNext() {
        return pendingDuplicate != null || index < schedule.total();
    }

    @Override
    public Planned next() {
        if (pendingDuplicate != null) {
            Planned d = pendingDuplicate;
            pendingDuplicate = null;
            return d;
        }
        if (index >= schedule.total()) {
            throw new NoSuchElementException();
        }
        long i = index++;
        long due = schedule.dueMs(i);
        // Fixed number of draws per event, whatever the faults, so a seed always yields the same stream.
        int keyIndex = rng.nextInt(keyCount);
        double uInvalid = rng.nextDouble();
        double uDelayed = rng.nextDouble();
        double uDuplicate = rng.nextDouble();
        if (uInvalid < faults.invalidRatio()) {
            return new Planned(due, 0, null, "bad-" + i, null, invalidPayload(i), false, false);
        }
        String key = keyName(keyIndex);
        long seq = nextSeq[keyIndex]++;
        OrderEvent e = event(experimentId, key, seq);
        Integer partition = null;
        long delay = 0;
        boolean outOfBand = false;
        if (keyIndex < splitKeys) {
            int home = Math.floorMod(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8)) & 0x7fffffff, partitions);
            boolean even = seq % 2 == 0;
            partition = even ? home : (home + 1) % partitions;
            if (even) {
                delay = faults.reorderDelayMs(); // the earlier sequence number is produced after the later one
            }
        }
        if (uDelayed < faults.delayedRatio()) {
            delay = faults.delayMs();
            outOfBand = true;
        }
        Planned p = new Planned(due, delay, partition, key, e, null, outOfBand, false);
        if (uDuplicate < faults.duplicateRatio()) {
            pendingDuplicate = new Planned(due, 0, partition, key, e, null, false, true);
        }
        return p;
    }

    private byte[] invalidPayload(long i) {
        String key = "bad-" + i;
        String s = switch ((int) (i % 4)) {
            case 0 -> "{\"experimentId\":\"" + experimentId + "\",\"key\":\"" + key + "\",\"seq\":"; // truncated
            case 1 -> "{\"experimentId\":\"" + experimentId + "\",\"key\":\"" + key + "\",\"seq\":1,\"sku\":\"x\","
                    + "\"producedAtMs\":0,\"checksum\":\"00000000\"}"; // qty missing
            case 2 -> "{\"experimentId\":\"" + experimentId + "\",\"key\":\"" + key + "\",\"seq\":\"one\",\"sku\":\"x\","
                    + "\"qty\":1,\"producedAtMs\":0,\"checksum\":\"00000000\"}"; // wrong type
            default -> "{\"experimentId\":\"" + experimentId + "\",\"key\":\"" + key + "\",\"seq\":1,\"sku\":\"x\","
                    + "\"qty\":1,\"producedAtMs\":0,\"checksum\":\"deadbeef\"}"; // checksum mismatch
        };
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
