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
 * counter. A password check first reserves an attempt slot ({@link #reserve}): failures plus attempts still in flight
 * never exceed {@code max-failures} (one slot once past it), so parallel guesses cannot all run before the first failure
 * is recorded; the slot is given back with {@link #release}. In memory and bounded: at most {@code max-keys} keys, the least recently used is evicted. Single-instance
 * only: with several control-plane instances each keeps its own counters.
 */
@Component
public class LoginRateLimiter {

    private record Entry(int failures, Instant lastFailure, Instant blockedUntil, int inFlight) {}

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
        recordFailureKeys(keys(email, address));
    }

    private void recordFailureKeys(String[] keys) {
        Instant now = clock.instant();
        for (String key : keys) {
            Entry old = entries.get(key);
            boolean live = isLive(old, now);
            int failures = live ? old.failures() + 1 : 1;
            Instant until = null;
            if (failures >= limits.maxFailures()) {
                int exponent = failures - limits.maxFailures();
                long seconds = exponent >= 20 ? limits.maxBackoff().toSeconds() : 1L << exponent;
                until = now.plusSeconds(Math.min(seconds, limits.maxBackoff().toSeconds()));
            }
            entries.put(key, new Entry(failures, now, until, old == null ? 0 : old.inFlight()));
        }
    }

    /**
     * Atomically checks the email and address and, when neither is blocked or out of attempt slots, reserves one slot on
     * both. Returns how long to wait when refused (nothing is reserved), empty when reserved: call {@link #release}.
     */
    public synchronized Optional<Duration> reserve(String email, String address) {
        return reserveKeys(keys(email, address));
    }

    public synchronized void release(String email, String address) {
        releaseKeys(keys(email, address));
    }

    /** As {@link #reserve}, for registrations, counted per client address under their own key. */
    public synchronized Optional<Duration> reserveRegistration(String address) {
        return reserveKeys(registrationKeys(address));
    }

    public synchronized void releaseRegistration(String address) {
        releaseKeys(registrationKeys(address));
    }

    /** A registration that was refused or failed (closed, taken email, bad invite). */
    public synchronized void recordRegistrationFailure(String address) {
        recordFailureKeys(registrationKeys(address));
    }

    private Optional<Duration> reserveKeys(String[] keys) {
        Instant now = clock.instant();
        Duration wait = Duration.ZERO;
        for (String key : keys) {
            Entry e = entries.get(key);
            if (e == null) {
                continue;
            }
            Duration d = Duration.ZERO;
            if (e.blockedUntil() != null && e.blockedUntil().isAfter(now)) {
                d = Duration.between(now, e.blockedUntil());
            } else {
                int failures = isLive(e, now) ? e.failures() : 0;
                if (e.inFlight() >= Math.max(1, limits.maxFailures() - failures)) {
                    d = Duration.ofSeconds(1);
                }
            }
            if (d.compareTo(wait) > 0) {
                wait = d;
            }
        }
        if (!wait.isZero()) {
            return Optional.of(wait);
        }
        for (String key : keys) {
            Entry e = entries.get(key);
            entries.put(key, e == null ? new Entry(0, null, null, 1)
                    : new Entry(e.failures(), e.lastFailure(), e.blockedUntil(), e.inFlight() + 1));
        }
        return Optional.empty();
    }

    private void releaseKeys(String[] keys) {
        for (String key : keys) {
            Entry e = entries.get(key);
            if (e != null && e.inFlight() > 0) {
                entries.put(key, new Entry(e.failures(), e.lastFailure(), e.blockedUntil(), e.inFlight() - 1));
            }
        }
    }

    private boolean isLive(Entry e, Instant now) {
        return e != null && e.lastFailure() != null && Duration.between(e.lastFailure(), now).compareTo(limits.window()) <= 0;
    }

    public synchronized void clearEmail(String email) {
        Entry e = entries.get("email:" + email);
        if (e != null && e.inFlight() > 0) {
            entries.put("email:" + email, new Entry(0, null, null, e.inFlight()));
        } else {
            entries.remove("email:" + email);
        }
    }

    /** How long this address must wait before another bearer credential is looked at, after too many bad ones. */
    public synchronized Optional<Duration> bearerBlockedFor(String address) {
        Instant now = clock.instant();
        Entry e = entries.get("bearer-ip:" + address);
        return e != null && e.blockedUntil() != null && e.blockedUntil().isAfter(now)
                ? Optional.of(Duration.between(now, e.blockedUntil())) : Optional.empty();
    }

    /** A bearer credential that did not authenticate. */
    public synchronized void recordBearerFailure(String address) {
        recordFailureKeys(new String[] {"bearer-ip:" + address});
    }

    /** Forgets everything. For tests. */
    public synchronized void reset() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    private static String[] registrationKeys(String address) {
        return new String[] {"register-ip:" + address};
    }

    private static String[] keys(String email, String address) {
        return new String[] {"email:" + email, "ip:" + address};
    }
}
