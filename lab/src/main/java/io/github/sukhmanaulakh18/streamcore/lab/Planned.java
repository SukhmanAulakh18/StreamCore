package io.github.sukhmanaulakh18.streamcore.lab;

import io.github.sukhmanaulakh18.streamcore.labsample.OrderEvent;

/**
 * One record the generator wants produced.
 *
 * @param dueMs        when the event happens, in milliseconds after the start of the phase
 * @param delayMs      how much later than {@code dueMs} the record is actually produced
 * @param partition    explicit partition, or null for the key's default partition
 * @param event        the order event, or null for an invalid record
 * @param raw          the bytes of an invalid record
 * @param outOfBandTs  the record timestamp is the event time ({@code dueMs}) instead of the produce time
 * @param duplicate    a re-produced copy of the previous record
 */
record Planned(long dueMs, long delayMs, Integer partition, String key, OrderEvent event, byte[] raw,
        boolean outOfBandTs, boolean duplicate) {
    boolean valid() {
        return event != null;
    }
}
