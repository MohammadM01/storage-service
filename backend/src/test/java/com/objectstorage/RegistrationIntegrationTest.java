package com.objectstorage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.DuplicateEmailException;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.quota.QuotaService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * Real PostgreSQL 17 integration tests verifying atomic registration orchestration,
 * Spring proxy transaction boundaries, SQL statement ordering, rollback after in-tx user INSERT,
 * concurrent duplicate-email serialization, and safe retry after failure.
 *
 * Intentionally NOT annotated with @Transactional so real commits and rollbacks are verified
 * via independent fresh JDBC connections.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class RegistrationIntegrationTest {

    private static final long TWO_GIB = 2_147_483_648L;
    private static final String DUMMY_HASH =
            "{argon2}$argon2id$v=19$m=19456,t=2,p=1$c3ludGhldGljc2FsdDE2Yg$c3ludGhldGljaGFzaDMyYnl0ZXNmb3JpdHRlc3RzaXQ";

    @Autowired
    private RegistrationCoordinator registrationCoordinator;

    @Autowired
    private AuthService authService;

    @MockitoSpyBean
    private QuotaService quotaService;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Test
    void shouldUseSpringTransactionProxyAndEnforceMandatoryPropagation() {
        assertTrue(AopUtils.isAopProxy(registrationCoordinator),
                "RegistrationCoordinator must be invoked through a Spring AOP proxy");

        // Standalone calls without an outer transaction must be rejected by MANDATORY propagation.
        String email = uniqueEmail("standalone");
        assertThrows(IllegalTransactionStateException.class,
                () -> authService.createUser(email, new EncodedPassword(DUMMY_HASH)));
        assertThrows(IllegalTransactionStateException.class,
                () -> quotaService.initializeDefaultQuota(UUID.randomUUID()));
    }

    @Test
    void shouldRegisterUserAndDefaultQuotaAtomicallyWithExpectedSqlOrder() throws Exception {
        String rawEmail = "  " + uniqueEmail("AtomicReg").toUpperCase(Locale.ROOT) + "  ";
        String expectedEmail = rawEmail.trim().toLowerCase(Locale.ROOT);
        RegistrationCommand command = new RegistrationCommand(rawEmail, new EncodedPassword(DUMMY_HASH));

        Logger sqlLogger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level previousLevel = sqlLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sqlLogger.addAppender(appender);
        sqlLogger.setLevel(Level.DEBUG);
        RegistrationResult result;
        try {
            result = registrationCoordinator.register(command);
        } finally {
            sqlLogger.detachAppender(appender);
            sqlLogger.setLevel(previousLevel);
            appender.stop();
        }

        List<String> statements = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        long selectCount = statements.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith("select ")).count();
        long insertCount = statements.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith("insert ")).count();
        long updateCount = statements.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith("update ")).count();

        System.out.println("[VERIFIED REGISTRATION SQL COUNT] selects=" + selectCount
                + ", inserts=" + insertCount + ", updates=" + updateCount);
        statements.forEach(s -> System.out.println("[VERIFIED REGISTRATION SQL] " + s));

        assertEquals(0L, selectCount, "Expected zero SELECT statements during registration");
        assertEquals(2L, insertCount, "Expected exactly two INSERT statements (users, storage_quotas)");
        assertEquals(0L, updateCount, "Expected zero UPDATE statements during registration");
        assertTrue(statements.get(0).toLowerCase(Locale.ROOT).contains("insert into users"));
        assertTrue(statements.get(1).toLowerCase(Locale.ROOT).contains("insert into storage_quotas"));

        assertNotNull(result.userId());
        assertEquals(expectedEmail, result.email());
        assertEquals("ACTIVE", result.accountStatus());
        assertEquals(TWO_GIB, result.maxQuotaBytes());
        assertNotNull(result.createdAt());

        assertSingleUserAndDefaultQuota(result.userId(), expectedEmail);
    }

    @Test
    void shouldRejectExactAndCaseVariantDuplicatesAndPreserveOriginalRecords() throws Exception {
        String email = uniqueEmail("dup");
        RegistrationResult original = registrationCoordinator.register(
                new RegistrationCommand(email, new EncodedPassword(DUMMY_HASH)));

        DuplicateEmailException exactDup = assertThrows(DuplicateEmailException.class,
                () -> registrationCoordinator.register(
                        new RegistrationCommand(email, new EncodedPassword(DUMMY_HASH))));
        assertDuplicateEmailCause(exactDup);

        DuplicateEmailException caseDup = assertThrows(DuplicateEmailException.class,
                () -> registrationCoordinator.register(
                        new RegistrationCommand("  " + email.toUpperCase(Locale.ROOT) + " ",
                                new EncodedPassword(DUMMY_HASH))));
        assertDuplicateEmailCause(caseDup);

        assertEquals(1, countUsersByEmail(email));
        assertSingleUserAndDefaultQuota(original.userId(), email);
    }

    @Test
    void shouldNotMaskUnrelatedIntegrityViolationAsDuplicateEmail() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        UUID unknownUserId = UUID.randomUUID();

        // Unknown user FK violation (23503) must surface as DataIntegrityViolationException, not DuplicateEmailException.
        DataIntegrityViolationException ex = assertThrows(DataIntegrityViolationException.class,
                () -> tx.executeWithoutResult(status -> quotaService.initializeDefaultQuota(unknownUserId)));
        PSQLException psqlEx = findPsqlException(ex);
        assertNotNull(psqlEx);
        assertEquals("23503", psqlEx.getSQLState());
        assertNotNull(psqlEx.getServerErrorMessage());
        assertEquals("fk_storage_quotas_user", psqlEx.getServerErrorMessage().getConstraint());
    }

    @Test
    void shouldRollbackUserInsertWhenQuotaInitializationFailsAndAllowSafeRetry() throws Exception {
        String email = uniqueEmail("rollback");
        AtomicReference<UUID> attemptedUserId = new AtomicReference<>();
        AtomicInteger inTxUserCount = new AtomicInteger(-1);
        AtomicBoolean failQuotaInit = new AtomicBoolean(true);

        // Stub the inner Mockito spy target directly so Spring's outer @Transactional(MANDATORY)
        // proxy does not intercept the Mockito stubbing call itself. Real calls from
        // RegistrationCoordinator still traverse the outer @Transactional proxy.
        QuotaService quotaSpyTarget = AopTestUtils.getTargetObject(quotaService);
        doAnswer(invocation -> {
            if (!failQuotaInit.get()) {
                return invocation.callRealMethod();
            }
            UUID userId = invocation.getArgument(0);
            attemptedUserId.set(userId);
            // Prove the flushed user INSERT has actually reached PostgreSQL in this open transaction
            // before triggering the controlled quota initialization failure.
            Object count = entityManager.createNativeQuery("SELECT COUNT(*) FROM users WHERE user_id = ?1")
                    .setParameter(1, userId)
                    .getSingleResult();
            inTxUserCount.set(((Number) count).intValue());
            throw new IllegalStateException("Simulated quota initialization failure");
        }).when(quotaSpyTarget).initializeDefaultQuota(any(UUID.class));

        assertThrows(IllegalStateException.class, () ->
                registrationCoordinator.register(new RegistrationCommand(email, new EncodedPassword(DUMMY_HASH))));

        assertNotNull(attemptedUserId.get());
        assertEquals(1, inTxUserCount.get(), "User INSERT must have reached DB inside open tx before failure");

        // Fresh JDBC connection confirms neither user nor quota survived rollback.
        assertEquals(0, countUsersByEmail(email));
        assertEquals(0, countQuotasByUserId(attemptedUserId.get()));

        // Allow real quota initialization and retry with a fresh command and transaction.
        failQuotaInit.set(false);
        RegistrationResult retried = registrationCoordinator.register(
                new RegistrationCommand(email, new EncodedPassword(DUMMY_HASH)));

        assertEquals(1, countUsersByEmail(email));
        assertSingleUserAndDefaultQuota(retried.userId(), email);
    }

    @RepeatedTest(3)
    void shouldSerializeConcurrentDuplicateRegistrationsWithoutOrphans() throws Exception {
        String email = uniqueEmail("concurrent");
        String emailVariant = email.toUpperCase(Locale.ROOT);

        CountDownLatch txAUserInserted = new CountDownLatch(1);
        CountDownLatch releaseTxA = new CountDownLatch(1);
        CountDownLatch txBStarted = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger duplicateRejections = new AtomicInteger();
        AtomicReference<UUID> winningUserId = new AtomicReference<>();
        AtomicReference<Throwable> unexpectedFailure = new AtomicReference<>();

        QuotaService quotaSpyTarget = AopTestUtils.getTargetObject(quotaService);
        doAnswer(invocation -> {
            if (Thread.currentThread().getName().contains("reg-worker-a")) {
                txAUserInserted.countDown();
                awaitLatch(releaseTxA, 10, "releaseTxA");
            }
            return invocation.callRealMethod();
        }).when(quotaSpyTarget).initializeDefaultQuota(any(UUID.class));

        ExecutorService pool = Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
            private int idx = 0;

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, idx++ == 0 ? "reg-worker-a" : "reg-worker-b");
            }
        });

        try {
            Future<?> futureA = pool.submit(() -> {
                try {
                    RegistrationResult res = registrationCoordinator.register(
                            new RegistrationCommand(email, new EncodedPassword(DUMMY_HASH)));
                    winningUserId.set(res.userId());
                    successes.incrementAndGet();
                } catch (Throwable ex) {
                    unexpectedFailure.set(ex);
                    txAUserInserted.countDown();
                }
            });

            assertTrue(txAUserInserted.await(10, TimeUnit.SECONDS), "Tx A did not flush user INSERT");

            Future<?> futureB = pool.submit(() -> {
                try {
                    txBStarted.countDown();
                    registrationCoordinator.register(
                            new RegistrationCommand(emailVariant, new EncodedPassword(DUMMY_HASH)));
                    successes.incrementAndGet();
                } catch (DuplicateEmailException ex) {
                    duplicateRejections.incrementAndGet();
                } catch (Throwable ex) {
                    unexpectedFailure.set(ex);
                }
            });

            assertTrue(txBStarted.await(10, TimeUnit.SECONDS), "Tx B did not start");

            // Confirm Tx B is demonstrably waiting on PostgreSQL unique-index lock held by Tx A.
            assertTrue(awaitBlockedInsertOnUsers(10_000),
                    "Expected Tx B to block on PostgreSQL unique-index lock for users");
            assertFalse(futureB.isDone(), "Tx B must not finish before Tx A commits");

            releaseTxA.countDown();
            futureA.get(10, TimeUnit.SECONDS);
            futureB.get(10, TimeUnit.SECONDS);
        } finally {
            releaseTxA.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertEquals(null, unexpectedFailure.get(), "Unexpected failure: " + unexpectedFailure.get());
        assertEquals(1, successes.get(), "Exactly one registration must succeed");
        assertEquals(1, duplicateRejections.get(), "Exactly one registration must fail with DuplicateEmailException");
        assertNotNull(winningUserId.get());

        // Independent JDBC verification: 1 user, 1 matching quota, 0 orphans.
        assertEquals(1, countUsersByEmail(email));
        assertSingleUserAndDefaultQuota(winningUserId.get(), email);
        assertEquals(0, countOrphanQuotas());
    }

    // --- Test Helpers ---

    private void assertSingleUserAndDefaultQuota(UUID userId, String normalizedEmail) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT u.user_id, u.email, u.account_status, " +
                             "q.max_quota_bytes, q.active_bytes, q.historical_bytes, " +
                             "q.recycle_bin_bytes, q.pending_cleanup_bytes, q.reserved_bytes " +
                             "FROM users u JOIN storage_quotas q ON q.user_id = u.user_id " +
                             "WHERE u.user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "Expected joined user + storage_quotas row");
                assertEquals(normalizedEmail, rs.getString("email"));
                assertEquals("ACTIVE", rs.getString("account_status"));
                assertEquals(TWO_GIB, rs.getLong("max_quota_bytes"));
                assertEquals(0L, rs.getLong("active_bytes"));
                assertEquals(0L, rs.getLong("historical_bytes"));
                assertEquals(0L, rs.getLong("recycle_bin_bytes"));
                assertEquals(0L, rs.getLong("pending_cleanup_bytes"));
                assertEquals(0L, rs.getLong("reserved_bytes"));
                assertFalse(rs.next(), "Expected exactly one joined row");
            }
        }
    }

    private int countUsersByEmail(String email) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users WHERE email = ?")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int countQuotasByUserId(UUID userId) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int countOrphanQuotas() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM storage_quotas q " +
                             "LEFT JOIN users u ON u.user_id = q.user_id " +
                             "WHERE u.user_id IS NULL")) {
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private boolean awaitBlockedInsertOnUsers(long timeoutMillis) throws SQLException, InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CountDownLatch pause = new CountDownLatch(1);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM pg_stat_activity " +
                             "WHERE datname = current_database() " +
                             "AND pid <> pg_backend_pid() " +
                             "AND wait_event_type = 'Lock' " +
                             "AND query ILIKE '%insert into users%'")) {
            while (System.nanoTime() < deadlineNanos) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        return true;
                    }
                }
                pause.await(20, TimeUnit.MILLISECONDS);
            }
        }
        return false;
    }

    private static void assertDuplicateEmailCause(DuplicateEmailException ex) {
        PSQLException psqlEx = findPsqlException(ex);
        assertNotNull(psqlEx, "Expected PSQLException cause");
        assertEquals("23505", psqlEx.getSQLState());
        assertNotNull(psqlEx.getServerErrorMessage());
        assertEquals("uq_users_email", psqlEx.getServerErrorMessage().getConstraint());
    }

    private static void awaitLatch(CountDownLatch latch, long seconds, String name) {
        try {
            if (!latch.await(seconds, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for latch: " + name);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for latch: " + name, ex);
        }
    }

    private static PSQLException findPsqlException(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof PSQLException psqlEx) {
                return psqlEx;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static String uniqueEmail(String prefix) {
        return prefix.toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }
}
