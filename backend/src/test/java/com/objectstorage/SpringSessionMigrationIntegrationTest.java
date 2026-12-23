package com.objectstorage;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying Flyway V2 (official Spring Session JDBC
 * PostgreSQL schema: SPRING_SESSION and SPRING_SESSION_ATTRIBUTES), constraints, indexes,
 * and ON DELETE CASCADE behaviour.
 *
 * Avoids asserting total migration count so future V3–V5 migrations remain compatible.
 * Never logs raw session identifiers or attribute payloads.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class SpringSessionMigrationIntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    @Test
    void shouldApplyV2AndKeepV1ValidWithRequiredTablesAndIndexes() throws Exception {
        assertDoesNotThrow(flyway::validate);
        assertEquals(0, flyway.info().pending().length);
        assertFalse(Arrays.stream(flyway.info().all()).anyMatch(m -> m.getState() == MigrationState.FAILED));

        assertEquals(MigrationState.SUCCESS, findMigrationState("1"));
        assertEquals(MigrationState.SUCCESS, findMigrationState("2"));

        try (Connection conn = dataSource.getConnection()) {
            Set<String> tables = queryStrings(conn,
                    "SELECT table_name FROM information_schema.tables " +
                            "WHERE table_schema = 'public' AND table_name IN ('spring_session', 'spring_session_attributes')");
            assertEquals(Set.of("spring_session", "spring_session_attributes"), tables);

            Set<String> primaryKeys = queryStrings(conn,
                    "SELECT constraint_name FROM information_schema.table_constraints " +
                            "WHERE table_schema = 'public' AND constraint_type = 'PRIMARY KEY' " +
                            "AND table_name IN ('spring_session', 'spring_session_attributes')");
            assertEquals(Set.of("spring_session_pk", "spring_session_attributes_pk"), primaryKeys);

            Set<String> indexes = queryStrings(conn,
                    "SELECT indexname FROM pg_indexes " +
                            "WHERE schemaname = 'public' AND tablename IN ('spring_session', 'spring_session_attributes')");
            assertTrue(indexes.containsAll(Set.of(
                    "spring_session_pk",
                    "spring_session_ix1",
                    "spring_session_ix2",
                    "spring_session_ix3",
                    "spring_session_attributes_pk")));
        }
    }

    @Test
    void shouldRejectDuplicateSessionIdsAndOrphanOrDuplicateAttributes() throws Exception {
        String primaryId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        String otherPrimaryId = UUID.randomUUID().toString();
        byte[] attrBytes = "sample".getBytes(StandardCharsets.UTF_8);

        try (Connection conn = dataSource.getConnection()) {
            try {
                insertSession(conn, primaryId, sessionId);
                insertAttribute(conn, primaryId, "attr-key", attrBytes);

                // Duplicate SESSION_ID blocked by SPRING_SESSION_IX1
                expectConstraintViolation(conn, "23505", "spring_session_ix1",
                        c -> insertSession(c, otherPrimaryId, sessionId));

                // Orphan attribute blocked by SPRING_SESSION_ATTRIBUTES_FK
                expectConstraintViolation(conn, "23503", "spring_session_attributes_fk",
                        c -> insertAttribute(c, UUID.randomUUID().toString(), "orphan-attr", attrBytes));

                // Duplicate ATTRIBUTE_NAME within same session blocked by PK
                expectConstraintViolation(conn, "23505", "spring_session_attributes_pk",
                        c -> insertAttribute(c, primaryId, "attr-key", attrBytes));
            } finally {
                deleteSessionQuietly(conn, primaryId);
                deleteSessionQuietly(conn, otherPrimaryId);
            }
        }
    }

    @Test
    void shouldAllowSameAttributeNameAcrossSessionsAndCascadeDeleteSafely() throws Exception {
        String sessionAPrimary = UUID.randomUUID().toString();
        String sessionASessionId = UUID.randomUUID().toString();
        String sessionBPrimary = UUID.randomUUID().toString();
        String sessionBSessionId = UUID.randomUUID().toString();
        byte[] attrBytes = "shared-name-value".getBytes(StandardCharsets.UTF_8);

        try (Connection conn = dataSource.getConnection()) {
            try {
                insertSession(conn, sessionAPrimary, sessionASessionId);
                insertSession(conn, sessionBPrimary, sessionBSessionId);
                insertAttribute(conn, sessionAPrimary, "same-attr", attrBytes);
                insertAttribute(conn, sessionBPrimary, "same-attr", attrBytes);

                // Deleting session A cascades to session A's attributes only
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM SPRING_SESSION WHERE PRIMARY_ID = ?")) {
                    ps.setString(1, sessionAPrimary);
                    assertEquals(1, ps.executeUpdate());
                }

                assertEquals(0, countAttributes(conn, sessionAPrimary),
                        "Attributes of deleted session A must be cascaded");
                assertEquals(1, countSessions(conn, sessionBPrimary),
                        "Unrelated session B must remain intact");
                assertEquals(1, countAttributes(conn, sessionBPrimary),
                        "Attributes of unrelated session B must remain intact");
            } finally {
                deleteSessionQuietly(conn, sessionAPrimary);
                deleteSessionQuietly(conn, sessionBPrimary);
            }
        }
    }

    private MigrationState findMigrationState(String version) {
        return Arrays.stream(flyway.info().all())
                .filter(m -> m.getVersion() != null && version.equals(m.getVersion().getVersion()))
                .map(MigrationInfo::getState)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Flyway migration V" + version + " not found"));
    }

    @FunctionalInterface
    private interface SqlAction {
        void run(Connection conn) throws SQLException;
    }

    private static void expectConstraintViolation(Connection conn,
                                                  String expectedSqlState,
                                                  String expectedConstraint,
                                                  SqlAction action) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            SQLException thrown = assertThrows(SQLException.class, () -> action.run(conn));
            conn.rollback();
            assertEquals(expectedSqlState, thrown.getSQLState());
            if (!(thrown instanceof PSQLException psqlEx) || psqlEx.getServerErrorMessage() == null) {
                throw new AssertionError("Expected PSQLException with server error details", thrown);
            }
            assertEquals(expectedConstraint, psqlEx.getServerErrorMessage().getConstraint());
        } finally {
            conn.setAutoCommit(prevAutoCommit);
        }
    }

    private static Set<String> queryStrings(Connection conn, String sql) throws SQLException {
        Set<String> values = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static void insertSession(Connection conn, String primaryId, String sessionId) throws SQLException {
        long now = Instant.now().toEpochMilli();
        long expiry = now + 86_400_000L;
        String sql = "INSERT INTO SPRING_SESSION " +
                "(PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, primaryId);
            ps.setString(2, sessionId);
            ps.setLong(3, now);
            ps.setLong(4, now);
            ps.setInt(5, 86_400);
            ps.setLong(6, expiry);
            ps.executeUpdate();
        }
    }

    private static void insertAttribute(Connection conn, String primaryId, String name, byte[] bytes)
            throws SQLException {
        String sql = "INSERT INTO SPRING_SESSION_ATTRIBUTES " +
                "(SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES) VALUES (?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, primaryId);
            ps.setString(2, name);
            ps.setBytes(3, bytes);
            ps.executeUpdate();
        }
    }

    private static int countSessions(Connection conn, String primaryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM SPRING_SESSION WHERE PRIMARY_ID = ?")) {
            ps.setString(1, primaryId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static int countAttributes(Connection conn, String primaryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES WHERE SESSION_PRIMARY_ID = ?")) {
            ps.setString(1, primaryId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static void deleteSessionQuietly(Connection conn, String primaryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM SPRING_SESSION WHERE PRIMARY_ID = ?")) {
            ps.setString(1, primaryId);
            ps.executeUpdate();
        }
    }
}
