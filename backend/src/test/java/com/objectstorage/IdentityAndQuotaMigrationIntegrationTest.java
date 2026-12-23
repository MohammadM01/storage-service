package com.objectstorage;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying Flyway V1 (users, recovery_tokens,
 * storage_quotas) constraints, defaults, SQLSTATE codes, and referential integrity.
 *
 * Uses explicit rollback-on-error helper methods so PostgreSQL's aborted-transaction
 * behaviour (25P02) never contaminates subsequent statements or test methods.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class IdentityAndQuotaMigrationIntegrationTest {

    private static final long DEFAULT_QUOTA_BYTES = 2L * 1024L * 1024L * 1024L; // 2,147,483,648 (2 GiB)
    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$test-placeholder-hash";

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    // --- Migration behaviour ---

    @Test
    void shouldApplyAndValidateV1WithAllThreeTables() throws Exception {
        assertDoesNotThrow(flyway::validate);

        MigrationInfo v1 = Arrays.stream(flyway.info().all())
                .filter(m -> m.getVersion() != null && "1".equals(m.getVersion().getVersion()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Flyway V1 migration record not found"));
        assertEquals(MigrationState.SUCCESS, v1.getState());
        assertEquals(0, flyway.info().pending().length);
        assertFalse(Arrays.stream(flyway.info().all()).anyMatch(m -> m.getState() == MigrationState.FAILED));

        Set<String> expectedTables = Set.of("users", "recovery_tokens", "storage_quotas");
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT table_name FROM information_schema.tables " +
                             "WHERE table_schema = 'public' AND table_name IN ('users', 'recovery_tokens', 'storage_quotas')");
             ResultSet rs = ps.executeQuery()) {
            int count = 0;
            while (rs.next()) {
                assertTrue(expectedTables.contains(rs.getString(1)));
                count++;
            }
            assertEquals(3, count, "Expected all 3 V1 business tables to exist in public schema");
        }
    }

    // --- Users table ---

    @Test
    void shouldInsertValidActiveUser() throws Exception {
        UUID userId = UUID.randomUUID();
        String email = uniqueEmail("valid");

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, email, DUMMY_HASH, "ACTIVE", null, null);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT account_status, disabled_at, purge_after FROM users WHERE user_id = ?")) {
                ps.setObject(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("ACTIVE", rs.getString("account_status"));
                    assertEquals(null, rs.getTimestamp("disabled_at"));
                    assertEquals(null, rs.getTimestamp("purge_after"));
                }
            }
        }
    }

    @Test
    void shouldRejectDuplicateAndCaseVariantEmails() throws Exception {
        String email = uniqueEmail("dup");
        String upperEmail = email.toUpperCase();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, UUID.randomUUID(), email, DUMMY_HASH, "ACTIVE", null, null);

            PSQLException dupEx = expectConstraintViolation(conn, "23505", "uq_users_email",
                    c -> insertUser(c, UUID.randomUUID(), email, DUMMY_HASH, "ACTIVE", null, null));
            assertNotNull(dupEx);

            PSQLException caseEx = expectConstraintViolation(conn, "23514", "chk_users_email_normalized",
                    c -> insertUser(c, UUID.randomUUID(), upperEmail, DUMMY_HASH, "ACTIVE", null, null));
            assertNotNull(caseEx);
        }
    }

    @Test
    void shouldRejectInvalidAccountStatusAndRequiredNulls() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            expectConstraintViolation(conn, "23514", "chk_users_account_status",
                    c -> insertUser(c, UUID.randomUUID(), uniqueEmail("badstatus"), DUMMY_HASH, "SUSPENDED", null, null));

            expectSqlState(conn, "23502",
                    c -> insertUser(c, UUID.randomUUID(), null, DUMMY_HASH, "ACTIVE", null, null));

            expectSqlState(conn, "23502",
                    c -> insertUser(c, UUID.randomUUID(), uniqueEmail("nullpw"), null, "ACTIVE", null, null));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "ACTIVE, true, false",
            "ACTIVE, false, true",
            "DISABLED, false, false",
            "DISABLED, true, false",
            "PURGING, false, true"
    })
    void shouldRejectInvalidUserLifecycleCombinations(String status, boolean setDisabledAt, boolean setPurgeAfter)
            throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant disabledAt = setDisabledAt ? now : null;
        Instant purgeAfter = setPurgeAfter ? now.plus(7, ChronoUnit.DAYS) : null;

        try (Connection conn = dataSource.getConnection()) {
            expectConstraintViolation(conn, "23514", "chk_users_lifecycle",
                    c -> insertUser(c, UUID.randomUUID(), uniqueEmail("lifecycle"), DUMMY_HASH,
                            status, disabledAt, purgeAfter));
        }
    }

    @Test
    void shouldRejectPurgeBeforeDisabledAt() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        try (Connection conn = dataSource.getConnection()) {
            expectConstraintViolation(conn, "23514", "chk_users_lifecycle",
                    c -> insertUser(c, UUID.randomUUID(), uniqueEmail("order"), DUMMY_HASH,
                            "DISABLED", now, now.minus(1, ChronoUnit.HOURS)));
        }
    }

    // --- Recovery tokens table ---

    @Test
    void shouldInsertValidRecoveryTokenAndEnforceConstraints() throws Exception {
        UUID userId = UUID.randomUUID();
        String tokenHash = randomSha256Hex();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant expires = now.plus(15, ChronoUnit.MINUTES);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, uniqueEmail("tokenuser"), DUMMY_HASH, "ACTIVE", null, null);
            insertToken(conn, UUID.randomUUID(), userId, tokenHash, now, expires);

            // Unknown user rejected by FK
            expectConstraintViolation(conn, "23503", "fk_recovery_tokens_user",
                    c -> insertToken(c, UUID.randomUUID(), UUID.randomUUID(), randomSha256Hex(), now, expires));

            // Duplicate digest rejected by UNIQUE
            expectConstraintViolation(conn, "23505", "uq_recovery_tokens_token_hash",
                    c -> insertToken(c, UUID.randomUUID(), userId, tokenHash, now, expires));

            // Invalid expiry ordering (expires_at <= created_at)
            expectConstraintViolation(conn, "23514", "chk_recovery_tokens_expiry",
                    c -> insertToken(c, UUID.randomUUID(), userId, randomSha256Hex(), now, now));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "not-a-hex-digest", "AABBCCDDEEFF"})
    void shouldRejectInvalidTokenDigestFormat(String badDigest) throws Exception {
        UUID userId = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant expires = now.plus(15, ChronoUnit.MINUTES);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, uniqueEmail("baddigest"), DUMMY_HASH, "ACTIVE", null, null);
            expectConstraintViolation(conn, "23514", "chk_recovery_tokens_hash_sha256",
                    c -> insertToken(c, UUID.randomUUID(), userId, badDigest, now, expires));
        }
    }

    // --- Storage quotas table ---

    @Test
    void shouldInitializeDefaultQuotaTo2GiBWithZeroUsage() throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, uniqueEmail("quota"), DUMMY_HASH, "ACTIVE", null, null);
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                ps.setObject(1, userId);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, " +
                            "pending_cleanup_bytes, reserved_bytes FROM storage_quotas WHERE user_id = ?")) {
                ps.setObject(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(DEFAULT_QUOTA_BYTES, rs.getLong("max_quota_bytes"));
                    assertEquals(0L, rs.getLong("active_bytes"));
                    assertEquals(0L, rs.getLong("historical_bytes"));
                    assertEquals(0L, rs.getLong("recycle_bin_bytes"));
                    assertEquals(0L, rs.getLong("pending_cleanup_bytes"));
                    assertEquals(0L, rs.getLong("reserved_bytes"));
                }
            }

            // Duplicate 1:1 quota row rejected
            expectConstraintViolation(conn, "23505", "pk_storage_quotas", c -> {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                    ps.setObject(1, userId);
                    ps.executeUpdate();
                }
            });

            // Unknown user rejected by FK
            expectConstraintViolation(conn, "23503", "fk_storage_quotas_user", c -> {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "active_bytes",
            "historical_bytes",
            "recycle_bin_bytes",
            "pending_cleanup_bytes",
            "reserved_bytes"
    })
    void shouldRejectNegativeQuotaBucket(String column) throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, uniqueEmail("neg"), DUMMY_HASH, "ACTIVE", null, null);
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                ps.setObject(1, userId);
                ps.executeUpdate();
            }

            String expectedConstraint = "chk_storage_quotas_" + column.replace("_bytes", "") + "_non_negative";
            expectConstraintViolation(conn, "23514", expectedConstraint, c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE storage_quotas SET " + column + " = -1 WHERE user_id = ?")) {
                    ps.setObject(1, userId);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void shouldEnforceExactQuotaCapAndPreventOverflow() throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userId, uniqueEmail("cap"), DUMMY_HASH, "ACTIVE", null, null);
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                ps.setObject(1, userId);
                ps.executeUpdate();
            }

            // Exactly full quota across all 5 buckets succeeds
            long part = 400_000_000L;
            long remainder = DEFAULT_QUOTA_BYTES - (4L * part);
            updateBuckets(conn, userId, part, part, part, part, remainder);

            // One byte over quota fails
            expectConstraintViolation(conn, "23514", "chk_storage_quotas_within_limit",
                    c -> updateBuckets(c, userId, part, part, part, part, remainder + 1L));

            // Huge BIGINT values that would overflow int64 sum still fail cleanly via CHECK (not 22003 overflow)
            expectConstraintViolation(conn, "23514", "chk_storage_quotas_within_limit",
                    c -> updateBuckets(c, userId, Long.MAX_VALUE, Long.MAX_VALUE, 0L, 0L, 0L));
        }
    }

    @Test
    void shouldRejectParentUserDeletionWhenDependentsExist() throws Exception {
        UUID userWithQuota = UUID.randomUUID();
        UUID userWithToken = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, userWithQuota, uniqueEmail("restrict-q"), DUMMY_HASH, "ACTIVE", null, null);
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO storage_quotas (user_id) VALUES (?)")) {
                ps.setObject(1, userWithQuota);
                ps.executeUpdate();
            }
            expectConstraintViolation(conn, "23503", "fk_storage_quotas_user", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE user_id = ?")) {
                    ps.setObject(1, userWithQuota);
                    ps.executeUpdate();
                }
            });

            insertUser(conn, userWithToken, uniqueEmail("restrict-t"), DUMMY_HASH, "ACTIVE", null, null);
            insertToken(conn, UUID.randomUUID(), userWithToken, randomSha256Hex(), now, now.plus(15, ChronoUnit.MINUTES));
            expectConstraintViolation(conn, "23503", "fk_recovery_tokens_user", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE user_id = ?")) {
                    ps.setObject(1, userWithToken);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void shouldRecoverCleanlyAfterRollbackOnAbortedTransaction() throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                insertUser(conn, userId, uniqueEmail("tx"), DUMMY_HASH, "ACTIVE", null, null);
                // Intentional violation aborts the PostgreSQL transaction
                assertThrows(SQLException.class,
                        () -> insertUser(conn, UUID.randomUUID(), "UPPER@EXAMPLE.COM", DUMMY_HASH, "ACTIVE", null, null));
                // Next query without rollback fails with 25P02 (current transaction is aborted)
                SQLException abortedEx = assertThrows(SQLException.class, () -> {
                    try (PreparedStatement ps = conn.prepareStatement("SELECT 1");
                         ResultSet rs = ps.executeQuery()) {
                        rs.next();
                    }
                });
                assertEquals("25P02", abortedEx.getSQLState());

                conn.rollback();
                try (PreparedStatement ps = conn.prepareStatement("SELECT 1");
                     ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    // --- Helpers ---

    @FunctionalInterface
    private interface SqlAction {
        void run(Connection conn) throws SQLException;
    }

    private static PSQLException expectConstraintViolation(Connection conn,
                                                           String expectedSqlState,
                                                           String expectedConstraint,
                                                           SqlAction action) throws SQLException {
        PSQLException ex = expectSqlState(conn, expectedSqlState, action);
        assertNotNull(ex.getServerErrorMessage());
        assertEquals(expectedConstraint, ex.getServerErrorMessage().getConstraint());
        return ex;
    }

    private static PSQLException expectSqlState(Connection conn,
                                                String expectedSqlState,
                                                SqlAction action) throws SQLException {
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            SQLException thrown = assertThrows(SQLException.class, () -> action.run(conn));
            conn.rollback();
            assertEquals(expectedSqlState, thrown.getSQLState());
            return assertInstanceOfOrCast(thrown);
        } finally {
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    private static PSQLException assertInstanceOfOrCast(SQLException ex) {
        if (ex instanceof PSQLException psqlEx) {
            return psqlEx;
        }
        throw new AssertionError("Expected PSQLException, got " + ex.getClass().getName(), ex);
    }

    private static void insertUser(Connection conn,
                                   UUID userId,
                                   String email,
                                   String passwordHash,
                                   String status,
                                   Instant disabledAt,
                                   Instant purgeAfter) throws SQLException {
        String sql = "INSERT INTO users (user_id, email, password_hash, account_status, disabled_at, purge_after) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, userId);
            ps.setString(2, email);
            ps.setString(3, passwordHash);
            ps.setString(4, status);
            ps.setTimestamp(5, disabledAt == null ? null : Timestamp.from(disabledAt));
            ps.setTimestamp(6, purgeAfter == null ? null : Timestamp.from(purgeAfter));
            ps.executeUpdate();
        }
    }

    private static void insertToken(Connection conn,
                                    UUID tokenId,
                                    UUID userId,
                                    String tokenHash,
                                    Instant createdAt,
                                    Instant expiresAt) throws SQLException {
        String sql = "INSERT INTO recovery_tokens (token_id, user_id, token_hash, created_at, expires_at) " +
                "VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, tokenId);
            ps.setObject(2, userId);
            ps.setString(3, tokenHash);
            ps.setTimestamp(4, Timestamp.from(createdAt));
            ps.setTimestamp(5, Timestamp.from(expiresAt));
            ps.executeUpdate();
        }
    }

    private static void updateBuckets(Connection conn,
                                      UUID userId,
                                      long active,
                                      long historical,
                                      long recycleBin,
                                      long pendingCleanup,
                                      long reserved) throws SQLException {
        String sql = "UPDATE storage_quotas SET active_bytes = ?, historical_bytes = ?, " +
                "recycle_bin_bytes = ?, pending_cleanup_bytes = ?, reserved_bytes = ? WHERE user_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, active);
            ps.setLong(2, historical);
            ps.setLong(3, recycleBin);
            ps.setLong(4, pendingCleanup);
            ps.setLong(5, reserved);
            ps.setObject(6, userId);
            ps.executeUpdate();
        }
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }

    private static String randomSha256Hex() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").toLowerCase();
    }
}
