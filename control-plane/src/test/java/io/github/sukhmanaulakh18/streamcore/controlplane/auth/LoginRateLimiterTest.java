package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LoginRateLimiterTest {

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static StreamcoreProperties props(int maxKeys) {
        return new StreamcoreProperties(null, null, null, null,
                new StreamcoreProperties.Auth(StreamcoreProperties.Auth.Registration.OPEN, true,
                        new StreamcoreProperties.Auth.Session(Duration.ofHours(12), Duration.ofDays(7)),
                        new StreamcoreProperties.Auth.RateLimit(5, Duration.ofMinutes(15), Duration.ofMinutes(15), maxKeys), null),
                null, null, null, null, null, null, null);
    }

    @Test
    void blocksAfterFiveFailuresWithExponentialBackoffCappedAtFifteenMinutes() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(clock, props(100));
        for (int i = 0; i < 4; i++) {
            limiter.recordFailure("a@x", "1.1.1.1");
            assertThat(limiter.blockedFor("a@x", "9.9.9.9")).isEmpty();
        }
        limiter.recordFailure("a@x", "1.1.1.1");
        assertThat(limiter.blockedFor("a@x", "9.9.9.9")).contains(Duration.ofSeconds(1));
        clock.now = clock.now.plusSeconds(1);
        assertThat(limiter.blockedFor("a@x", "9.9.9.9")).isEmpty();
        limiter.recordFailure("a@x", "1.1.1.1");
        assertThat(limiter.blockedFor("a@x", "9.9.9.9")).contains(Duration.ofSeconds(2));
        for (int i = 0; i < 30; i++) {
            limiter.recordFailure("a@x", "1.1.1.1");
        }
        assertThat(limiter.blockedFor("a@x", "9.9.9.9").orElseThrow()).isLessThanOrEqualTo(Duration.ofMinutes(15));
        // the address is blocked independently of the email
        assertThat(limiter.blockedFor("other@x", "1.1.1.1")).isPresent();
    }

    @Test
    void successClearsTheEmailAndOldFailuresLapse() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(clock, props(100));
        for (int i = 0; i < 5; i++) {
            limiter.recordFailure("a@x", "1.1.1.1");
        }
        limiter.clearEmail("a@x");
        assertThat(limiter.blockedFor("a@x", "2.2.2.2")).isEmpty();
        assertThat(limiter.blockedFor("b@x", "1.1.1.1")).isPresent();
        clock.now = clock.now.plus(Duration.ofMinutes(16));
        limiter.recordFailure("b@x", "1.1.1.1");
        assertThat(limiter.blockedFor("c@x", "1.1.1.1")).isEmpty();
    }

    @Test
    void memoryIsBounded() {
        LoginRateLimiter limiter = new LoginRateLimiter(new MutableClock(), props(50));
        for (int i = 0; i < 1000; i++) {
            limiter.recordFailure("user" + i + "@x", "10.0." + (i / 250) + "." + (i % 250));
        }
        assertThat(limiter.size()).isLessThanOrEqualTo(50);
    }

    @Test
    void reservingSlotsIsAtomicAndBoundedByTheFailureLimit() throws Exception {
        LoginRateLimiter limiter = new LoginRateLimiter(new MutableClock(), props(100));
        int n = 50;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        try {
            java.util.List<java.util.concurrent.Future<Boolean>> granted = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                granted.add(pool.submit(() -> {
                    go.await();
                    return limiter.reserve("a@x", "1.1.1.1").isEmpty();
                }));
            }
            go.countDown();
            int reserved = 0;
            for (java.util.concurrent.Future<Boolean> f : granted) {
                if (f.get()) {
                    reserved++;
                }
            }
            assertThat(reserved).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
        limiter.release("a@x", "1.1.1.1");
        assertThat(limiter.reserve("a@x", "1.1.1.1")).isEmpty();
    }
}
