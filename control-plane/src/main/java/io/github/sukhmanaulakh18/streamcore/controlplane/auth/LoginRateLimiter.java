package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Failed-login limiter per lowercased email and per client address. After {@code max-failures} failures (the count
 * lapses {@code window} after the last failure) every further failure doubles the wait, 2^(n-max) seconds up to
 * {@code max-backoff}; while waiting, logins get 429 without checking the password. A success clears the email's
 * counter. In memory and bounded: at most {@code max-keys} keys, the least recently used is evicted. Single-instance
 * only: with several control-plane instances each keeps its own counters.
 */
@Component
public class LoginRateLimiter {

    private record Entry(int failures, Instant lastFailure, Instant blockedUntil) {}

    private final Clock clock;
    private final StreamcoreProperties.Auth.RateLimit limits;
    private final Map<String, Entry> entries;

    public LoginRateLimiter(Clock clock, StreamcoreProperties properties) {
        this.clock = clock;
        this.limits = properties.auth().rateLimit();
        int maxKeys = limits.maxKeys();
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > maxKeys;
            }
        };
    }

    /** How long this email or address must wait, if it is blocked now. */
    public synchronized Optional<Duration> blockedFor(String email, String address) {
        Instant now = clock.instant();
        Duration wait = Duration.ZERO;
        for (String key : keys(email, address)) {
            Entry e = entries.get(key);
            if (e != null && e.blockedUntil() != null && e.blockedUntil().isAfter(now)) {
                Duration d = Duration.between(now, e.blockedUntil());
                if (d.compareTo(wait) > 0) {
                    wait = d;
                }
            }
        }
        return wait.isZero() ? Optional.empty() : Optional.of(wait);
    }

    public synchronized void recordFailure(String email, String address) {
        Instant now = clock.instant();
        for (String key : keys(email, address)) {
            Entry old = entries.get(key);
            boolean live = old != null && Duration.between(old.lastFailure(), now).compareTo(limits.window()) <= 0;
            int failures = live ? old.failures() + 1 : 1;
            Instant until = null;
            if (failures >= limits.maxFailures()) {
                int exponent = failures - limits.maxFailures();
                long seconds = exponent >= 20 ? limits.maxBackoff().toSeconds() : 1L << exponent;
                until = now.plusSeconds(Math.min(seconds, limits.maxBackoff().toSeconds()));
            }
            entries.put(key, new Entry(failures, now, until));
        }
    }

    public synchronized void clearEmail(String email) {
        entries.remove("email:" + email);
    }

    /** Forgets everything. For tests. */
    public synchronized void reset() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    private static String[] keys(String email, String address) {
        return new String[] {"email:" + email, "ip:" + address};
    }
}
