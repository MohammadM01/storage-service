package com.objectstorage.quota;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.objectstorage.PostgresTestcontainerConfiguration;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Hibernate;
import org.hibernate.SessionFactory;
import org.hibernate.proxy.HibernateProxy;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying StorageQuotaEntity and StorageQuotaRepository
 * against Flyway V1-V5 migrations, including Hibernate locking SQL capture, transaction rollback
 * after flush, and deterministic two-transaction pessimistic row locking.
 *
 * Test user rows are inserted via JDBC so this test never accesses package-private internals
 * of the {@code identity} module.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class StorageQuotaRepositoryIntegrationTest {

    private static final long MIB = 1024L * 1024L;
    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$synthetic-quota-it-hash";

    @Autowired
    private StorageQuotaRepository quotaRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Test
    void shouldPersistNewDefaultQuotaWithoutSelectBeforeInsertAndVerifyViaJdbc() throws Exception {
        UUID userId = insertTestUser();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        StorageQuotaEntity quota = StorageQuotaEntity.initializeDefault(userId, now);
        assertTrue(quota.isNew());

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean prevEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        stats.clear();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                StorageQuotaEntity saved = quotaRepository.save(quota);
                entityManager.flush();
                assertFalse(saved.isNew());
            });

            // Assigned UUID with Persistable.isNew() == true triggers 1 INSERT and 0 SELECTs.
            assertEquals(1L, stats.getEntityInsertCount());
            assertEquals(0L, stats.getEntityLoadCount());
            assertEquals(1L, stats.getPrepareStatementCount());
        } finally {
            stats.setStatisticsEnabled(prevEnabled);
        }

        assertQuotaRow(userId, StorageQuotaEntity.DEFAULT_MAX_QUOTA_BYTES, 0L, 0L, 0L, 0L, 0L, now);
    }

    @Test
    void shouldRejectUnknownUserAndDuplicateQuotaWithExpectedConstraints() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        // Unknown user rejected by fk_storage_quotas_user (23503)
        DataIntegrityViolationException fkEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status ->
                        quotaRepository.save(StorageQuotaEntity.initializeDefault(UUID.randomUUID(), now))));
        PSQLException fkPsql = findPsqlException(fkEx);
        assertNotNull(fkPsql);
        assertEquals("23503", fkPsql.getSQLState());
        assertNotNull(fkPsql.getServerErrorMessage());
        assertEquals("fk_storage_quotas_user", fkPsql.getServerErrorMessage().getConstraint());

        // Duplicate quota for same user rejected by pk_storage_quotas (23505)
        UUID userId = insertTestUser();
        tx.executeWithoutResult(status ->
                quotaRepository.save(StorageQuotaEntity.initializeDefault(userId, now)));

        DataIntegrityViolationException pkEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status ->
                        quotaRepository.save(StorageQuotaEntity.initializeDefault(userId, now))));
        PSQLException pkPsql = findPsqlException(pkEx);
        assertNotNull(pkPsql);
        assertEquals("23505", pkPsql.getSQLState());
        assertNotNull(pkPsql.getServerErrorMessage());
        assertEquals("pk_storage_quotas", pkPsql.getServerErrorMessage().getConstraint());
    }

    @Test
    void shouldPersistAllBigIntBucketsViaDirtyCheckingAndHandleMissingLookup() throws Exception {
        UUID userId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant t1 = t0.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);
        Instant t3 = t2.plusSeconds(1);
        Instant t4 = t3.plusSeconds(1);
        Instant t5 = t4.plusSeconds(1);
        long maxBytes = 10_000_000_000L; // > 9.3 GiB proves BIGINT (exceeds Integer.MAX_VALUE)

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            assertTrue(quotaRepository.findById(userId).isEmpty());
            assertTrue(quotaRepository.findByIdForUpdate(userId).isEmpty());
            quotaRepository.save(StorageQuotaEntity.initialize(userId, maxBytes, t0));
        });

        // Exercise dirty checking across all 5 buckets in a fresh transaction
        tx.executeWithoutResult(status -> {
            StorageQuotaEntity q = quotaRepository.findByIdForUpdate(userId).orElseThrow();
            assertFalse(q.isNew());
            q.reserve(3_000_000_000L, t1);
            q.convertReservationToActive(2_500_000_000L, t2);
            q.moveActiveToHistorical(1_000_000_000L, t3);
            q.moveToRecycleBin(500_000_000L, 400_000_000L, t4);
            q.moveHistoricalToPendingCleanup(300_000_000L, t5);
        });

        assertQuotaRow(userId, maxBytes,
                1_000_000_000L, // active
                300_000_000L,   // historical
                900_000_000L,   // recycle bin
                300_000_000L,   // pending cleanup
                500_000_000L,   // reserved
                t5);

        // Verify fresh read matches all persisted fields
        tx.executeWithoutResult(status -> {
            StorageQuotaEntity loaded = quotaRepository.findById(userId).orElseThrow();
            assertEquals(3_000_000_000L, loaded.getTotalAccountedBytes());
            assertEquals(7_000_000_000L, loaded.getAvailableBytes());
            assertEquals(t5, loaded.getUpdatedAt());
        });
    }

    @Test
    void shouldRollbackFlushedChangesWithoutMutatingCommittedDatabaseState() throws Exception {
        UUID userId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant t1 = t0.plusSeconds(10);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status ->
                quotaRepository.save(StorageQuotaEntity.initialize(userId, 500L * MIB, t0)));

        // Flush sends SQL UPDATE to PostgreSQL inside the open transaction, but rollback discards it.
        assertThrows(IllegalStateException.class, () ->
                tx.executeWithoutResult(status -> {
                    StorageQuotaEntity q = quotaRepository.findByIdForUpdate(userId).orElseThrow();
                    q.reserve(250L * MIB, t1);
                    entityManager.flush();
                    assertEquals(250L * MIB, q.getReservedBytes());
                    throw new IllegalStateException("Controlled failure after flush");
                }));

        // Independent JDBC verification confirms original committed values are untouched.
        assertQuotaRow(userId, 500L * MIB, 0L, 0L, 0L, 0L, 0L, t0);
    }

    @Test
    void shouldEmitPostgreSqlRowLockingSqlForFindByIdForUpdate() throws Exception {
        UUID userId = insertTestUser();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status ->
                quotaRepository.save(StorageQuotaEntity.initialize(userId, 500L * MIB, now)));

        Logger sqlLogger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level previousLevel = sqlLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sqlLogger.addAppender(appender);
        sqlLogger.setLevel(Level.DEBUG);
        try {
            tx.executeWithoutResult(status -> {
                Optional<StorageQuotaEntity> locked = quotaRepository.findByIdForUpdate(userId);
                assertTrue(locked.isPresent());
            });
        } finally {
            sqlLogger.detachAppender(appender);
            sqlLogger.setLevel(previousLevel);
            appender.stop();
        }

        List<String> lockStatements = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(sql -> sql.toLowerCase().contains("storage_quotas")
                        && sql.toLowerCase().contains("for "))
                .toList();

        assertEquals(1, lockStatements.size(),
                "Expected exactly one locking SELECT on storage_quotas, got: " + lockStatements);
        String lockSql = lockStatements.get(0);
        System.out.println("[VERIFIED HIBERNATE LOCK SQL] " + lockSql);
        String normalized = lockSql.toLowerCase();
        assertTrue(normalized.contains("for no key update") || normalized.contains("for update"),
                "Expected PostgreSQL row lock clause in SQL: " + lockSql);
    }

    @RepeatedTest(3)
    void shouldSerializeConcurrentReservationsAndPreventOverAllocation() throws Exception {
        UUID userId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long maxBytes = 500L * MIB;
        long requestBytes = 350L * MIB;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status ->
                quotaRepository.save(StorageQuotaEntity.initialize(userId, maxBytes, t0)));

        CountDownLatch txALockHeld = new CountDownLatch(1);
        CountDownLatch releaseTxA = new CountDownLatch(1);
        CountDownLatch txBStarted = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger rejections = new AtomicInteger();
        AtomicReference<Throwable> txAFailure = new AtomicReference<>();
        AtomicReference<Throwable> txBFailure = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> futureA = pool.submit(() -> {
                try {
                    tx.executeWithoutResult(status -> {
                        StorageQuotaEntity quota = quotaRepository.findByIdForUpdate(userId).orElseThrow();
                        Instant lockedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                        if (lockedAt.isBefore(quota.getUpdatedAt())) {
                            lockedAt = quota.getUpdatedAt();
                        }
                        quota.reserve(requestBytes, lockedAt);
                        entityManager.flush();
                        successes.incrementAndGet();
                        txALockHeld.countDown();
                        awaitLatch(releaseTxA, 10, "releaseTxA");
                    });
                } catch (Throwable ex) {
                    txAFailure.set(ex);
                    txALockHeld.countDown();
                }
            });

            assertTrue(txALockHeld.await(10, TimeUnit.SECONDS), "Tx A failed to acquire row lock");

            Future<?> futureB = pool.submit(() -> {
                try {
                    tx.executeWithoutResult(status -> {
                        txBStarted.countDown();
                        StorageQuotaEntity quota = quotaRepository.findByIdForUpdate(userId).orElseThrow();
                        Instant lockedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                        if (lockedAt.isBefore(quota.getUpdatedAt())) {
                            lockedAt = quota.getUpdatedAt();
                        }
                        try {
                            quota.reserve(requestBytes, lockedAt);
                            successes.incrementAndGet();
                        } catch (IllegalStateException ex) {
                            // Expected: only 150 MiB remains after Tx A commits 350 MiB.
                            rejections.incrementAndGet();
                        }
                    });
                } catch (Throwable ex) {
                    txBFailure.set(ex);
                }
            });

            assertTrue(txBStarted.await(10, TimeUnit.SECONDS), "Tx B did not start");

            // Deterministically confirm Tx B is blocked waiting on PostgreSQL lock before releasing Tx A.
            assertTrue(awaitBlockedLockOnStorageQuotas(10_000),
                    "Expected Tx B to wait on PostgreSQL row lock held by Tx A");
            assertFalse(futureB.isDone(), "Tx B must not complete before Tx A commits");

            releaseTxA.countDown();
            futureA.get(10, TimeUnit.SECONDS);
            futureB.get(10, TimeUnit.SECONDS);
        } finally {
            releaseTxA.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertEquals(null, txAFailure.get(), "Unexpected failure in Tx A: " + txAFailure.get());
        assertEquals(null, txBFailure.get(), "Unexpected failure in Tx B: " + txBFailure.get());
        assertEquals(1, successes.get(), "Exactly one reservation must succeed");
        assertEquals(1, rejections.get(), "Exactly one reservation must be rejected");

        // Independent JDBC verification: 350 MiB reserved, 150 MiB available, zero lost updates.
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, " +
                             "pending_cleanup_bytes, reserved_bytes FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(maxBytes, rs.getLong("max_quota_bytes"));
                assertEquals(0L, rs.getLong("active_bytes"));
                assertEquals(0L, rs.getLong("historical_bytes"));
                assertEquals(0L, rs.getLong("recycle_bin_bytes"));
                assertEquals(0L, rs.getLong("pending_cleanup_bytes"));
                assertEquals(requestBytes, rs.getLong("reserved_bytes"));
                assertEquals(150L * MIB, rs.getLong("max_quota_bytes") - rs.getLong("reserved_bytes"));
            }
        }
    }

    @Test
    void shouldMaintainSymmetricEqualityAndHashCodeWithHibernateProxyWithoutInitializingIt() throws Exception {
        UUID userIdA = insertTestUser();
        UUID userIdB = insertTestUser();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        StorageQuotaEntity detachedA1 = tx.execute(status -> {
            StorageQuotaEntity q = StorageQuotaEntity.initializeDefault(userIdA, now);
            quotaRepository.save(q);
            return q;
        });
        tx.executeWithoutResult(status ->
                quotaRepository.save(StorageQuotaEntity.initializeDefault(userIdB, now)));

        StorageQuotaEntity detachedA2 = tx.execute(status -> quotaRepository.findById(userIdA).orElseThrow());
        StorageQuotaEntity detachedB = tx.execute(status -> quotaRepository.findById(userIdB).orElseThrow());

        tx.executeWithoutResult(status -> {
            StorageQuotaEntity proxyA = entityManager.getReference(StorageQuotaEntity.class, userIdA);
            assertInstanceOf(HibernateProxy.class, proxyA);
            assertFalse(Hibernate.isInitialized(proxyA));

            assertEquals(detachedA1, proxyA);
            assertFalse(Hibernate.isInitialized(proxyA), "detached.equals(proxy) must not initialize proxy");
            assertEquals(proxyA, detachedA1);
            assertFalse(Hibernate.isInitialized(proxyA), "proxy.equals(detached) must not initialize proxy");
            assertEquals(detachedA1.hashCode(), proxyA.hashCode());
            assertFalse(Hibernate.isInitialized(proxyA), "proxy.hashCode() must not initialize proxy");
            assertNotEquals(detachedB, proxyA);
            assertNotEquals(proxyA, detachedB);

            Set<StorageQuotaEntity> set = new HashSet<>();
            set.add(detachedA1);
            assertTrue(set.contains(proxyA));
            assertTrue(set.contains(detachedA2));
            assertFalse(set.contains(detachedB));
            assertFalse(Hibernate.isInitialized(proxyA));
        });
    }

    // --- Test Helpers ---

    private UUID insertTestUser() throws SQLException {
        UUID userId = UUID.randomUUID();
        String email = "quota-user-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO users (user_id, email, password_hash, account_status) VALUES (?, ?, ?, 'ACTIVE')")) {
            ps.setObject(1, userId);
            ps.setString(2, email);
            ps.setString(3, DUMMY_HASH);
            ps.executeUpdate();
        }
        return userId;
    }

    private void assertQuotaRow(UUID userId,
                                long maxQuota,
                                long active,
                                long historical,
                                long recycleBin,
                                long pendingCleanup,
                                long reserved,
                                Instant updatedAt) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, " +
                             "pending_cleanup_bytes, reserved_bytes, updated_at " +
                             "FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(maxQuota, rs.getLong("max_quota_bytes"));
                assertEquals(active, rs.getLong("active_bytes"));
                assertEquals(historical, rs.getLong("historical_bytes"));
                assertEquals(recycleBin, rs.getLong("recycle_bin_bytes"));
                assertEquals(pendingCleanup, rs.getLong("pending_cleanup_bytes"));
                assertEquals(reserved, rs.getLong("reserved_bytes"));
                assertEquals(updatedAt, rs.getTimestamp("updated_at").toInstant());
            }
        }
    }

    private boolean awaitBlockedLockOnStorageQuotas(long timeoutMillis) throws SQLException, InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CountDownLatch pauseLatch = new CountDownLatch(1);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM pg_stat_activity " +
                             "WHERE datname = current_database() " +
                             "AND pid <> pg_backend_pid() " +
                             "AND wait_event_type = 'Lock' " +
                             "AND query ILIKE '%storage_quotas%'")) {
            while (System.nanoTime() < deadlineNanos) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        return true;
                    }
                }
                pauseLatch.await(20, TimeUnit.MILLISECONDS);
            }
        }
        return false;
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
}
