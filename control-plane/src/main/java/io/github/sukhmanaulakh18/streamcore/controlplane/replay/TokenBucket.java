package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import java.util.function.LongSupplier;

/**
 * A token bucket for the replay rate limit: {@code perSecond} tokens a second, at most {@code capacity} saved up, so a
 * stall is not followed by a long burst. Single-threaded.
 */
final class TokenBucket {

    private final double perNano;
    private final double capacity;
    private final LongSupplier nanos;
    private double tokens;
    private long last;

    TokenBucket(double perSecond, double capacity, LongSupplier nanos) {
        this.perNano = perSecond / 1e9;
        this.capacity = Math.max(1, capacity);
        this.nanos = nanos;
        this.tokens = 1;
        this.last = nanos.getAsLong();
    }

    /** Takes a token and returns 0, or returns how many nanoseconds to wait before one is available. */
    long tryAcquire() {
        long now = nanos.getAsLong();
        tokens = Math.min(capacity, tokens + (now - last) * perNano);
        last = now;
        if (tokens >= 1) {
            tokens -= 1;
            return 0;
        }
        return (long) Math.ceil((1 - tokens) / perNano);
    }
}
