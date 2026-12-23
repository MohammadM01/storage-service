package com.objectstorage.common.exception;

/**
 * Thrown when the distributed rate limiter backend (e.g., PostgreSQL) cannot execute a
 * security limit check. Fails closed with HTTP 503 Service Unavailable — never falls back
 * silently to independent local counters.
 */
public class RateLimitServiceUnavailableException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitServiceUnavailableException(long retryAfterSeconds, Throwable cause) {
        super("Rate limiting service is temporarily unavailable.", cause);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
