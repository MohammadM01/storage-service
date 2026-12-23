package com.objectstorage;

import com.objectstorage.common.exception.RateLimitServiceUnavailableException;
import com.objectstorage.identity.PostgresRateLimiter;
import com.objectstorage.identity.RateLimitProperties;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.maintenance.CloudMaintenanceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.rate-limit.store=postgres",
        "app.rate-limit.hmac-secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.rate-limit.cleanup-enabled=true",
        "app.rate-limit.unavailable-retry-after-seconds=5",
        "app.sessions.trusted-proxies=",
        "app.email-verification.required=true",
        "app.email-verification.enabled=false"
})
class PostgresRateLimiterIntegrationTest {

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired RateLimiter rateLimiter;
    @Autowired PostgresRateLimiter postgresRateLimiter;
    @Autowired CloudMaintenanceService maintenanceService;
    @Autowired ObjectMapper objectMapper;

    @BeforeEach
    void cleanTables() {
        rateLimiter.clearAll();
    }

    @Test
    void twoIndependentInstancesShareLimitsPersistAcrossRestartAndPreventConcurrentOverrun() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setStore("postgres");
        props.setHmacSecret("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        PostgresRateLimiter instanceA = new PostgresRateLimiter(jdbcTemplate, txManager, props, registry);
        PostgresRateLimiter instanceB = new PostgresRateLimiter(jdbcTemplate, txManager, props, registry);

        // 24 concurrent requests across two independent limiter instances competing for 5 window slots.
        String rawKey = "register:ip:203.0.113.77";
        int threads = 24;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                PostgresRateLimiter target = (i % 2 == 0) ? instanceA : instanceB;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    var d = target.tryConsume(rawKey, 5, Duration.ofMinutes(5));
                    if (d.allowed()) allowed.incrementAndGet();
                    else {
                        assertTrue(d.retryAfterSeconds() >= 1);
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(5, allowed.get(), "Exactly 5 requests must succeed across both JVM instances");
        assertEquals(19, rejected.get());

        // Simulating JVM restart: brand-new instance still observes exhausted state.
        PostgresRateLimiter restarted = new PostgresRateLimiter(jdbcTemplate, txManager, props, registry);
        assertFalse(restarted.tryConsume(rawKey, 5, Duration.ofMinutes(5)).allowed());

        // Privacy check: plaintext IP never exists in DB!
        String storedKeys = jdbcTemplate.queryForList("SELECT bucket_key FROM rate_limit_windows", String.class).toString();
        assertFalse(storedKeys.contains("203.0.113.77"));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rate_limit_windows WHERE failures = 5", Integer.class));

        // Metrics recorded with low-cardinality tags.
        assertEquals(5.0, registry.get("obstrix.rate_limit.decisions")
                .tags("algorithm", "window", "outcome", "allowed", "scope", "register:ip").counter().count());
        assertEquals(20.0, registry.get("obstrix.rate_limit.decisions")
                .tags("algorithm", "window", "outcome", "rejected", "scope", "register:ip").counter().count());
        assertNotNull(registry.get("obstrix.rate_limit.latency").tag("algorithm", "window").timer());
    }

    @Test
    void tokenBucketSupportsBurstRefillZeroNegativeBalancesAndIndependentInstances() throws Exception {
        String key = "mp:presign:user:" + UUID.randomUUID();
        // Capacity 3 refilling in 1.2s (2.5 tokens/sec) -> burst of 3 allowed, 4th rejected, then 1+ refills quickly.
        assertTrue(rateLimiter.tryConsumeTokenBucket(key, 3, Duration.ofMillis(1200)).allowed());
        assertTrue(rateLimiter.tryConsumeTokenBucket(key, 3, Duration.ofMillis(1200)).allowed());
        assertTrue(rateLimiter.tryConsumeTokenBucket(key, 3, Duration.ofMillis(1200)).allowed());
        var denied = rateLimiter.tryConsumeTokenBucket(key, 3, Duration.ofMillis(1200));
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterSeconds() >= 1);

        // Wait ~600ms (> 1 token refilled at 2.5/s).
        Thread.sleep(650);
        assertTrue(rateLimiter.tryConsumeTokenBucket(key, 3, Duration.ofMillis(1200)).allowed());

        // DB constraint guarantees tokens >= 0.
        Double minTokens = jdbcTemplate.queryForObject("SELECT MIN(tokens) FROM rate_limit_buckets", Double.class);
        assertNotNull(minTokens);
        assertTrue(minTokens >= 0.0);
    }

    @Test
    void loginPermitsIsolateFromRolledBackBusinessTransactionsAndCleanupRemovesExpiredRows() {
        String emailKey = "login:fail:email:victim-" + UUID.randomUUID() + "@example.test";
        TransactionTemplate outerTx = new TransactionTemplate(txManager);

        // Roll back an outer business transaction AFTER recording 2 failed login permits.
        assertThrows(RuntimeException.class, () -> outerTx.executeWithoutResult(status -> {
            var p1 = rateLimiter.tryAcquire(emailKey, 3, Duration.ofMinutes(15));
            assertTrue(p1.allowed());
            rateLimiter.completeFailure(p1);
            var p2 = rateLimiter.tryAcquire(emailKey, 3, Duration.ofMinutes(15));
            assertTrue(p2.allowed());
            rateLimiter.completeFailure(p2);
            throw new RuntimeException("Simulated business failure rollback");
        }));

        // Because PostgresRateLimiter uses REQUIRES_NEW, both failures survived rollback!
        var p3 = rateLimiter.tryAcquire(emailKey, 3, Duration.ofMinutes(15));
        assertTrue(p3.allowed());
        rateLimiter.completeFailure(p3);
        assertFalse(rateLimiter.tryAcquire(emailKey, 3, Duration.ofMinutes(15)).allowed());

        // Seed expired window & bucket; verify CloudMaintenanceService cleans them while preserving active rows.
        jdbcTemplate.update("""
                INSERT INTO rate_limit_windows (bucket_key, policy_scope, failures, in_flight, window_expires_at, updated_at)
                VALUES (?, 'register:ip', 10, 0, clock_timestamp() - interval '10 minutes', clock_timestamp() - interval '25 minutes')
                """, "a".repeat(64));
        jdbcTemplate.update("""
                INSERT INTO rate_limit_buckets (bucket_key, policy_scope, tokens, capacity, refill_per_second, last_refill_at, expires_at)
                VALUES (?, 'share:public:ip', 0, 30, 0.5, clock_timestamp() - interval '10 minutes', clock_timestamp() - interval '5 minutes')
                """, "b".repeat(64));

        var report = maintenanceService.runAll();
        assertTrue(report.expiredRateLimitRecordsDeleted() >= 2);
        // Active victim key still enforced!
        assertFalse(rateLimiter.check(emailKey, 3).allowed());
    }

    @Test
    void http429RetryAfterSpoofedProxyProtectionAndFailClosedOnDatabaseOutage() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
        String csrf = objectMapper.readTree(
                client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/csrf"))
                        .GET().build(), HttpResponse.BodyHandlers.ofString()).body()).get("token").asText();

        // Send 10 registrations with rotating spoofed X-Forwarded-For headers — trusted-proxies is empty,
        // so all 10 share socket IP 127.0.0.1 and request #11 MUST return HTTP 429 with Retry-After!
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/v1/auth/register"))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("X-XSRF-TOKEN", csrf)
                    .header("X-Forwarded-For", "198.51.100." + (i + 1))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"rl-" + i + "@example.test\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, r.statusCode());
        }
        HttpResponse<String> blocked = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/v1/auth/register"))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .header("X-Forwarded-For", "203.0.113.250")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"rl-11@example.test\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(429, blocked.statusCode());
        assertTrue(Long.parseLong(blocked.headers().firstValue("Retry-After").orElse("0")) >= 1);
        assertEquals("RATE_LIMIT_EXCEEDED", objectMapper.readTree(blocked.body()).get("errorCode").asText());

        // Simulated DB outage MUST fail closed with RateLimitServiceUnavailableException (mapped to 503).
        JdbcTemplate brokenJdbc = mock(JdbcTemplate.class);
        when(brokenJdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("DB down"));
        RateLimitProperties props = new RateLimitProperties();
        props.setHmacSecret("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        SimpleMeterRegistry errRegistry = new SimpleMeterRegistry();
        PostgresRateLimiter failingLimiter = new PostgresRateLimiter(brokenJdbc, txManager, props, errRegistry);
        assertThrows(RateLimitServiceUnavailableException.class,
                () -> failingLimiter.tryConsume("login:fail:ip:127.0.0.1", 5, Duration.ofMinutes(15)));
        assertEquals(1.0, errRegistry.get("obstrix.rate_limit.decisions")
                .tags("algorithm", "window", "outcome", "error", "scope", "login:fail:ip").counter().count());
    }

    @Test
    void localConcurrencyBenchmark() throws Exception {
        int threads = 8;
        int opsPerThread = 50; // 400 total atomic token-bucket checks against local Postgres Testcontainer
        List<Long> latenciesNanos = Collections.synchronizedList(new ArrayList<>(threads * opsPerThread));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long t0 = System.nanoTime();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < opsPerThread; i++) {
                        String key = "mp:presign:user:bench-" + (i % 10) + "-" + tid;
                        long s = System.nanoTime();
                        rateLimiter.tryConsumeTokenBucket(key, 500, Duration.ofMinutes(1));
                        latenciesNanos.add(System.nanoTime() - s);
                    }
                }));
            }
            for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        Collections.sort(latenciesNanos);
        double opsPerSec = (threads * opsPerThread) / (elapsedMs / 1000.0);
        double p50Ms = latenciesNanos.get(latenciesNanos.size() / 2) / 1_000_000.0;
        double p95Ms = latenciesNanos.get((int) (latenciesNanos.size() * 0.95)) / 1_000_000.0;
        System.out.printf("RL_BENCHMARK: total=%d threads=%d elapsedMs=%d throughput=%.1f ops/s p50=%.2fms p95=%.2fms%n",
                latenciesNanos.size(), threads, elapsedMs, opsPerSec, p50Ms, p95Ms);
        assertEquals(threads * opsPerThread, latenciesNanos.size());
    }
}
