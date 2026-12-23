package com.objectstorage.identity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded, thread-safe, single-node, fixed-window in-memory rate limiter.
 *
 * Supports both simple consume-on-request limiting (registration) and atomic admission
 * permits with completion accounting (login), preventing concurrent check-then-act races
 * without holding any lock during expensive Argon2id hashing.
 *
 * Limitations: state lives in one JVM process (resets on restart and is not shared across
 * multiple backend replicas). Uses {@link Clock} for deterministic testing without sleeps.
 */
@Component
public class InMemoryRateLimiter {

    static final int DEFAULT_MAX_ENTRIES = 10_000;

    private final Clock clock;
    private final int maxEntries;
    private final ConcurrentHashMap<String, WindowState> windows = new ConcurrentHashMap<>();

    @Autowired
    public InMemoryRateLimiter(Clock clock) {
        this(clock, DEFAULT_MAX_ENTRIES);
    }

    InMemoryRateLimiter(Clock clock, int maxEntries) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    /**
     * Checks and immediately consumes one attempt against the given key's window.
     */
    public RateLimitDecision tryConsume(String key, int maxAttempts, Duration window) {
        validateKeyLimitWindow(key, maxAttempts, window);
        Instant now = clock.instant();
        evictExpiredIfNearCap(now);
        if (!windows.containsKey(key) && windows.size() >= maxEntries) {
            return new RateLimitDecision(false, Math.max(1L, window.toSeconds()));
        }

        final RateLimitDecision[] result = new RateLimitDecision[1];
        windows.compute(key, (k, existing) -> {
            WindowState base = activeOrEmpty(existing, now);
            if (base.failures() + base.inFlight() >= maxAttempts) {
                result[0] = new RateLimitDecision(false, retryAfterSeconds(now, base.expiresAt(), window));
                return existing;
            }
            Instant expiry = base.expiresAt() != null ? base.expiresAt() : now.plus(window);
            result[0] = new RateLimitDecision(true, 0L);
            return new WindowState(base.failures() + 1, base.inFlight(), expiry);
        });
        return result[0];
    }

    /**
     * Atomically reserves an in-flight slot if {@code failures + inFlight < maxAttempts}.
     * Caller MUST finalize the returned {@link Permit} via {@link #completeFailure},
     * {@link #completeSuccess}, or {@link #release} inside a {@code try/finally} block.
     */
    public Permit tryAcquire(String key, int maxAttempts, Duration window) {
        validateKeyLimitWindow(key, maxAttempts, window);
        Instant now = clock.instant();
        evictExpiredIfNearCap(now);
        if (!windows.containsKey(key) && windows.size() >= maxEntries) {
            return new Permit(key, window, null, false, Math.max(1L, window.toSeconds()));
        }

        final Permit[] permit = new Permit[1];
        windows.compute(key, (k, existing) -> {
            WindowState base = activeOrEmpty(existing, now);
            if (base.failures() + base.inFlight() >= maxAttempts) {
                permit[0] = new Permit(key, window, null, false, retryAfterSeconds(now, base.expiresAt(), window));
                return existing;
            }
            Instant generationExpiry = base.expiresAt() != null ? base.expiresAt() : now.plus(window);
            permit[0] = new Permit(key, window, generationExpiry, true, 0L);
            return new WindowState(base.failures(), base.inFlight() + 1, generationExpiry);
        });
        return permit[0];
    }

    /**
     * Records a failed attempt for an acquired permit, decrementing in-flight count and
     * incrementing failures inside the current window atomically.
     */
    public void completeFailure(Permit permit) {
        if (permit == null || !permit.allowed() || !permit.markCompleted()) {
            return;
        }
        Instant now = clock.instant();
        windows.compute(permit.key(), (k, existing) -> {
            if (existing == null || !now.isBefore(existing.expiresAt())) {
                return new WindowState(1, 0, now.plus(permit.window()));
            }
            int nextInFlight = Math.max(0, existing.inFlight() - 1);
            return new WindowState(existing.failures() + 1, nextInFlight, existing.expiresAt());
        });
    }

    /**
     * Records a successful authentication for an acquired permit, decrementing in-flight count.
     * Optionally clears prior failure history (used for account-scoped keys, not shared IP keys).
     */
    public void completeSuccess(Permit permit, boolean clearFailures) {
        if (permit == null || !permit.allowed() || !permit.markCompleted()) {
            return;
        }
        Instant now = clock.instant();
        windows.computeIfPresent(permit.key(), (k, existing) -> {
            if (!now.isBefore(existing.expiresAt())) {
                return null;
            }
            int nextInFlight = Math.max(0, existing.inFlight() - 1);
            int nextFailures = clearFailures ? 0 : existing.failures();
            if (nextFailures == 0 && nextInFlight == 0) {
                return null;
            }
            return new WindowState(nextFailures, nextInFlight, existing.expiresAt());
        });
    }

    /**
     * Releases an in-flight permit without recording a failure (used on unexpected errors or
     * when a secondary permit check rejects admission).
     */
    public void release(Permit permit) {
        completeSuccess(permit, false);
    }

    /**
     * Checks whether the key has already exhausted its window without consuming an attempt.
     */
    public RateLimitDecision check(String key, int maxAttempts) {
        Instant now = clock.instant();
        WindowState existing = windows.get(key);
        if (existing == null || !now.isBefore(existing.expiresAt())) {
            return new RateLimitDecision(true, 0L);
        }
        if (existing.failures() + existing.inFlight() >= maxAttempts) {
            long retryAfter = Math.max(1L, Duration.between(now, existing.expiresAt()).toSeconds() + 1L);
            return new RateLimitDecision(false, retryAfter);
        }
        return new RateLimitDecision(true, 0L);
    }

    /**
     * Clears tracked entries for the given key.
     */
    public void clear(String key) {
        windows.remove(key);
    }

    /**
     * Clears all tracked entries (intended for tests).
     */
    public void clearAll() {
        windows.clear();
    }

    int trackedKeyCount() {
        return windows.size();
    }

    private void evictExpiredIfNearCap(Instant now) {
        if (windows.size() < maxEntries) {
            return;
        }
        Iterator<Map.Entry<String, WindowState>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WindowState> entry = it.next();
            WindowState value = entry.getValue();
            if (!now.isBefore(value.expiresAt()) && value.inFlight() == 0) {
                windows.remove(entry.getKey(), value);
            }
        }
    }

    private static WindowState activeOrEmpty(WindowState existing, Instant now) {
        if (existing == null || !now.isBefore(existing.expiresAt())) {
            return new WindowState(0, 0, null);
        }
        return existing;
    }

    private static long retryAfterSeconds(Instant now, Instant expiresAt, Duration fallbackWindow) {
        if (expiresAt == null) {
            return Math.max(1L, fallbackWindow.toSeconds());
        }
        return Math.max(1L, Duration.between(now, expiresAt).toSeconds() + 1L);
    }

    private static void validateKeyLimitWindow(String key, int maxAttempts, Duration window) {
        Objects.requireNonNull(key, "key must not be null");
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        Objects.requireNonNull(window, "window must not be null");
        if (window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
    }

    private record WindowState(int failures, int inFlight, Instant expiresAt) {
    }

    public record RateLimitDecision(boolean allowed, long retryAfterSeconds) {
    }

    public static final class Permit {
        private final String key;
        private final Duration window;
        private final Instant generationExpiry;
        private final boolean allowed;
        private final long retryAfterSeconds;
        private final java.util.concurrent.atomic.AtomicBoolean completed =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        Permit(String key, Duration window, Instant generationExpiry, boolean allowed, long retryAfterSeconds) {
            this.key = key;
            this.window = window;
            this.generationExpiry = generationExpiry;
            this.allowed = allowed;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public String key() {
            return key;
        }

        Duration window() {
            return window;
        }

        Instant generationExpiry() {
            return generationExpiry;
        }

        public boolean allowed() {
            return allowed;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }

        boolean markCompleted() {
            return completed.compareAndSet(false, true);
        }
    }
}
