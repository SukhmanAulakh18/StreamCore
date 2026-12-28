package io.github.sukhmanaulakh18.streamcore.controlplane.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class McpRateLimiterTest {

    @Test
    void sixtyOneRequestsInAMinuteAreOneTooManyAndTheNextMinuteIsFresh() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        McpRateLimiter limiter = new McpRateLimiter(clock, 60);
        UUID token = UUID.randomUUID();
        for (int i = 0; i < 60; i++) {
            assertThat(limiter.acquire(token)).isZero();
        }
        assertThat(limiter.acquire(token)).isEqualTo(60);
        now.set(now.get().plus(Duration.ofSeconds(45)));
        assertThat(limiter.acquire(token)).isEqualTo(15);
        assertThat(limiter.acquire(UUID.randomUUID())).isZero();
        now.set(now.get().plus(Duration.ofSeconds(15)));
        assertThat(limiter.acquire(token)).isZero();
    }
}
