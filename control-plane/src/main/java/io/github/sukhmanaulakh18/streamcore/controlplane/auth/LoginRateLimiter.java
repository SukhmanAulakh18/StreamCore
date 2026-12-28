package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.apikey.ApiKeys;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Failed-login limiter per email and per client address. After {@code max-failures} failures (the count lapses
 * {@code window} after the last failure) every further failure doubles the wait, 2^(n-max) seconds up to
 * {@code max-backoff}; while waiting, logins get 429 without checking the password. A success clears the email's
 * counter. A password check first reserves an attempt slot ({@link #reserve}): failures plus attempts still in flight
 * never exceed {@code max-failures} (one slot once past it), so parallel guesses cannot all run before the first failure
 * is recorded; the slot is given back with {@link #release}, or lapses after a minute if that instance died.
 *
 * <p>State is in PostgreSQL ({@code login_attempts}, keys stored as SHA-256), so all control-plane instances share the
 * counters and a restart keeps them. Each change first upserts the row, which locks it until the transaction ends.
 * {@link #prune} deletes dead rows and trims the table to {@code max-keys}, least recently used first.
 */
@Component
public class LoginRateLimiter {

    /** How long a reserved slot counts if it is never released; a password check takes far less. */
    static final Duration SLOT_TTL = Duration.ofMinutes(1);

    private static final String WHERE_KEY = " where kind = :kind and key_hash = :hash";

    private record Key(String kind, byte[] hash) {
        static Key of(String kind, String value) {
            return new Key(kind, ApiKeys.sha256(value.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private record Entry(int failures, Instant lastFailure, Instant blockedUntil, int inFlight) {}

    private final Clock clock;
    private final StreamcoreProperties.Auth.RateLimit limits;
    private final JdbcClient jdbc;
    private final WorkspaceTx tx;

    public LoginRateLimiter(Clock clock, StreamcoreProperties properties, JdbcClient jdbc, WorkspaceTx tx) {
        this.clock = clock;
        this.limits = properties.auth().rateLimit();
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** How long this email or address must wait, if it is blocked now. */
    public Optional<Duration> blockedFor(String email, String address) {
        Instant now = now();
        Duration wait = Duration.ZERO;
        for (Key key : keys(email, address)) {
            Duration d = blocked(key, now).orElse(Duration.ZERO);
            if (d.compareTo(wait) > 0) {
                wait = d;
            }
        }
        return wait.isZero() ? Optional.empty() : Optional.of(wait);
    }

    public void recordFailure(String email, String address) {
        recordFailureKeys(keys(email, address));
    }

    private void recordFailureKeys(Key... keys) {
        tx.inTransaction(() -> {
            Instant now = now();
            for (Key key : keys) {
                Entry old = lock(key, now);
                int failures = isLive(old, now) ? old.failures() + 1 : 1;
                Instant until = null;
                if (failures >= limits.maxFailures()) {
                    int exponent = failures - limits.maxFailures();
                    long seconds = exponent >= 20 ? limits.maxBackoff().toSeconds() : 1L << exponent;
                    until = now.plusSeconds(Math.min(seconds, limits.maxBackoff().toSeconds()));
                }
                jdbc.sql("update login_attempts set failures = :f, last_failure_at = :now, blocked_until = :until"
                                + WHERE_KEY)
                        .param("f", failures).param("now", Timestamp.from(now))
                        .param("until", until == null ? null : Timestamp.from(until))
                        .param("kind", key.kind()).param("hash", key.hash()).update();
            }
            return null;
        });
    }

    /**
     * Atomically checks the email and address and, when neither is blocked or out of attempt slots, reserves one slot on
     * both. Returns how long to wait when refused (nothing is reserved), empty when reserved: call {@link #release}.
     */
    public Optional<Duration> reserve(String email, String address) {
        return reserveKeys(keys(email, address));
    }

    public void release(String email, String address) {
        releaseKeys(keys(email, address));
    }

    /** Single sign-on starts per address in one window, as a multiple of the failures allowed. */
    static final int STARTS_PER_FAILURE = 6;

    /**
     * Counts a single sign-on start, which creates a session before anyone is authenticated: {@code max-failures} times
     * {@value #STARTS_PER_FAILURE} per address in a fixed window. Returns how long to wait when refused.
     */
    public Optional<Duration> countSsoStart(String address) {
        Key key = Key.of("sso-start-ip", address);
        return tx.inTransaction(() -> {
            Instant now = now();
            Entry old = lock(key, now);
            // last_failure_at holds the start of the window.
            boolean live = isLive(old, now);
            if (live && old.failures() >= limits.maxFailures() * STARTS_PER_FAILURE) {
                return Optional.of(Duration.between(now, old.lastFailure().plus(limits.window())));
            }
            jdbc.sql("update login_attempts set failures = :f, last_failure_at = :since" + WHERE_KEY)
                    .param("f", live ? old.failures() + 1 : 1).param("since", Timestamp.from(live ? old.lastFailure() : now))
                    .param("kind", key.kind()).param("hash", key.hash()).update();
            return Optional.empty();
        });
    }

    /** For failed single sign-on callbacks: the same per-address counter as failed password logins. */
    public Optional<Duration> addressBlockedFor(String address) {
        return blocked(Key.of("ip", address), now());
    }

    public void recordAddressFailure(String address) {
        recordFailureKeys(Key.of("ip", address));
    }

    /** As {@link #reserve}, for registrations, counted per client address under their own key. */
    public Optional<Duration> reserveRegistration(String address) {
        return reserveKeys(Key.of("register-ip", address));
    }

    public void releaseRegistration(String address) {
        releaseKeys(Key.of("register-ip", address));
    }

    /** A registration that was refused or failed (closed, taken email, bad invite). */
    public void recordRegistrationFailure(String address) {
        recordFailureKeys(Key.of("register-ip", address));
    }

    // Callers pass the keys in a fixed order (email, then ip), so two transactions cannot deadlock on the row locks.
    private Optional<Duration> reserveKeys(Key... keys) {
        return tx.inTransaction(() -> {
            Instant now = now();
            Entry[] entries = new Entry[keys.length];
            Duration wait = Duration.ZERO;
            for (int i = 0; i < keys.length; i++) {
                Entry e = entries[i] = lock(keys[i], now);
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
            for (int i = 0; i < keys.length; i++) {
                jdbc.sql("update login_attempts set in_flight = :n, reserved_at = :now" + WHERE_KEY)
                        .param("n", entries[i].inFlight() + 1).param("now", Timestamp.from(now))
                        .param("kind", keys[i].kind()).param("hash", keys[i].hash()).update();
            }
            return Optional.empty();
        });
    }

    private void releaseKeys(Key... keys) {
        for (Key key : keys) {
            jdbc.sql("update login_attempts set in_flight = in_flight - 1" + WHERE_KEY + " and in_flight > 0")
                    .param("kind", key.kind()).param("hash", key.hash()).update();
        }
    }

    public void clearEmail(String email) {
        Key key = Key.of("email", email);
        jdbc.sql("update login_attempts set failures = 0, last_failure_at = null, blocked_until = null" + WHERE_KEY)
                .param("kind", key.kind()).param("hash", key.hash()).update();
    }

    /** How long this address must wait before another bearer credential is looked at, after too many bad ones. */
    public Optional<Duration> bearerBlockedFor(String address) {
        return blocked(Key.of("bearer-ip", address), now());
    }

    /** A bearer credential that did not authenticate. */
    public void recordBearerFailure(String address) {
        recordFailureKeys(Key.of("bearer-ip", address));
    }

    /**
     * Deletes rows that can no longer refuse anything (untouched for longer than the window, the longest backoff and the
     * slot lifetime), then trims to {@code max-keys}. Rows another transaction holds are skipped.
     */
    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void prune() {
        Duration keep = limits.window().compareTo(limits.maxBackoff()) > 0 ? limits.window() : limits.maxBackoff();
        if (keep.compareTo(SLOT_TTL) < 0) {
            keep = SLOT_TTL;
        }
        jdbc.sql("delete from login_attempts where (kind, key_hash) in (select kind, key_hash from login_attempts"
                        + " where updated_at < :cutoff for update skip locked)")
                .param("cutoff", Timestamp.from(now().minus(keep))).update();
        jdbc.sql("delete from login_attempts where (kind, key_hash) in (select kind, key_hash from login_attempts"
                        + " order by updated_at desc offset :max for update skip locked)")
                .param("max", limits.maxKeys()).update();
    }

    /** Forgets everything. For tests. */
    public void reset() {
        jdbc.sql("delete from login_attempts").update();
    }

    int size() {
        return jdbc.sql("select count(*) from login_attempts").query(Integer.class).single();
    }

    /** Creates the row if needed and locks it until the transaction ends; returns its current state. */
    private Entry lock(Key key, Instant now) {
        return jdbc.sql("insert into login_attempts (kind, key_hash, updated_at) values (:kind, :hash, :now)"
                        + " on conflict (kind, key_hash) do update set updated_at = excluded.updated_at"
                        + " returning failures, last_failure_at, blocked_until, in_flight, reserved_at")
                .param("kind", key.kind()).param("hash", key.hash()).param("now", Timestamp.from(now))
                .query((rs, i) -> {
                    Instant reserved = instant(rs, "reserved_at");
                    boolean held = reserved != null && reserved.plus(SLOT_TTL).isAfter(now);
                    return new Entry(rs.getInt("failures"), instant(rs, "last_failure_at"),
                            instant(rs, "blocked_until"), held ? rs.getInt("in_flight") : 0);
                })
                .single();
    }

    private Optional<Duration> blocked(Key key, Instant now) {
        return jdbc.sql("select blocked_until from login_attempts" + WHERE_KEY + " and blocked_until > :now")
                .param("kind", key.kind()).param("hash", key.hash()).param("now", Timestamp.from(now))
                .query((rs, i) -> Duration.between(now, instant(rs, "blocked_until")))
                .optional();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    // The column keeps microseconds.
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private boolean isLive(Entry e, Instant now) {
        return e.lastFailure() != null && Duration.between(e.lastFailure(), now).compareTo(limits.window()) <= 0;
    }

    private static Key[] keys(String email, String address) {
        return new Key[] {Key.of("email", email), Key.of("ip", address)};
    }
}
