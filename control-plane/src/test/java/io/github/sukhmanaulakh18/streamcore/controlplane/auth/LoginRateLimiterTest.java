package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.IntegrationTestBase;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

class LoginRateLimiterTest extends IntegrationTestBase {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private WorkspaceTx workspaceTx;

    /** One "instance": the autowired limiter's state is the same table. */
    private LoginRateLimiter limiter(Clock clock, int maxKeys) {
        return new LoginRateLimiter(clock, props(maxKeys), jdbc, workspaceTx);
    }

    private static final class MutableClock extends Clock {
        // Starts at the real time, so the application's scheduled prune leaves these rows alone.
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static StreamcoreProperties props(int maxKeys) {
        return new StreamcoreProperties(null, null, null, null,
                new StreamcoreProperties.Auth(StreamcoreProperties.Auth.Registration.OPEN, true,
                        new StreamcoreProperties.Auth.Session(Duration.ofHours(12), Duration.ofDays(7)),
                        new StreamcoreProperties.Auth.RateLimit(5, Duration.ofMinutes(15), Duration.ofMinutes(15), maxKeys), null, null),
                null, null, null, null, null, null, null);
    }

    @Test
    void blocksAfterFiveFailuresWithExponentialBackoffCappedAtFifteenMinutes() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock, 100);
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
        LoginRateLimiter limiter = limiter(clock, 100);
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
        LoginRateLimiter limiter = limiter(new MutableClock(), 50);
        for (int i = 0; i < 100; i++) {
            limiter.recordFailure("user" + i + "@x", "10.0.0." + i);
        }
        limiter.prune();
        assertThat(limiter.size()).isEqualTo(50);
    }

    @Test
    void reservingSlotsIsAtomicAndBoundedByTheFailureLimit() throws Exception {
        LoginRateLimiter limiter = limiter(new MutableClock(), 100);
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

    @Test
    void twoInstancesShareTheCountSoTheLimitTripsOnceNotPerInstance() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter a = limiter(clock, 100);
        LoginRateLimiter b = limiter(clock, 100);
        for (int i = 0; i < 5; i++) {
            (i % 2 == 0 ? a : b).recordFailure("a@x", "1.1.1.1");
        }
        assertThat(a.blockedFor("a@x", "9.9.9.9")).isPresent();
        assertThat(b.blockedFor("a@x", "9.9.9.9")).isPresent();
        assertThat(b.reserve("a@x", "9.9.9.9")).isPresent();
        a.recordBearerFailure("2.2.2.2");
        for (int i = 0; i < 4; i++) {
            b.recordBearerFailure("2.2.2.2");
        }
        assertThat(a.bearerBlockedFor("2.2.2.2")).isPresent();
        // a restarted instance sees the same state
        assertThat(limiter(clock, 100).blockedFor("a@x", "9.9.9.9")).isPresent();
    }

    @Test
    void parallelAttemptsOnTwoInstancesNeverGetMoreSlotsThanTheLimit() throws Exception {
        LoginRateLimiter a = limiter(new MutableClock(), 100);
        LoginRateLimiter b = limiter(new MutableClock(), 100);
        int n = 40;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n)) {
            java.util.List<java.util.concurrent.Future<Boolean>> granted = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                LoginRateLimiter limiter = i % 2 == 0 ? a : b;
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
        }
    }

    @Test
    void aSlotThatIsNeverReleasedLapses() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock, 100);
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.reserve("a@x", "1.1.1.1")).isEmpty();
        }
        assertThat(limiter.reserve("a@x", "1.1.1.1")).isPresent();
        clock.now = clock.now.plus(LoginRateLimiter.SLOT_TTL);
        assertThat(limiter.reserve("a@x", "1.1.1.1")).isEmpty();
    }

    @Test
    void pruningDropsOnlyRowsThatCanNoLongerRefuse() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock, 100);
        limiter.recordFailure("old@x", "1.1.1.1");
        clock.now = clock.now.plus(Duration.ofMinutes(10));
        limiter.recordFailure("new@x", "2.2.2.2");
        clock.now = clock.now.plus(Duration.ofMinutes(6));
        limiter.prune();
        assertThat(limiter.size()).isEqualTo(2);
    }

    @Test
    void keysAreStoredHashed() {
        limiter(new MutableClock(), 100).recordFailure("person@x", "1.1.1.1");
        assertThat(jdbc.sql("select string_agg(t::text, '') from login_attempts t").query(String.class).single())
                .doesNotContain("person@x", "1.1.1.1");
    }

}
