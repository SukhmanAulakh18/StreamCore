package io.github.sukhmanaulakh18.streamcore.controlplane.replay;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TokenBucketTest {

    @Test
    void waitsForTheNextTokenAndNeverBurstsBeyondItsCapacity() {
        AtomicLong now = new AtomicLong();
        TokenBucket bucket = new TokenBucket(100, 5, now::get); // 100 per second, 1 token every 10 ms

        assertThat(bucket.tryAcquire()).isZero(); // starts with one token
        long wait = bucket.tryAcquire();
        assertThat(wait).isBetween(9_000_000L, 10_000_001L);

        now.addAndGet(10_000_000); // 10 ms later one token is back
        assertThat(bucket.tryAcquire()).isZero();
        assertThat(bucket.tryAcquire()).isPositive();

        now.addAndGet(60_000_000_000L); // a minute of idleness saves at most the capacity
        int immediate = 0;
        while (bucket.tryAcquire() == 0 && immediate < 100) {
            immediate++;
        }
        assertThat(immediate).isEqualTo(5);
    }

    @Test
    void sustainedRateMatchesTheLimit() {
        AtomicLong now = new AtomicLong();
        TokenBucket bucket = new TokenBucket(500, 50, now::get);
        int sent = 0;
        while (now.get() < 10_000_000_000L) { // simulate 10 seconds
            long wait = bucket.tryAcquire();
            if (wait == 0) {
                sent++;
            } else {
                now.addAndGet(wait);
            }
        }
        assertThat(sent).isBetween(4990, 5002);
    }
}
