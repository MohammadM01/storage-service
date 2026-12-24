package com.objectstorage.identity;

import com.objectstorage.common.exception.RateLimitServiceUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * PostgreSQL-backed distributed {@link RateLimiter} safe across multiple JVMs:
 * - Strict atomic windows ({@code rate_limit_windows}) using PostgreSQL {@code clock_timestamp()}.
 * - Atomic token buckets ({@code rate_limit_buckets}) with continuous refill and zero negative balances.
 * - Zero heap writes on rejected requests ({@code ON CONFLICT ... WHERE ...}).
 * - Uses {@code PROPAGATION_REQUIRES_NEW} so limiter accounting stays isolated from rolled-back business transactions.
 * - Stores HMAC-SHA256 digests only (never plaintext emails, raw IPs, session IDs, or credentials).
 * - Fails closed with {@link RateLimitServiceUnavailableException} (HTTP 503) on database outage.
 * - Records low-cardinality Micrometer metrics without sensitive identifiers.
 */
@Component
@ConditionalOnProperty(name = "app.rate-limit.store", havingValue = "postgres", matchIfMissing = true)
public class PostgresRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(PostgresRateLimiter.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final RateLimitKeyHasher keyHasher;
    private final RateLimitProperties properties;
    private final MeterRegistry meterRegistry;

    @Autowired
    public PostgresRateLimiter(JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager,
                               RateLimitProperties properties,
                               ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(jdbcTemplate, txManager, properties, meterRegistryProvider.getIfAvailable());
    }

    public PostgresRateLimiter(JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager,
                               RateLimitProperties properties,
                               MeterRegistry meterRegistry) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.keyHasher = new RateLimitKeyHasher(properties.getHmacSecret());
        this.meterRegistry = meterRegistry;
        TransactionTemplate tt = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager must not be null"));
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.txTemplate = tt;
    }

    public record CleanupSummary(int deletedWindows, int deletedBuckets) {
    }

    /**
     * Executes atomic single-statement limiter SQL directly on auto-commit when no outer
     * Spring transaction is active (eliminating 2 extra BEGIN/COMMIT network round trips per
     * call on high-RTT cloud databases). Falls back to {@code REQUIRES_NEW} whenever an outer
     * transaction is active so limiter accounting survives business rollbacks.
     */
    private <T> T execAtomic(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return txTemplate.execute(status -> work.get());
        }
        return work.get();
    }

    private void execAtomicVoid(Runnable work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            txTemplate.executeWithoutResult(status -> work.run());
        } else {
            work.run();
        }
    }

    @Override
    public RateLimitDecision tryConsume(String key, int maxAttempts, Duration window) {
        validate(key, maxAttempts, window);
        String hashed = keyHasher.hashKey(key);
        String scope = RateLimitKeyHasher.boundedScope(key);
        long windowMs = Math.max(1L, window.toMillis());
        long start = System.nanoTime();
        try {
            RateLimitDecision decision = execAtomic(() -> {
                List<Integer> allowed = jdbcTemplate.query("""
                        INSERT INTO rate_limit_windows (
                            bucket_key, policy_scope, failures, in_flight, window_expires_at, updated_at
                        ) VALUES (?, ?, 1, 0, clock_timestamp() + (? * interval '1 millisecond'), clock_timestamp())
                        ON CONFLICT (bucket_key) DO UPDATE SET
                            failures = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 1
                                ELSE rate_limit_windows.failures + 1
                            END,
                            in_flight = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 0
                                ELSE rate_limit_windows.in_flight
                            END,
                            window_expires_at = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp()
                                    THEN clock_timestamp() + (? * interval '1 millisecond')
                                ELSE rate_limit_windows.window_expires_at
                            END,
                            updated_at = clock_timestamp()
                        WHERE rate_limit_windows.window_expires_at <= clock_timestamp()
                           OR (rate_limit_windows.failures + rate_limit_windows.in_flight) < ?
                        RETURNING failures
                        """,
                        (rs, i) -> rs.getInt(1),
                        hashed, scope, windowMs, windowMs, maxAttempts);

                if (!allowed.isEmpty()) {
                    return new RateLimitDecision(true, 0L);
                }
                long retryAfter = queryWindowRetryAfterSeconds(hashed, window);
                return new RateLimitDecision(false, retryAfter);
            });
            recordMetric("window", decision.allowed() ? "allowed" : "rejected", scope, start);
            return decision;
        } catch (DataAccessException ex) {
            recordMetric("window", "error", scope, start);
            log.warn("Distributed rate limiter unavailable (scope={}, reason={}).", scope, ex.getClass().getSimpleName());
            throw new RateLimitServiceUnavailableException(properties.getUnavailableRetryAfterSeconds(), ex);
        }
    }

    @Override
    public RateLimitDecision tryConsumeTokenBucket(String key, int capacity, Duration refillWindow) {
        validate(key, capacity, refillWindow);
        String hashed = keyHasher.hashKey(key);
        String scope = RateLimitKeyHasher.boundedScope(key);
        double refillPerSecond = capacity / Math.max(0.001, refillWindow.toMillis() / 1000.0);
        // Bucket row stays alive for 2x full refill period so cleanup never drops active throttling prematurely.
        long ttlMs = Math.max(10_000L, refillWindow.toMillis() * 2L);
        double initialAfterConsume = Math.max(0.0, capacity - 1.0);
        long start = System.nanoTime();
        try {
            RateLimitDecision decision = execAtomic(() -> {
                List<Double> remaining = jdbcTemplate.query("""
                        INSERT INTO rate_limit_buckets (
                            bucket_key, policy_scope, tokens, capacity, refill_per_second, last_refill_at, expires_at
                        ) VALUES (?, ?, ?, ?, ?, clock_timestamp(), clock_timestamp() + (? * interval '1 millisecond'))
                        ON CONFLICT (bucket_key) DO UPDATE SET
                            tokens = LEAST(?, rate_limit_buckets.tokens +
                                GREATEST(0.0, EXTRACT(EPOCH FROM (clock_timestamp() - rate_limit_buckets.last_refill_at))) * ?) - 1.0,
                            capacity = ?,
                            refill_per_second = ?,
                            last_refill_at = clock_timestamp(),
                            expires_at = clock_timestamp() + (? * interval '1 millisecond')
                        WHERE LEAST(?, rate_limit_buckets.tokens +
                                GREATEST(0.0, EXTRACT(EPOCH FROM (clock_timestamp() - rate_limit_buckets.last_refill_at))) * ?) >= 1.0
                        RETURNING tokens
                        """,
                        (rs, i) -> rs.getDouble(1),
                        hashed, scope, initialAfterConsume, capacity, refillPerSecond, ttlMs,
                        capacity, refillPerSecond,
                        capacity, refillPerSecond, ttlMs,
                        capacity, refillPerSecond);

                if (!remaining.isEmpty()) {
                    return new RateLimitDecision(true, 0L);
                }
                long retryAfter = queryBucketRetryAfterSeconds(hashed, capacity, refillPerSecond);
                return new RateLimitDecision(false, retryAfter);
            });
            recordMetric("bucket", decision.allowed() ? "allowed" : "rejected", scope, start);
            return decision;
        } catch (DataAccessException ex) {
            recordMetric("bucket", "error", scope, start);
            log.warn("Distributed token bucket unavailable (scope={}, reason={}).", scope, ex.getClass().getSimpleName());
            throw new RateLimitServiceUnavailableException(properties.getUnavailableRetryAfterSeconds(), ex);
        }
    }

    @Override
    public Permit tryAcquire(String key, int maxAttempts, Duration window) {
        validate(key, maxAttempts, window);
        String hashed = keyHasher.hashKey(key);
        String scope = RateLimitKeyHasher.boundedScope(key);
        long windowMs = Math.max(1L, window.toMillis());
        long start = System.nanoTime();
        try {
            Permit permit = execAtomic(() -> {
                List<java.sql.Timestamp> acquired = jdbcTemplate.query("""
                        INSERT INTO rate_limit_windows (
                            bucket_key, policy_scope, failures, in_flight, window_expires_at, updated_at
                        ) VALUES (?, ?, 0, 1, clock_timestamp() + (? * interval '1 millisecond'), clock_timestamp())
                        ON CONFLICT (bucket_key) DO UPDATE SET
                            failures = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 0
                                ELSE rate_limit_windows.failures
                            END,
                            in_flight = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 1
                                ELSE rate_limit_windows.in_flight + 1
                            END,
                            window_expires_at = CASE
                                WHEN rate_limit_windows.window_expires_at <= clock_timestamp()
                                    THEN clock_timestamp() + (? * interval '1 millisecond')
                                ELSE rate_limit_windows.window_expires_at
                            END,
                            updated_at = clock_timestamp()
                        WHERE rate_limit_windows.window_expires_at <= clock_timestamp()
                           OR (rate_limit_windows.failures + rate_limit_windows.in_flight) < ?
                        RETURNING window_expires_at
                        """,
                        (rs, i) -> rs.getTimestamp(1),
                        hashed, scope, windowMs, windowMs, maxAttempts);

                if (!acquired.isEmpty()) {
                    return new Permit(key, window, acquired.get(0).toInstant(), true, 0L);
                }
                long retryAfter = queryWindowRetryAfterSeconds(hashed, window);
                return new Permit(key, window, null, false, retryAfter);
            });
            recordMetric("window", permit.allowed() ? "allowed" : "rejected", scope, start);
            return permit;
        } catch (DataAccessException ex) {
            recordMetric("window", "error", scope, start);
            log.warn("Distributed rate limiter permit unavailable (scope={}, reason={}).", scope, ex.getClass().getSimpleName());
            throw new RateLimitServiceUnavailableException(properties.getUnavailableRetryAfterSeconds(), ex);
        }
    }

    @Override
    public void completeFailure(Permit permit) {
        if (permit == null || !permit.allowed() || !permit.markCompleted()) {
            return;
        }
        String hashed = keyHasher.hashKey(permit.key());
        String scope = RateLimitKeyHasher.boundedScope(permit.key());
        long windowMs = Math.max(1L, permit.window().toMillis());
        try {
            execAtomicVoid(() -> jdbcTemplate.update("""
                    INSERT INTO rate_limit_windows (
                        bucket_key, policy_scope, failures, in_flight, window_expires_at, updated_at
                    ) VALUES (?, ?, 1, 0, clock_timestamp() + (? * interval '1 millisecond'), clock_timestamp())
                    ON CONFLICT (bucket_key) DO UPDATE SET
                        failures = CASE
                            WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 1
                            ELSE rate_limit_windows.failures + 1
                        END,
                        in_flight = CASE
                            WHEN rate_limit_windows.window_expires_at <= clock_timestamp() THEN 0
                            ELSE GREATEST(0, rate_limit_windows.in_flight - 1)
                        END,
                        window_expires_at = CASE
                            WHEN rate_limit_windows.window_expires_at <= clock_timestamp()
                                THEN clock_timestamp() + (? * interval '1 millisecond')
                            ELSE rate_limit_windows.window_expires_at
                        END,
                        updated_at = clock_timestamp()
                    """, hashed, scope, windowMs, windowMs));
        } catch (DataAccessException ex) {
            log.warn("Failed to record rate limit failure outcome (scope={}, reason={}).",
                    scope, ex.getClass().getSimpleName());
        }
    }

    @Override
    public void completeSuccess(Permit permit, boolean clearFailures) {
        if (permit == null || !permit.allowed() || !permit.markCompleted()) {
            return;
        }
        String hashed = keyHasher.hashKey(permit.key());
        String scope = RateLimitKeyHasher.boundedScope(permit.key());
        try {
            execAtomicVoid(() -> {
                if (clearFailures) {
                    // Single atomic CTE: reset failures, decrement in_flight, and prune empty row in 1 round trip.
                    jdbcTemplate.update("""
                            WITH upd AS (
                                UPDATE rate_limit_windows
                                SET failures = 0,
                                    in_flight = GREATEST(0, in_flight - 1),
                                    updated_at = clock_timestamp()
                                WHERE bucket_key = ?
                                RETURNING bucket_key, failures, in_flight
                            )
                            DELETE FROM rate_limit_windows w
                            USING upd
                            WHERE w.bucket_key = upd.bucket_key
                              AND upd.failures = 0
                              AND upd.in_flight = 0
                            """, hashed);
                } else {
                    jdbcTemplate.update("""
                            UPDATE rate_limit_windows
                            SET in_flight = GREATEST(0, in_flight - 1),
                                updated_at = clock_timestamp()
                            WHERE bucket_key = ?
                            """, hashed);
                }
            });
        } catch (DataAccessException ex) {
            log.warn("Failed to finalize rate limit success outcome (scope={}, reason={}).",
                    scope, ex.getClass().getSimpleName());
        }
    }

    @Override
    public void release(Permit permit) {
        completeSuccess(permit, false);
    }

    @Override
    public RateLimitDecision check(String key, int maxAttempts) {
        Objects.requireNonNull(key, "key must not be null");
        String hashed = keyHasher.hashKey(key);
        String scope = RateLimitKeyHasher.boundedScope(key);
        try {
            return execAtomic(() -> {
                List<Long> retry = jdbcTemplate.query("""
                        SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (window_expires_at - clock_timestamp()))))::bigint
                        FROM rate_limit_windows
                        WHERE bucket_key = ?
                          AND window_expires_at > clock_timestamp()
                          AND (failures + in_flight) >= ?
                        """, (rs, i) -> rs.getLong(1), hashed, maxAttempts);
                return retry.isEmpty() ? new RateLimitDecision(true, 0L) : new RateLimitDecision(false, retry.get(0));
            });
        } catch (DataAccessException ex) {
            throw new RateLimitServiceUnavailableException(properties.getUnavailableRetryAfterSeconds(), ex);
        }
    }

    @Override
    public void clear(String key) {
        if (key == null) return;
        String hashed = keyHasher.hashKey(key);
        txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM rate_limit_windows WHERE bucket_key = ?", hashed);
            jdbcTemplate.update("DELETE FROM rate_limit_buckets WHERE bucket_key = ?", hashed);
        });
    }

    @Override
    public void clearAll() {
        txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM rate_limit_windows");
            jdbcTemplate.update("DELETE FROM rate_limit_buckets");
        });
    }

    @Scheduled(fixedDelayString = "${app.rate-limit.cleanup-interval-ms:900000}", initialDelay = 180_000)
    public void scheduledCleanupExpiredRecords() {
        if (!properties.isCleanupEnabled()) {
            return;
        }
        CleanupSummary summary = cleanupExpiredRecordsBatch();
        if (summary.deletedWindows() > 0 || summary.deletedBuckets() > 0) {
            log.info("Cleaned up {} expired rate limit window(s) and {} bucket(s).",
                    summary.deletedWindows(), summary.deletedBuckets());
        }
    }

    public CleanupSummary cleanupExpiredRecordsBatch() {
        int batch = properties.getCleanupBatchSize();
        return Objects.requireNonNullElse(txTemplate.execute(status -> {
            int windows = jdbcTemplate.update("""
                    DELETE FROM rate_limit_windows
                    WHERE bucket_key IN (
                        SELECT bucket_key FROM rate_limit_windows
                        WHERE window_expires_at <= clock_timestamp() AND in_flight = 0
                        ORDER BY window_expires_at ASC
                        LIMIT ?
                    )
                    """, batch);
            int buckets = jdbcTemplate.update("""
                    DELETE FROM rate_limit_buckets
                    WHERE bucket_key IN (
                        SELECT bucket_key FROM rate_limit_buckets
                        WHERE expires_at <= clock_timestamp()
                        ORDER BY expires_at ASC
                        LIMIT ?
                    )
                    """, batch);
            return new CleanupSummary(windows, buckets);
        }), new CleanupSummary(0, 0));
    }

    private long queryWindowRetryAfterSeconds(String hashed, Duration fallbackWindow) {
        List<Long> retry = jdbcTemplate.query("""
                SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (window_expires_at - clock_timestamp()))))::bigint
                FROM rate_limit_windows
                WHERE bucket_key = ?
                """, (rs, i) -> rs.getLong(1), hashed);
        return retry.isEmpty() ? Math.max(1L, fallbackWindow.toSeconds()) : Math.max(1L, retry.get(0));
    }

    private long queryBucketRetryAfterSeconds(String hashed, int capacity, double refillPerSecond) {
        List<Long> retry = jdbcTemplate.query("""
                SELECT GREATEST(1, CEIL((1.0 - LEAST(?, tokens +
                    GREATEST(0.0, EXTRACT(EPOCH FROM (clock_timestamp() - last_refill_at))) * ?)) / ?))::bigint
                FROM rate_limit_buckets
                WHERE bucket_key = ?
                """, (rs, i) -> rs.getLong(1), capacity, refillPerSecond, refillPerSecond, hashed);
        return retry.isEmpty() ? 1L : Math.max(1L, retry.get(0));
    }

    private void recordMetric(String algorithm, String outcome, String scope, long startNanos) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("obstrix.rate_limit.decisions",
                "algorithm", algorithm,
                "outcome", outcome,
                "scope", scope).increment();
        Timer.builder("obstrix.rate_limit.latency")
                .tag("algorithm", algorithm)
                .register(meterRegistry)
                .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    }

    private static void validate(String key, int maxAttempts, Duration window) {
        Objects.requireNonNull(key, "key must not be null");
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        Objects.requireNonNull(window, "window must not be null");
        if (window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
    }
}
