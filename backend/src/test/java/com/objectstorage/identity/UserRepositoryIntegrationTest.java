package com.objectstorage.identity;

import com.objectstorage.PostgresTestcontainerConfiguration;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Hibernate;
import org.hibernate.SessionFactory;
import org.hibernate.proxy.HibernateProxy;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying UserEntity and UserRepository
 * against Flyway V1-V5 migrations (zero H2, zero mocks).
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class UserRepositoryIntegrationTest {

    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$synthetic-it-hash";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Test
    void shouldPersistNewUserWithoutSelectBeforeInsertAndVerifyViaJdbc() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String rawEmail = "  NewUser-" + UUID.randomUUID().toString().substring(0, 8) + "@EXAMPLE.COM ";
        UserEntity user = UserEntity.createActive(rawEmail, DUMMY_HASH, now);
        UUID userId = user.getUserId();
        assertTrue(user.isNew());

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean prevEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        stats.clear();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                UserEntity saved = userRepository.save(user);
                entityManager.flush();
                // After persist(), Persistable.isNew() must be false
                assertFalse(saved.isNew());
            });

            // Proves Spring Data called persist() directly: exactly 1 INSERT, 0 SELECT/load before INSERT
            assertEquals(1L, stats.getEntityInsertCount());
            assertEquals(0L, stats.getEntityLoadCount());
            assertEquals(1L, stats.getPrepareStatementCount());
        } finally {
            stats.setStatisticsEnabled(prevEnabled);
        }

        // Verify raw persisted PostgreSQL values independently via JDBC (proving EnumType.STRING & timestamps)
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT email, password_hash, account_status, disabled_at, purge_after, created_at, updated_at " +
                             "FROM users WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(UserEntity.normalizeEmail(rawEmail), rs.getString("email"));
                assertEquals(DUMMY_HASH, rs.getString("password_hash"));
                assertEquals("ACTIVE", rs.getString("account_status"));
                assertNull(rs.getTimestamp("disabled_at"));
                assertNull(rs.getTimestamp("purge_after"));
                assertEquals(now, rs.getTimestamp("created_at").toInstant());
                assertEquals(now, rs.getTimestamp("updated_at").toInstant());
            }
        }
    }

    @Test
    void shouldLookupByIdNormalizedEmailAndHandleMissingUsers() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String email = "lookup-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        UserEntity user = UserEntity.createActive(email, DUMMY_HASH, now);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            userRepository.save(user);
            entityManager.flush();
            entityManager.clear();

            Optional<UserEntity> byId = userRepository.findById(user.getUserId());
            assertTrue(byId.isPresent());
            assertFalse(byId.get().isNew());
            assertEquals(email, byId.get().getEmail());
            assertEquals(AccountStatus.ACTIVE, byId.get().getAccountStatus());
            assertEquals(now, byId.get().getCreatedAt());

            Optional<UserEntity> byNormalized = userRepository.findByEmailNormalized("  " + email.toUpperCase() + " ");
            assertTrue(byNormalized.isPresent());
            assertEquals(user.getUserId(), byNormalized.get().getUserId());

            assertTrue(userRepository.existsByEmail(email));
            assertFalse(userRepository.existsByEmail("missing-" + UUID.randomUUID() + "@example.com"));
            assertTrue(userRepository.findById(UUID.randomUUID()).isEmpty());
            assertTrue(userRepository.findByEmailNormalized("nobody-" + UUID.randomUUID() + "@example.com").isEmpty());
        });
    }

    @Test
    void shouldRejectDuplicateEmailWithExpectedDatabaseConstraint() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String email = "dup-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status -> userRepository.save(UserEntity.createActive(email, DUMMY_HASH, now)));

        // Let JpaTransactionManager flush/commit so Spring translates ConstraintViolationException
        // into DataIntegrityViolationException (raw entityManager.flush() bypasses repository translation).
        DataIntegrityViolationException ex = assertThrows(DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status ->
                        userRepository.save(UserEntity.createActive(email.toUpperCase(), DUMMY_HASH, now))));

        PSQLException psqlEx = findPsqlException(ex);
        assertNotNull(psqlEx, "Expected underlying PSQLException");
        assertEquals("23505", psqlEx.getSQLState());
        assertNotNull(psqlEx.getServerErrorMessage());
        assertEquals("uq_users_email", psqlEx.getServerErrorMessage().getConstraint());
    }

    @Test
    void shouldPersistFullAccountLifecycleUpdatesAndVerifyStringEnumValues() throws Exception {
        Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant disabledAt = createdAt.plus(1, ChronoUnit.HOURS);
        Instant purgeAfter = disabledAt.plus(7, ChronoUnit.DAYS);
        Instant purgedAt = purgeAfter.plus(5, ChronoUnit.MINUTES);
        String email = "life-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        UUID userId = tx.execute(status -> {
            UserEntity u = UserEntity.createActive(email, DUMMY_HASH, createdAt);
            userRepository.save(u);
            return u.getUserId();
        });

        // ACTIVE -> DISABLED (dirty checking)
        tx.executeWithoutResult(status -> {
            UserEntity u = userRepository.findById(userId).orElseThrow();
            u.disableForDeletion(disabledAt, purgeAfter);
        });
        assertPersistedStatus(userId, "DISABLED", disabledAt, purgeAfter);

        // DISABLED -> PURGING -> PURGED (loaded fresh in separate tx each step)
        tx.executeWithoutResult(status -> {
            UserEntity u = userRepository.findById(userId).orElseThrow();
            u.beginPurge(purgeAfter);
        });
        assertPersistedStatus(userId, "PURGING", disabledAt, purgeAfter);

        tx.executeWithoutResult(status -> {
            UserEntity u = userRepository.findById(userId).orElseThrow();
            u.markPurged(purgedAt);
        });
        assertPersistedStatus(userId, "PURGED", disabledAt, purgeAfter);

        // Verify updated_at changed while created_at stayed immutable
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT created_at, updated_at FROM users WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(createdAt, rs.getTimestamp("created_at").toInstant());
                assertEquals(purgedAt, rs.getTimestamp("updated_at").toInstant());
            }
        }
    }

    @Test
    void shouldMaintainSymmetricEqualityAndHashCodeWithHibernateProxyWithoutInitializingIt() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String emailA = "proxy-a-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        String emailB = "proxy-b-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        UserEntity detachedA1 = tx.execute(status -> {
            UserEntity u = UserEntity.createActive(emailA, DUMMY_HASH, now);
            userRepository.save(u);
            return u;
        });
        UUID idA = detachedA1.getUserId();
        UUID idB = tx.execute(status -> {
            UserEntity u = UserEntity.createActive(emailB, DUMMY_HASH, now);
            userRepository.save(u);
            return u.getUserId();
        });

        // Distinct detached representation loaded in a fresh persistence context
        UserEntity detachedA2 = tx.execute(status -> userRepository.findById(idA).orElseThrow());
        UserEntity detachedB = tx.execute(status -> userRepository.findById(idB).orElseThrow());

        assertEquals(detachedA1, detachedA2);
        assertEquals(detachedA2, detachedA1);
        assertEquals(detachedA1.hashCode(), detachedA2.hashCode());
        assertNotEquals(detachedA1, detachedB);

        // Compare detached entity with an uninitialized Hibernate proxy in a fresh transaction
        tx.executeWithoutResult(status -> {
            UserEntity proxyA = entityManager.getReference(UserEntity.class, idA);
            assertInstanceOf(HibernateProxy.class, proxyA);
            assertFalse(Hibernate.isInitialized(proxyA), "Expected uninitialized proxy before equality check");

            // Equality must be symmetric in both directions and match hashCode
            assertEquals(detachedA1, proxyA);
            assertFalse(Hibernate.isInitialized(proxyA), "detached.equals(proxy) must not initialize proxy");
            assertEquals(proxyA, detachedA1);
            assertFalse(Hibernate.isInitialized(proxyA), "proxy.equals(detached) must not initialize proxy");
            assertEquals(detachedA1.hashCode(), proxyA.hashCode());
            assertFalse(Hibernate.isInitialized(proxyA), "proxy.hashCode() must not initialize proxy");
            assertNotEquals(detachedB, proxyA);
            assertNotEquals(proxyA, detachedB);

            // HashSet membership works across detached and proxy instances
            Set<UserEntity> set = new HashSet<>();
            set.add(detachedA1);
            assertTrue(set.contains(proxyA));
            assertTrue(set.contains(detachedA2));
            assertFalse(set.contains(detachedB));

            // Confirm Hibernate.getClassLazy() + extractId() did NOT initialize the lazy proxy
            assertFalse(Hibernate.isInitialized(proxyA), "Equality/hashCode must not initialize proxy");
        });
    }

    private void assertPersistedStatus(UUID userId,
                                       String expectedStatus,
                                       Instant expectedDisabledAt,
                                       Instant expectedPurgeAfter) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT account_status, disabled_at, purge_after FROM users WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(expectedStatus, rs.getString("account_status"));
                assertEquals(expectedDisabledAt, rs.getTimestamp("disabled_at").toInstant());
                assertEquals(expectedPurgeAfter, rs.getTimestamp("purge_after").toInstant());
            }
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
