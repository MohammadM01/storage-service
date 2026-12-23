package com.objectstorage.identity;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interchangeable rate limiter port supporting:
 * - Strict window consumption ({@link #tryConsume})
 * - Atomic token bucket refill for burst-tolerant endpoints ({@link #tryConsumeTokenBucket})
 * - Atomic admission permits with completion accounting ({@link #tryAcquire}) for login
 *
 * Implementations include {@link PostgresRateLimiter} (distributed default) and
 * {@link InMemoryRateLimiter} (isolated tests / explicit local mode), enabling a clean
 * future Redis adapter without touching controllers or services.
 */
public interface RateLimiter {

    RateLimitDecision tryConsume(String key, int maxAttempts, Duration window);

    default RateLimitDecision tryConsumeTokenBucket(String key, int capacity, Duration refillWindow) {
        return tryConsume(key, capacity, refillWindow);
    }

    Permit tryAcquire(String key, int maxAttempts, Duration window);

    void completeFailure(Permit permit);

    void completeSuccess(Permit permit, boolean clearFailures);

    void release(Permit permit);

    RateLimitDecision check(String key, int maxAttempts);

    void clear(String key);

    void clearAll();

    record RateLimitDecision(boolean allowed, long retryAfterSeconds) {
    }

    final class Permit {
        private final String key;
        private final Duration window;
        private final Instant generationExpiry;
        private final boolean allowed;
        private final long retryAfterSeconds;
        private final AtomicBoolean completed = new AtomicBoolean(false);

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
