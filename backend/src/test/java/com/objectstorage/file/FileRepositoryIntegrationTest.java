package com.objectstorage.file;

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
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying FileEntity, FileVersionEntity, owner-scoped
 * repositories, composite ownership FKs, partial unique indexes, deterministic listing order,
 * SQL observations, proxy-safe equality, rollback, and @Version optimistic locking conflicts.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class FileRepositoryIntegrationTest {

    private static final String DUMMY_HASH =
            "{argon2}$argon2id$v=19$m=19456,t=2,p=1$c3ludGhldGljc2FsdDE2Yg$c3ludGhldGljaGFzaDMyYnl0ZXNmb3JmaWxldGVzdHM";
    private static final String SHA_1 = "1".repeat(64);
    private static final String SHA_2 = "2".repeat(64);

    @Autowired
    private FileRepository fileRepository;

    @Autowired
    private FileVersionRepository fileVersionRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Test
    void shouldPersistFileAndVersionWithoutSelectBeforeInsertAndVerifySql() throws Exception {
        UUID ownerId = insertTestUser();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        FileEntity file = FileEntity.createPending(ownerId, "doc.pdf", now);
        String key = "obj/" + UUID.randomUUID();
        FileVersionEntity version = FileVersionEntity.createPending(
                file.getFileId(), ownerId, 1, key, 2048L, "application/pdf", null, now);

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean prevEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        stats.clear();

        List<String> capturedSql = captureSql(() ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    FileEntity savedFile = fileRepository.save(file);
                    FileVersionEntity savedVersion = fileVersionRepository.save(version);
                    entityManager.flush();
                    assertEquals(0L, savedFile.getLockVersion());
                    assertFalse(savedVersion.isNew());
                }));
        stats.setStatisticsEnabled(prevEnabled);

        // Both nullable @Version (FileEntity) and Persistable (FileVersionEntity) avoid SELECT-before-INSERT!
        assertEquals(2L, stats.getEntityInsertCount());
        assertEquals(0L, stats.getEntityLoadCount());
        assertEquals(2L, stats.getPrepareStatementCount());
        assertTrue(capturedSql.get(0).toLowerCase().contains("insert into files"));
        assertTrue(capturedSql.get(1).toLowerCase().contains("insert into file_versions"));
        capturedSql.forEach(s -> System.out.println("[VERIFIED FILE SQL] " + s));
    }

    @Test
    void shouldEnforceOwnerIsolationCompositeFkAndUniqueIndexes() throws Exception {
        UUID userA = insertTestUser();
        UUID userB = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        UUID fileAId = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(userA, "Report.pdf", t0);
            f.activate(t0);
            return fileRepository.save(f).getFileId();
        });

        // Owner-scoped lookup succeeds for A, empty for B
        tx.executeWithoutResult(status -> {
            assertTrue(fileRepository.findByFileIdAndOwnerUserId(fileAId, userA).isPresent());
            assertTrue(fileRepository.findByFileIdAndOwnerUserId(fileAId, userB).isEmpty());
            assertTrue(fileRepository.existsActiveByOwnerAndDisplayNameIgnoreCase(userA, "report.pdf"));
            assertFalse(fileRepository.existsActiveByOwnerAndDisplayNameIgnoreCase(userB, "report.pdf"));
        });

        // Same active filename for same owner (different case) -> 23505 uq_files_active_owner_lower_name
        DataIntegrityViolationException dupNameEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status -> {
                    FileEntity f = FileEntity.createPending(userA, "report.pdf", t0);
                    f.activate(t0);
                    fileRepository.saveAndFlush(f);
                }));
        assertPsqlConstraint(dupNameEx, "23505", "uq_files_active_owner_lower_name");

        // Same active filename for different owner succeeds
        tx.executeWithoutResult(status -> {
            FileEntity f = FileEntity.createPending(userB, "Report.pdf", t0);
            f.activate(t0);
            fileRepository.saveAndFlush(f);
        });

        // Soft-deleted file frees active filename for reuse
        tx.executeWithoutResult(status -> {
            FileEntity f = fileRepository.findByFileIdAndOwnerUserId(fileAId, userA).orElseThrow();
            f.softDelete(t0.plusSeconds(1), t0.plus(7, ChronoUnit.DAYS));
        });
        tx.executeWithoutResult(status -> {
            FileEntity replacement = FileEntity.createPending(userA, "Report.pdf", t0.plusSeconds(2));
            replacement.activate(t0.plusSeconds(2));
            fileRepository.saveAndFlush(replacement);
        });

        // Composite FK blocks User B inserting a version pointing at User A's file
        DataIntegrityViolationException crossOwnerEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status -> {
                    FileVersionEntity bad = FileVersionEntity.createPending(
                            fileAId, userB, 1, "obj/bad-" + UUID.randomUUID(), 10L, "text/plain", null, t0);
                    fileVersionRepository.saveAndFlush(bad);
                }));
        assertPsqlConstraint(crossOwnerEx, "23503", "fk_file_versions_file_owner");
    }

    @Test
    void shouldEnforceVersionHistoryOrderingSingleActiveAndUniqueObjectKey() throws Exception {
        UUID ownerId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String key1 = "obj/k1-" + UUID.randomUUID();
        String key2 = "obj/k2-" + UUID.randomUUID();

        UUID fileId = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "history.txt", t0);
            f.activate(t0);
            return fileRepository.save(f).getFileId();
        });

        tx.executeWithoutResult(status -> {
            FileVersionEntity v1 = FileVersionEntity.createPending(
                    fileId, ownerId, 1, key1, 100L, "text/plain", null, t0);
            v1.activate(SHA_1);
            fileVersionRepository.saveAndFlush(v1);

            v1.markSuperseded();
            fileVersionRepository.saveAndFlush(v1);

            FileVersionEntity v2 = FileVersionEntity.createPending(
                    fileId, ownerId, 2, key2, 200L, "text/plain", null, t0.plusSeconds(1));
            v2.activate(SHA_2);
            fileVersionRepository.saveAndFlush(v2);
        });

        tx.executeWithoutResult(status -> {
            FileVersionEntity active = fileVersionRepository
                    .findActiveByFileIdAndOwnerUserId(fileId, ownerId).orElseThrow();
            assertEquals(2, active.getVersionNumber());
            assertEquals(SHA_2, active.getSha256Hex());

            List<FileVersionEntity> history = fileVersionRepository
                    .findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerId);
            assertEquals(2, history.size());
            assertEquals(2, history.get(0).getVersionNumber());
            assertEquals(1, history.get(1).getVersionNumber());
            assertEquals(SHA_1, history.get(1).getSha256Hex(), "SUPERSEDED version retains checksum");
        });

        // Second ACTIVE version rejected by partial unique index
        DataIntegrityViolationException dupActiveEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status -> {
                    FileVersionEntity v3 = FileVersionEntity.createPending(
                            fileId, ownerId, 3, "obj/k3-" + UUID.randomUUID(), 50L, "text/plain", null, t0);
                    v3.activate(SHA_1);
                    fileVersionRepository.saveAndFlush(v3);
                }));
        assertPsqlConstraint(dupActiveEx, "23505", "uq_file_versions_one_active_per_file");

        // Duplicate object key rejected
        DataIntegrityViolationException dupKeyEx = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status -> {
                    FileVersionEntity dupKey = FileVersionEntity.createPending(
                            fileId, ownerId, 4, key1, 50L, "text/plain", null, t0);
                    fileVersionRepository.saveAndFlush(dupKey);
                }));
        assertPsqlConstraint(dupKeyEx, "23505", "uq_file_versions_object_key");
    }

    @Test
    void shouldListActiveAndTrashDeterministicallyWithEqualTimestampsAndNoCascadeDelete() throws Exception {
        UUID ownerId = insertTestUser();
        Instant sameTime = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        UUID id1 = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "first.txt", sameTime);
            f.activate(sameTime);
            return fileRepository.save(f).getFileId();
        });
        UUID id2 = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "second.txt", sameTime);
            f.activate(sameTime);
            return fileRepository.save(f).getFileId();
        });
        UUID trashId = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "trashed.txt", sameTime);
            f.activate(sameTime);
            f.softDelete(sameTime, sameTime.plus(7, ChronoUnit.DAYS));
            // Persist parent before child (scalar FKs mean Hibernate does not infer FK insert order).
            FileEntity saved = fileRepository.save(f);
            fileVersionRepository.save(FileVersionEntity.createPending(
                    saved.getFileId(), ownerId, 1, "obj/t-" + UUID.randomUUID(), 10L, "text/plain", null, sameTime));
            return saved.getFileId();
        });

        // Compare lowercase canonical UUID strings (unsigned hex order), matching PostgreSQL UUID ordering.
        // Java's UUID.compareTo() uses signed 64-bit longs where 0x80..0xff sort before 0x00..0x7f.
        List<UUID> expectedOrder = id1.toString().compareTo(id2.toString()) < 0 ? List.of(id1, id2) : List.of(id2, id1);
        tx.executeWithoutResult(status -> {
            Page<FileEntity> page = fileRepository.findActiveByOwner(ownerId, PageRequest.of(0, 10));
            assertEquals(2L, page.getTotalElements());
            assertEquals(expectedOrder, page.getContent().stream().map(FileEntity::getFileId).toList());

            Slice<FileEntity> trash = fileRepository.findTrashByOwner(ownerId, PageRequest.of(0, 10));
            assertEquals(List.of(trashId), trash.getContent().stream().map(FileEntity::getFileId).toList());
        });

        // No cascading delete: deleting parent file while version row exists fails with 23503 RESTRICT
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM files WHERE file_id = ?")) {
            ps.setObject(1, trashId);
            SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
            assertEquals("23503", ex.getSQLState());
        }
    }

    @RepeatedTest(3)
    void shouldRejectConflictingUpdateWithOptimisticLockingAndIncrementVersion() throws Exception {
        UUID ownerId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        UUID fileId = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "initial.txt", t0);
            f.activate(t0);
            return fileRepository.save(f).getFileId();
        });

        CountDownLatch bothReadV0 = new CountDownLatch(2);
        CountDownLatch txACommitted = new CountDownLatch(1);
        AtomicReference<Throwable> txAFailure = new AtomicReference<>();
        AtomicReference<Throwable> txBFailure = new AtomicReference<>();
        AtomicReference<List<String>> txAUpdateSql = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> fA = pool.submit(() -> {
                try {
                    List<String> sql = captureSql(() -> tx.executeWithoutResult(status -> {
                        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerId).orElseThrow();
                        assertEquals(0L, file.getLockVersion());
                        bothReadV0.countDown();
                        awaitLatch(bothReadV0, 10, "bothReadV0");
                        file.rename("winner-a.txt", t0.plusSeconds(1));
                    }));
                    txAUpdateSql.set(sql);
                } catch (Throwable ex) {
                    txAFailure.set(ex);
                } finally {
                    txACommitted.countDown();
                }
            });

            Future<?> fB = pool.submit(() -> {
                try {
                    tx.executeWithoutResult(status -> {
                        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerId).orElseThrow();
                        assertEquals(0L, file.getLockVersion());
                        bothReadV0.countDown();
                        awaitLatch(bothReadV0, 10, "bothReadV0");
                        awaitLatch(txACommitted, 10, "txACommitted");
                        file.rename("loser-b.txt", t0.plusSeconds(2));
                    });
                } catch (Throwable ex) {
                    txBFailure.set(ex);
                }
            });

            fA.get(10, TimeUnit.SECONDS);
            fB.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertEquals(null, txAFailure.get(), "Tx A must succeed: " + txAFailure.get());
        assertInstanceOf(ObjectOptimisticLockingFailureException.class, txBFailure.get(),
                "Tx B must fail with optimistic locking exception, got: " + txBFailure.get());

        // Capture & verify optimistic locking UPDATE clause (WHERE file_id=? AND lock_version=?)
        List<String> updates = txAUpdateSql.get().stream()
                .filter(s -> s.toLowerCase().startsWith("update files"))
                .toList();
        assertEquals(1, updates.size());
        assertTrue(updates.get(0).toLowerCase().contains("lock_version=?"));
        System.out.println("[VERIFIED OPTIMISTIC LOCK SQL] " + updates.get(0));

        // Fresh JDBC verification: Tx A's rename won and lock_version incremented 0 -> 1
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT display_name, lock_version FROM files WHERE file_id = ?")) {
            ps.setObject(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("winner-a.txt", rs.getString("display_name"));
                assertEquals(1L, rs.getLong("lock_version"));
            }
        }
    }

    @Test
    void shouldRollbackAndMaintainProxySafeEqualityWithoutInitializing() throws Exception {
        UUID ownerId = insertTestUser();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        FileEntity detached = tx.execute(status -> {
            FileEntity f = FileEntity.createPending(ownerId, "proxy.txt", t0);
            f.activate(t0);
            return fileRepository.save(f);
        });
        UUID fileId = detached.getFileId();

        // Rollback after flush leaves original display_name and lock_version intact
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            FileEntity f = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerId).orElseThrow();
            f.rename("should-rollback.txt", t0.plusSeconds(5));
            entityManager.flush();
            throw new IllegalStateException("Controlled rollback");
        }));
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT display_name, lock_version FROM files WHERE file_id = ?")) {
            ps.setObject(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("proxy.txt", rs.getString("display_name"));
                assertEquals(0L, rs.getLong("lock_version"));
            }
        }

        // Proxy-safe symmetric equality without initializing lazy proxy
        tx.executeWithoutResult(status -> {
            FileEntity proxy = entityManager.getReference(FileEntity.class, fileId);
            assertInstanceOf(HibernateProxy.class, proxy);
            assertFalse(Hibernate.isInitialized(proxy));
            assertEquals(detached, proxy);
            assertEquals(proxy, detached);
            assertEquals(detached.hashCode(), proxy.hashCode());
            assertFalse(Hibernate.isInitialized(proxy));
        });
    }

    // --- Helpers ---

    private UUID insertTestUser() throws SQLException {
        UUID userId = UUID.randomUUID();
        String email = "file-user-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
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

    private static void assertPsqlConstraint(Throwable ex, String expectedState, String expectedConstraint) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof PSQLException psqlEx) {
                assertEquals(expectedState, psqlEx.getSQLState());
                assertNotNull(psqlEx.getServerErrorMessage());
                assertEquals(expectedConstraint, psqlEx.getServerErrorMessage().getConstraint());
                return;
            }
            cur = cur.getCause();
        }
        throw new AssertionError("Expected PSQLException with " + expectedState + "/" + expectedConstraint, ex);
    }

    private static List<String> captureSql(Runnable action) {
        Logger sqlLogger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level prev = sqlLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sqlLogger.addAppender(appender);
        sqlLogger.setLevel(Level.DEBUG);
        try {
            action.run();
        } finally {
            sqlLogger.detachAppender(appender);
            sqlLogger.setLevel(prev);
            appender.stop();
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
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
}
