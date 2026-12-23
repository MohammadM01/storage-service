package com.objectstorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Integration tests exercising the real Spring Session {@link JdbcIndexedSessionRepository}
 * against PostgreSQL 17 (no mocks, no H2, no Thread.sleep).
 *
 * Scheduled cleanup is disabled solely in this test context via
 * {@code spring.session.jdbc.cleanup-cron=-} (verified in spring-session-jdbc 4.2.0)
 * so manual cleanUpExpiredSessions() calls have zero timing race with a background scheduler.
 * Production application.yml remains unchanged.
 *
 * Cleans up created sessions explicitly in @AfterEach because JdbcIndexedSessionRepository
 * commits writes via its own TransactionTemplate rather than relying on test rollback.
 * Never logs raw session identifiers or attribute values.
 */
@SpringBootTest(properties = "spring.session.jdbc.cleanup-cron=-")
@Import(PostgresTestcontainerConfiguration.class)
class SpringSessionRepositoryIntegrationTest {

    private static final Duration EXPECTED_IDLE_TIMEOUT = Duration.ofHours(24);

    @Autowired
    private SessionRepository<? extends Session> sessionRepository;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Environment environment;

    private final List<String> createdSessionIds = new ArrayList<>();

    @AfterEach
    void cleanUpSessions() {
        for (String id : createdSessionIds) {
            sessionRepository.deleteById(id);
        }
        createdSessionIds.clear();
    }

    @Test
    void shouldConfigureJdbcBackedRepositoryWith24HourIdleTimeoutAndSchedulerDisabled() {
        assertNotNull(jdbcRepository());
        assertEquals("-", environment.getProperty("spring.session.jdbc.cleanup-cron"));

        Session created = sessionRepository.createSession();
        createdSessionIds.add(created.getId());
        assertEquals(EXPECTED_IDLE_TIMEOUT, created.getMaxInactiveInterval());
    }

    @Test
    void shouldPersistRetrieveUpdateRemoveAttributesAndDeleteSession() throws Exception {
        jdbcRepository(); // verify actual backing implementation is JDBC
        verifyCrudLifecycle(sessionRepository);
    }

    @Test
    void shouldReturnNullForUnknownSessionId() {
        jdbcRepository();
        assertNull(sessionRepository.findById(UUID.randomUUID().toString()));
    }

    @Test
    void shouldRejectExpiredSessionAndCleanupOnlyExpiredRows() throws Exception {
        verifyExpirationAndCleanup(sessionRepository, jdbcRepository());
    }

    // Wildcard capture binds SessionRepository<? extends Session> to S with zero unchecked casts.
    private <S extends Session> void verifyCrudLifecycle(SessionRepository<S> repo) throws SQLException {
        // Create and save session with a serializable attribute
        S session = repo.createSession();
        String sessionId = session.getId();
        createdSessionIds.add(sessionId);
        session.setAttribute("theme", "dark");
        repo.save(session);

        // Verify physical persistence via independent JDBC query
        assertEquals(1, countSessionRowsBySessionId(sessionId));
        assertEquals(1, countAttributeRowsBySessionId(sessionId, "theme"));

        // Retrieve via repository and verify attribute
        S loaded = repo.findById(sessionId);
        assertNotNull(loaded);
        assertEquals("dark", loaded.getAttribute("theme"));

        // Update existing attribute (exercises PostgreSQL ON CONFLICT DO UPDATE)
        loaded.setAttribute("theme", "light");
        repo.save(loaded);
        S updated = repo.findById(sessionId);
        assertNotNull(updated);
        assertEquals("light", updated.getAttribute("theme"));
        assertEquals(1, countAttributeRowsBySessionId(sessionId, "theme"));

        // Remove attribute and verify both repository and database state
        updated.removeAttribute("theme");
        repo.save(updated);
        S afterRemove = repo.findById(sessionId);
        assertNotNull(afterRemove);
        assertNull(afterRemove.getAttribute("theme"));
        assertEquals(0, countAttributeRowsBySessionId(sessionId, "theme"));

        // Delete session and verify gone from both repository and database
        repo.deleteById(sessionId);
        assertNull(repo.findById(sessionId));
        assertEquals(0, countSessionRowsBySessionId(sessionId));
    }

    private <S extends Session> void verifyExpirationAndCleanup(SessionRepository<S> repo,
                                                                JdbcIndexedSessionRepository jdbcRepo)
            throws SQLException {
        // Expired session A: verified via findById (returns null)
        S expiredForLookup = repo.createSession();
        String expiredLookupId = expiredForLookup.getId();
        createdSessionIds.add(expiredLookupId);
        expiredForLookup.setAttribute("state", "stale-lookup");
        expiredForLookup.setMaxInactiveInterval(EXPECTED_IDLE_TIMEOUT);
        expiredForLookup.setLastAccessedTime(Instant.now().minus(Duration.ofHours(25)));
        repo.save(expiredForLookup);

        // Expired session B: never passed to findById, so cleanup job must delete it physically
        S expiredForCleanup = repo.createSession();
        String expiredCleanupId = expiredForCleanup.getId();
        createdSessionIds.add(expiredCleanupId);
        expiredForCleanup.setAttribute("state", "stale-cleanup");
        expiredForCleanup.setMaxInactiveInterval(EXPECTED_IDLE_TIMEOUT);
        expiredForCleanup.setLastAccessedTime(Instant.now().minus(Duration.ofHours(25)));
        repo.save(expiredForCleanup);

        // Active session: must survive lookup and expiration cleanup
        S active = repo.createSession();
        String activeId = active.getId();
        createdSessionIds.add(activeId);
        active.setAttribute("state", "active");
        repo.save(active);

        // Verify physical presence BEFORE lookup/cleanup
        assertEquals(1, countSessionRowsBySessionId(expiredLookupId));
        assertEquals(1, countSessionRowsBySessionId(expiredCleanupId));
        assertEquals(1, countSessionRowsBySessionId(activeId));

        // Expired session must not be returned as active (note: findById may lazily delete it)
        assertNull(repo.findById(expiredLookupId));
        assertNotNull(repo.findById(activeId));

        // Expired session B was not touched by findById and still sits physically in PostgreSQL
        assertEquals(1, countSessionRowsBySessionId(expiredCleanupId));
        assertEquals(1, countAttributeRowsBySessionId(expiredCleanupId, "state"));

        // Run physical expiration cleanup and verify via independent SQL queries
        jdbcRepo.cleanUpExpiredSessions();

        assertEquals(0, countSessionRowsBySessionId(expiredLookupId));
        assertEquals(0, countSessionRowsBySessionId(expiredCleanupId));
        assertEquals(0, countAttributeRowsBySessionId(expiredCleanupId, "state"));
        assertEquals(1, countSessionRowsBySessionId(activeId));
        assertEquals(1, countAttributeRowsBySessionId(activeId, "state"));
        assertNotNull(repo.findById(activeId));
    }

    private JdbcIndexedSessionRepository jdbcRepository() {
        return assertInstanceOf(JdbcIndexedSessionRepository.class, sessionRepository);
    }

    private int countSessionRowsBySessionId(String sessionId) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int countAttributeRowsBySessionId(String sessionId, String attributeName) throws SQLException {
        String sql = "SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES a " +
                "JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID " +
                "WHERE s.SESSION_ID = ? AND a.ATTRIBUTE_NAME = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, attributeName);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
