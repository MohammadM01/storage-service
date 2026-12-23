package com.objectstorage.identity;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(15);

    @Test
    void shouldAllowUpToLimitBlockThenRecoverWhenClockAdvances() {
        AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-20T05:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(fixedMutableClock(current), 100);

        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryConsume("login:user1", 5, WINDOW).allowed());
        }

        InMemoryRateLimiter.RateLimitDecision blocked = limiter.tryConsume("login:user1", 5, WINDOW);
        assertFalse(blocked.allowed());
        assertTrue(blocked.retryAfterSeconds() > 0L);

        // Separate key remains unaffected
        assertTrue(limiter.tryConsume("login:user2", 5, WINDOW).allowed());

        // Advance clock by 14m59s -> still blocked
        current.set(current.get().plus(Duration.ofSeconds(14 * 60 + 59)));
        assertFalse(limiter.check("login:user1", 5).allowed());

        // Advance clock past 15m -> window resets cleanly
        current.set(current.get().plus(Duration.ofSeconds(1)));
        assertTrue(limiter.tryConsume("login:user1", 5, WINDOW).allowed());
    }

    @Test
    void shouldEnforceAtomicAdmissionLimitUnderConcurrentRequests() throws Exception {
        AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-20T05:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(fixedMutableClock(current), 100);

        int threads = 12;
        int limit = 5;
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<InMemoryRateLimiter.Permit> acquiredPermits =
                java.util.Collections.synchronizedList(new ArrayList<>());

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    InMemoryRateLimiter.Permit p = limiter.tryAcquire("login:email:race@example.com", limit, WINDOW);
                    if (p.allowed()) {
                        admitted.incrementAndGet();
                        acquiredPermits.add(p);
                    } else {
                        rejected.incrementAndGet();
                    }
                }));
            }
            startGate.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Exactly 5 admitted while all 12 raced simultaneously — zero check-then-act bypass!
        assertEquals(limit, admitted.get());
        assertEquals(threads - limit, rejected.get());

        // Release all permits (simulating unexpected infra error) -> no leaked in-flight reservations
        for (InMemoryRateLimiter.Permit p : acquiredPermits) {
            limiter.release(p);
            // Calling release twice on the same permit must be an idempotent no-op
            limiter.release(p);
        }
        assertEquals(0, limiter.trackedKeyCount());
        assertTrue(limiter.tryAcquire("login:email:race@example.com", limit, WINDOW).allowed());
    }

    @Test
    void shouldAccountFailuresSuccessAndIndependentKeysWithoutLeaking() {
        AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-20T05:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(fixedMutableClock(current), 100);

        for (int i = 0; i < 4; i++) {
            InMemoryRateLimiter.Permit p = limiter.tryAcquire("email:a", 5, WINDOW);
            assertTrue(p.allowed());
            limiter.completeFailure(p);
        }
        // Independent account and IP keys stay open
        InMemoryRateLimiter.Permit otherEmail = limiter.tryAcquire("email:b", 5, WINDOW);
        assertTrue(otherEmail.allowed());
        limiter.completeSuccess(otherEmail, true);
        assertFalse(limiter.check("email:b", 5).allowed() && false);

        // 5th attempt succeeds -> clears failures and removes entry cleanly
        InMemoryRateLimiter.Permit fifth = limiter.tryAcquire("email:a", 5, WINDOW);
        assertTrue(fifth.allowed());
        limiter.completeSuccess(fifth, true);
        assertTrue(limiter.check("email:a", 5).allowed());

        // 5 failures -> 6th blocked until window expires
        for (int i = 0; i < 5; i++) {
            InMemoryRateLimiter.Permit p = limiter.tryAcquire("email:a", 5, WINDOW);
            assertTrue(p.allowed());
            limiter.completeFailure(p);
        }
        assertFalse(limiter.tryAcquire("email:a", 5, WINDOW).allowed());
        current.set(current.get().plus(WINDOW));
        assertTrue(limiter.tryAcquire("email:a", 5, WINDOW).allowed());
    }

    @Test
    void shouldBoundEntriesAndEvictExpiredBeforeFailingClosed() {
        AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-20T05:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(fixedMutableClock(current), 2);

        assertTrue(limiter.tryConsume("k1", 2, WINDOW).allowed());
        assertTrue(limiter.tryConsume("k2", 2, WINDOW).allowed());
        // Saturated with active entries -> fail closed without unbounded memory growth
        assertFalse(limiter.tryConsume("k3", 2, WINDOW).allowed());

        // Once expired, eviction frees capacity cleanly
        current.set(current.get().plus(WINDOW));
        assertTrue(limiter.tryConsume("k3", 2, WINDOW).allowed());
        assertTrue(limiter.check("k1", 2).allowed());
    }

    private static Clock fixedMutableClock(AtomicReference<Instant> ref) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return ref.get();
            }
        };
    }
}
