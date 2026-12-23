package com.objectstorage;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.jdbc.PgConnection;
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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 integration tests verifying Flyway V3 (files, file_versions)
 * constraints, partial unique indexes, composite ownership FKs, version switching
 * transactions, referential integrity, and deterministic two-connection concurrency.
 *
 * Uses explicit rollback-on-error helpers to handle PostgreSQL aborted transactions (25P02).
 * Uses pg_stat_activity lock observation instead of Thread.sleep for concurrency tests.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class FilesAndVersionsMigrationIntegrationTest {

    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$test-placeholder-hash";
    private static final String SHA256_A = "a".repeat(64);
    private static final String SHA256_B = "b".repeat(64);
    private static final String CONTENT_TYPE_PDF = "application/pdf";

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    // --- A. Migration verification ---

    @Test
    void shouldApplyAndValidateV1V2V3WithExpectedTablesConstraintsAndIndexes() throws Exception {
        assertDoesNotThrow(flyway::validate);

        for (String version : Set.of("1", "2", "3")) {
            MigrationInfo info = Arrays.stream(flyway.info().all())
                    .filter(m -> m.getVersion() != null && version.equals(m.getVersion().getVersion()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Flyway V" + version + " migration record not found"));
            assertEquals(MigrationState.SUCCESS, info.getState());
        }
        assertEquals(0, flyway.info().pending().length);
        assertFalse(Arrays.stream(flyway.info().all()).anyMatch(m -> m.getState() == MigrationState.FAILED));

        try (Connection conn = dataSource.getConnection()) {
            assertEquals(Set.of("files", "file_versions"), findExistingTables(conn, Set.of("files", "file_versions")));

            Set<String> expectedConstraints = Set.of(
                    "pk_files", "uq_files_id_owner", "fk_files_owner",
                    "chk_files_display_name_present", "chk_files_state",
                    "chk_files_lifecycle", "chk_files_lock_version_non_negative",
                    "chk_files_timestamps",
                    "pk_file_versions", "uq_file_versions_id_file", "uq_file_versions_id_owner",
                    "uq_file_versions_file_version_number", "uq_file_versions_object_key",
                    "fk_file_versions_file_owner", "fk_file_versions_owner",
                    "chk_file_versions_version_number_positive", "chk_file_versions_object_key_present",
                    "chk_file_versions_size_positive", "chk_file_versions_content_type_present",
                    "chk_file_versions_sha256_format", "chk_file_versions_verified_has_sha256",
                    "chk_file_versions_state", "chk_file_versions_fencing_non_negative",
                    "chk_file_versions_lifecycle"
            );
            assertEquals(expectedConstraints, findExistingConstraints(conn, expectedConstraints));

            Set<String> expectedIndexes = Set.of(
                    "uq_files_active_owner_lower_name",
                    "idx_files_active_owner_updated_at",
                    "idx_files_trash_owner_purge_after",
                    "idx_files_trash_purge_after",
                    "uq_file_versions_one_active_per_file",
                    "idx_file_versions_pending_cleanup_created_at"
            );
            assertEquals(expectedIndexes, findExistingIndexes(conn, expectedIndexes));
        }
    }

    // --- B. Logical file tests ---

    @Test
    void shouldInsertValidFileWithExpectedDefaultsAndRejectUnknownOwner() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);

            // Rely on column defaults for file_state and lock_version
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO files (file_id, owner_user_id, display_name) VALUES (?, ?, ?)")) {
                ps.setObject(1, fileId);
                ps.setObject(2, ownerId);
                ps.setString(3, "report.pdf");
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT file_state, lock_version, deleted_at, purge_after FROM files WHERE file_id = ?")) {
                ps.setObject(1, fileId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("PENDING_CREATION", rs.getString("file_state"));
                    assertEquals(0L, rs.getLong("lock_version"));
                    assertNull(rs.getTimestamp("deleted_at"));
                    assertNull(rs.getTimestamp("purge_after"));
                }
            }

            expectConstraintViolation(conn, "23503", "fk_files_owner",
                    c -> insertFile(c, UUID.randomUUID(), UUID.randomUUID(), "orphan.pdf", "ACTIVE", null, null));
        }
    }

    @Test
    void shouldEnforcePerUserCaseInsensitiveActiveFilenameUniqueness() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        Instant now = nowMicros();
        Instant purge = now.plus(7, ChronoUnit.DAYS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice);
            insertUser(conn, bob);

            // Active file for Alice
            insertFile(conn, UUID.randomUUID(), alice, "Report.pdf", "ACTIVE", null, null);

            // Exact and case-variant active duplicates for Alice rejected
            expectConstraintViolation(conn, "23505", "uq_files_active_owner_lower_name",
                    c -> insertFile(c, UUID.randomUUID(), alice, "Report.pdf", "ACTIVE", null, null));
            expectConstraintViolation(conn, "23505", "uq_files_active_owner_lower_name",
                    c -> insertFile(c, UUID.randomUUID(), alice, "report.pdf", "ACTIVE", null, null));

            // Identical filename for different owner allowed
            insertFile(conn, UUID.randomUUID(), bob, "Report.pdf", "ACTIVE", null, null);

            // Soft-deleted, purged, failed, and pending-creation files do NOT block active filenames
            UUID softDeletedId = UUID.randomUUID();
            insertFile(conn, softDeletedId, alice, "notes.txt", "SOFT_DELETED", now, purge);
            insertFile(conn, UUID.randomUUID(), alice, "notes.txt", "PURGED", now, purge);
            insertFile(conn, UUID.randomUUID(), alice, "notes.txt", "FAILED", null, null);
            insertFile(conn, UUID.randomUUID(), alice, "notes.txt", "PENDING_CREATION", null, null);
            insertFile(conn, UUID.randomUUID(), alice, "notes.txt", "ACTIVE", null, null);

            // Restoring the soft-deleted file with a conflicting active name fails at DB level
            expectConstraintViolation(conn, "23505", "uq_files_active_owner_lower_name", c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE files SET file_state = 'ACTIVE', deleted_at = NULL, purge_after = NULL " +
                                "WHERE file_id = ?")) {
                    ps.setObject(1, softDeletedId);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void shouldAllowDirectManualPermanentDeleteWithNullTrashTimestamps() throws Exception {
        UUID ownerId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, UUID.randomUUID(), ownerId, "direct-purge.pdf", "PENDING_PURGE", null, null);
            insertFile(conn, UUID.randomUUID(), ownerId, "already-purged.pdf", "PURGED", null, null);
        }
    }

    @Test
    void shouldRejectInvalidFileStateNullsDisplayNameAndLockVersion() throws Exception {
        UUID ownerId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);

            // PostgreSQL evaluates CHECK constraints alphabetically, so chk_files_lifecycle
            // rejects unknown states before chk_files_state (both enforce valid state sets).
            expectConstraintViolation(conn, "23514", "chk_files_lifecycle",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, "a.pdf", "ARCHIVED", null, null));

            expectSqlState(conn, "23502",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, null, "ACTIVE", null, null));
            expectSqlState(conn, "23502",
                    c -> insertFile(c, UUID.randomUUID(), null, "a.pdf", "ACTIVE", null, null));

            expectConstraintViolation(conn, "23514", "chk_files_display_name_present",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, "  spaced.pdf  ", "ACTIVE", null, null));
            expectConstraintViolation(conn, "23514", "chk_files_display_name_present",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, "   ", "ACTIVE", null, null));

            expectConstraintViolation(conn, "23514", "chk_files_lock_version_non_negative", c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO files (file_id, owner_user_id, display_name, lock_version) " +
                                "VALUES (?, ?, ?, -1)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, ownerId);
                    ps.setString(3, "neg.pdf");
                    ps.executeUpdate();
                }
            });

            Instant now = nowMicros();
            expectConstraintViolation(conn, "23514", "chk_files_timestamps", c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO files (file_id, owner_user_id, display_name, created_at, updated_at) " +
                                "VALUES (?, ?, ?, ?, ?)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, ownerId);
                    ps.setString(3, "bad-ts.pdf");
                    ps.setTimestamp(4, Timestamp.from(now));
                    ps.setTimestamp(5, Timestamp.from(now.minusSeconds(1)));
                    ps.executeUpdate();
                }
            });
        }
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING_CREATION, true, false",
            "ACTIVE, true, false",
            "ACTIVE, false, true",
            "FAILED, true, true",
            "SOFT_DELETED, false, false",
            "SOFT_DELETED, true, false",
            "PENDING_PURGE, true, false",
            "PURGED, false, true"
    })
    void shouldRejectInvalidFileLifecycleTimestampCombinations(String state,
                                                               boolean setDeletedAt,
                                                               boolean setPurgeAfter) throws Exception {
        UUID ownerId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant deletedAt = setDeletedAt ? now : null;
        Instant purgeAfter = setPurgeAfter ? now.plus(7, ChronoUnit.DAYS) : null;

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            expectConstraintViolation(conn, "23514", "chk_files_lifecycle",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, "ts.pdf", state, deletedAt, purgeAfter));
        }
    }

    @Test
    void shouldRejectPurgeBeforeDeletedAt() throws Exception {
        UUID ownerId = UUID.randomUUID();
        Instant now = nowMicros();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            expectConstraintViolation(conn, "23514", "chk_files_lifecycle",
                    c -> insertFile(c, UUID.randomUUID(), ownerId, "rev.pdf",
                            "SOFT_DELETED", now, now.minusSeconds(10)));
        }
    }

    // --- C. File version tests ---

    @Test
    void shouldAllowPendingWithoutSha256AndRequireSha256ForActiveAndSuperseded() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileId, ownerId, "doc.pdf", "PENDING_CREATION", null, null);

            // Pending version legitimately allows NULL sha256_hex
            insertVersion(conn, UUID.randomUUID(), fileId, ownerId, 1, uniqueKey(), 1024L,
                    CONTENT_TYPE_PDF, null, "PENDING", 0L, null);

            // ACTIVE version without SHA-256 must be rejected
            expectConstraintViolation(conn, "23514", "chk_file_versions_verified_has_sha256",
                    c -> insertVersion(c, UUID.randomUUID(), fileId, ownerId, 2, uniqueKey(), 1024L,
                            CONTENT_TYPE_PDF, null, "ACTIVE", 0L, null));

            // SUPERSEDED version without SHA-256 must be rejected (remains downloadable/restorable)
            expectConstraintViolation(conn, "23514", "chk_file_versions_verified_has_sha256",
                    c -> insertVersion(c, UUID.randomUUID(), fileId, ownerId, 2, uniqueKey(), 1024L,
                            CONTENT_TYPE_PDF, null, "SUPERSEDED", 0L, null));

            // SUPERSEDED version with valid SHA-256 succeeds
            insertVersion(conn, UUID.randomUUID(), fileId, ownerId, 2, uniqueKey(), 1024L,
                    CONTENT_TYPE_PDF, SHA256_B, "SUPERSEDED", 0L, null);

            // ACTIVE version with valid SHA-256 succeeds
            insertVersion(conn, UUID.randomUUID(), fileId, ownerId, 3, uniqueKey(), 1024L,
                    CONTENT_TYPE_PDF, SHA256_A, "ACTIVE", 0L, null);
        }
    }

    @Test
    void shouldRejectUnknownFileAndCrossUserOwnershipMismatch() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID aliceFile = UUID.randomUUID();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice);
            insertUser(conn, bob);
            insertFile(conn, aliceFile, alice, "private.pdf", "ACTIVE", null, null);

            // Unknown file rejected by composite FK
            expectConstraintViolation(conn, "23503", "fk_file_versions_file_owner",
                    c -> insertVersion(c, UUID.randomUUID(), UUID.randomUUID(), alice, 1, uniqueKey(),
                            100L, CONTENT_TYPE_PDF, SHA256_A, "PENDING", 0L, null));

            // Bob cannot attach a version to Alice's logical file
            expectConstraintViolation(conn, "23503", "fk_file_versions_file_owner",
                    c -> insertVersion(c, UUID.randomUUID(), aliceFile, bob, 1, uniqueKey(),
                            100L, CONTENT_TYPE_PDF, SHA256_A, "PENDING", 0L, null));
        }
    }

    @Test
    void shouldEnforceVersionNumbersSizesKeysAndMultipleActiveRules() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileA = UUID.randomUUID();
        UUID fileB = UUID.randomUUID();
        String sharedKey = uniqueKey();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileA, ownerId, "a.pdf", "ACTIVE", null, null);
            insertFile(conn, fileB, ownerId, "b.pdf", "ACTIVE", null, null);

            insertVersion(conn, UUID.randomUUID(), fileA, ownerId, 1, sharedKey, 500L,
                    CONTENT_TYPE_PDF, SHA256_A, "ACTIVE", 0L, null);
            // Same version number on different file is allowed; ACTIVE on different file is allowed
            insertVersion(conn, UUID.randomUUID(), fileB, ownerId, 1, uniqueKey(), 500L,
                    CONTENT_TYPE_PDF, SHA256_B, "ACTIVE", 0L, null);

            // Multiple SUPERSEDED historical versions allowed
            insertVersion(conn, UUID.randomUUID(), fileA, ownerId, 2, uniqueKey(), 500L,
                    CONTENT_TYPE_PDF, SHA256_A, "SUPERSEDED", 0L, null);
            insertVersion(conn, UUID.randomUUID(), fileA, ownerId, 3, uniqueKey(), 500L,
                    CONTENT_TYPE_PDF, SHA256_B, "SUPERSEDED", 0L, null);

            // Duplicate version number in same file rejected
            expectConstraintViolation(conn, "23505", "uq_file_versions_file_version_number",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 1, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "PENDING", 0L, null));

            // Duplicate object_key rejected across entire table
            expectConstraintViolation(conn, "23505", "uq_file_versions_object_key",
                    c -> insertVersion(c, UUID.randomUUID(), fileB, ownerId, 2, sharedKey,
                            500L, CONTENT_TYPE_PDF, SHA256_B, "PENDING", 0L, null));

            // Second ACTIVE version for the same file rejected by partial unique index
            expectConstraintViolation(conn, "23505", "uq_file_versions_one_active_per_file",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "ACTIVE", 0L, null));

            // Invalid version_number, size_bytes, fencing_token, and version_state
            expectConstraintViolation(conn, "23514", "chk_file_versions_version_number_positive",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 0, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "PENDING", 0L, null));
            expectConstraintViolation(conn, "23514", "chk_file_versions_size_positive",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            0L, CONTENT_TYPE_PDF, SHA256_B, "PENDING", 0L, null));
            expectConstraintViolation(conn, "23514", "chk_file_versions_fencing_non_negative",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "PENDING", -1L, null));
            expectConstraintViolation(conn, "23514", "chk_file_versions_state",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "UNKNOWN", 0L, null));

            // purged_at must be non-null ONLY when PURGED
            expectConstraintViolation(conn, "23514", "chk_file_versions_lifecycle",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "PURGED", 0L, null));
            expectConstraintViolation(conn, "23514", "chk_file_versions_lifecycle",
                    c -> insertVersion(c, UUID.randomUUID(), fileA, ownerId, 4, uniqueKey(),
                            500L, CONTENT_TYPE_PDF, SHA256_B, "SUPERSEDED", 0L, nowMicros()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "short",
            "not-hex",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "gggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggg"
    })
    void shouldRejectInvalidSha256Format(String badSha256) throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileId, ownerId, "hash.pdf", "PENDING_CREATION", null, null);
            expectConstraintViolation(conn, "23514", "chk_file_versions_sha256_format",
                    c -> insertVersion(c, UUID.randomUUID(), fileId, ownerId, 1, uniqueKey(),
                            100L, CONTENT_TYPE_PDF, badSha256, "PENDING", 0L, null));
        }
    }

    // --- D. Version transition and rollback tests ---

    @Test
    void shouldSwitchActiveVersionAtomicallyAndPreserveOriginalOnRollback() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID v1 = UUID.randomUUID();
        UUID v2 = UUID.randomUUID();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileId, ownerId, "switch.pdf", "ACTIVE", null, null);
            insertVersion(conn, v1, fileId, ownerId, 1, uniqueKey(), 100L,
                    CONTENT_TYPE_PDF, SHA256_A, "ACTIVE", 0L, null);
            insertVersion(conn, v2, fileId, ownerId, 2, uniqueKey(), 200L,
                    CONTENT_TYPE_PDF, SHA256_B, "PENDING", 0L, null);

            // Simulate failed switch: demote V1, then hit invalid state on V2 -> rollback preserves V1 ACTIVE
            conn.setAutoCommit(false);
            boolean rolledBack = false;
            try {
                updateVersionState(conn, v1, "SUPERSEDED");
                SQLException thrown = assertThrows(SQLException.class,
                        () -> updateVersionState(conn, v2, "INVALID_STATE"));
                assertEquals("23514", thrown.getSQLState());
                PSQLException psqlEx = (PSQLException) thrown;
                assertNotNull(psqlEx.getServerErrorMessage());
                assertEquals("chk_file_versions_state", psqlEx.getServerErrorMessage().getConstraint());
                conn.rollback();
                rolledBack = true;
            } finally {
                // Guarantee rollback before restoring autoCommit even if an assertion fails unexpectedly
                if (!rolledBack) {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
            assertEquals("ACTIVE", fetchVersionState(conn, v1));
            assertEquals("PENDING", fetchVersionState(conn, v2));
            assertEquals(1, countActiveVersions(conn, fileId));

            // Proper atomic switch: demote V1 first, then promote V2 inside the same transaction
            conn.setAutoCommit(false);
            boolean committed = false;
            try {
                updateVersionState(conn, v1, "SUPERSEDED");
                // Demonstrates DB allows 0 ACTIVE versions mid-transaction; app must enforce exactly 1 at commit
                assertEquals(0, countActiveVersions(conn, fileId));
                updateVersionState(conn, v2, "ACTIVE");
                conn.commit();
                committed = true;
            } finally {
                if (!committed) {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
            assertEquals("SUPERSEDED", fetchVersionState(conn, v1));
            assertEquals("ACTIVE", fetchVersionState(conn, v2));
            assertEquals(1, countActiveVersions(conn, fileId));

            // Demonstrate DB alone cannot enforce "exactly one" ACTIVE version for an ACTIVE file
            updateVersionState(conn, v2, "SUPERSEDED");
            assertEquals(0, countActiveVersions(conn, fileId));
        }
    }

    // --- E. Referential integrity tests ---

    @Test
    void shouldRestrictParentDeletesAndPreserveObjectKeysDuringSoftDeleteAndCleanup() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String objectKey = uniqueKey();
        Instant now = nowMicros();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileId, ownerId, "keep.pdf", "ACTIVE", null, null);
            insertVersion(conn, versionId, fileId, ownerId, 1, objectKey, 1024L,
                    CONTENT_TYPE_PDF, SHA256_A, "ACTIVE", 0L, null);

            expectConstraintViolation(conn, "23503", "fk_files_owner", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE user_id = ?")) {
                    ps.setObject(1, ownerId);
                    ps.executeUpdate();
                }
            });

            expectConstraintViolation(conn, "23503", "fk_file_versions_file_owner", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM files WHERE file_id = ?")) {
                    ps.setObject(1, fileId);
                    ps.executeUpdate();
                }
            });

            // Soft-delete preserves version metadata and object_key
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE files SET file_state = 'SOFT_DELETED', deleted_at = ?, purge_after = ? WHERE file_id = ?")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setTimestamp(2, Timestamp.from(now.plus(7, ChronoUnit.DAYS)));
                ps.setObject(3, fileId);
                ps.executeUpdate();
            }
            assertEquals(objectKey, fetchObjectKey(conn, versionId));
            assertEquals("ACTIVE", fetchVersionState(conn, versionId));

            // PENDING_CLEANUP preserves object_key with purged_at still NULL
            updateVersionState(conn, versionId, "PENDING_CLEANUP");
            assertEquals(objectKey, fetchObjectKey(conn, versionId));
            assertEquals("PENDING_CLEANUP", fetchVersionState(conn, versionId));
        }
    }

    // --- F. Deterministic two-connection concurrency tests ---

    @Test
    void shouldAllowExactlyOneConcurrentActiveVersionPerFile() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        try (Connection setup = dataSource.getConnection()) {
            insertUser(setup, ownerId);
            insertFile(setup, fileId, ownerId, "race-ver.pdf", "ACTIVE", null, null);
        }

        runTwoConnectionConflictTest(
                "uq_file_versions_one_active_per_file",
                conn -> insertVersion(conn, UUID.randomUUID(), fileId, ownerId, 1, uniqueKey(),
                        100L, CONTENT_TYPE_PDF, SHA256_A, "ACTIVE", 0L, null),
                conn -> insertVersion(conn, UUID.randomUUID(), fileId, ownerId, 2, uniqueKey(),
                        200L, CONTENT_TYPE_PDF, SHA256_B, "ACTIVE", 0L, null)
        );

        // Verify final committed DB state independently using a fresh connection
        try (Connection verify = dataSource.getConnection()) {
            assertEquals(1, countActiveVersions(verify, fileId));
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT version_number FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'")) {
                ps.setObject(1, fileId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                    assertFalse(rs.next());
                }
            }
        }
    }

    @Test
    void shouldAllowExactlyOneConcurrentActiveFilenamePerOwner() throws Exception {
        UUID ownerId = UUID.randomUUID();
        try (Connection setup = dataSource.getConnection()) {
            insertUser(setup, ownerId);
        }

        runTwoConnectionConflictTest(
                "uq_files_active_owner_lower_name",
                conn -> insertFile(conn, UUID.randomUUID(), ownerId, "Concurrent.pdf", "ACTIVE", null, null),
                conn -> insertFile(conn, UUID.randomUUID(), ownerId, "concurrent.pdf", "ACTIVE", null, null)
        );

        // Verify final committed DB state independently using a fresh connection
        try (Connection verify = dataSource.getConnection();
             PreparedStatement ps = verify.prepareStatement(
                     "SELECT display_name FROM files " +
                             "WHERE owner_user_id = ? AND lower(display_name) = 'concurrent.pdf' " +
                             "AND file_state = 'ACTIVE'")) {
            ps.setObject(1, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("Concurrent.pdf", rs.getString(1));
                assertFalse(rs.next(), "Expected exactly one committed active file");
            }
        }
    }

    private void runTwoConnectionConflictTest(String expectedConstraint,
                                              SqlAction firstInsert,
                                              SqlAction secondInsert) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicInteger workerBackendPid = new AtomicInteger();

        try (Connection connA = dataSource.getConnection();
             Connection observer = dataSource.getConnection()) {
            connA.setAutoCommit(false);
            boolean winnerCommitted = false;
            try {
                firstInsert.run(connA);

                Future<PSQLException> workerResult = executor.submit(() -> {
                    try (Connection connB = dataSource.getConnection()) {
                        workerBackendPid.set(connB.unwrap(PgConnection.class).getBackendPID());
                        connB.setAutoCommit(false);
                        boolean workerCompleted = false;
                        workerStarted.countDown();
                        try {
                            secondInsert.run(connB);
                            connB.commit();
                            workerCompleted = true;
                            return null;
                        } catch (PSQLException ex) {
                            connB.rollback();
                            workerCompleted = true;
                            return ex;
                        } finally {
                            if (!workerCompleted) {
                                connB.rollback();
                            }
                        }
                    }
                });

                assertTrue(workerStarted.await(5, TimeUnit.SECONDS), "Second connection did not start in time");
                waitForBackendLock(observer, workerBackendPid.get(), Duration.ofSeconds(5));

                // Commit winner; blocked second connection immediately wakes and hits unique constraint 23505
                connA.commit();
                winnerCommitted = true;

                PSQLException loserEx = workerResult.get(5, TimeUnit.SECONDS);
                assertNotNull(loserEx, "Expected second conflicting transaction to fail");
                assertEquals("23505", loserEx.getSQLState());
                assertNotNull(loserEx.getServerErrorMessage());
                assertEquals(expectedConstraint, loserEx.getServerErrorMessage().getConstraint());
            } finally {
                if (!winnerCommitted) {
                    try {
                        connA.rollback();
                    } catch (SQLException ignored) {
                        // Preserve original test failure if connA rollback fails during cleanup.
                    }
                }
                connA.setAutoCommit(true);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static void waitForBackendLock(Connection observer, int backendPid, Duration timeout)
            throws SQLException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        String sql = "SELECT wait_event_type FROM pg_stat_activity WHERE pid = ?";
        while (System.nanoTime() < deadlineNanos) {
            try (PreparedStatement ps = observer.prepareStatement(sql)) {
                ps.setInt(1, backendPid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && "Lock".equals(rs.getString(1))) {
                        return;
                    }
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("Timed out waiting for backend pid " + backendPid + " to block on unique index lock");
    }

    // --- Helpers ---

    @FunctionalInterface
    private interface SqlAction {
        void run(Connection conn) throws SQLException;
    }

    private static void expectConstraintViolation(Connection conn,
                                                  String expectedSqlState,
                                                  String expectedConstraint,
                                                  SqlAction action) throws SQLException {
        PSQLException ex = expectSqlState(conn, expectedSqlState, action);
        assertNotNull(ex.getServerErrorMessage());
        assertEquals(expectedConstraint, ex.getServerErrorMessage().getConstraint());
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
            if (thrown instanceof PSQLException psqlEx) {
                return psqlEx;
            }
            throw new AssertionError("Expected PSQLException, got " + thrown.getClass().getName(), thrown);
        } finally {
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    private static void insertUser(Connection conn, UUID userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO users (user_id, email, password_hash) VALUES (?, ?, ?)")) {
            ps.setObject(1, userId);
            ps.setString(2, "u-" + userId + "@example.com");
            ps.setString(3, DUMMY_HASH);
            ps.executeUpdate();
        }
    }

    private static void insertFile(Connection conn,
                                   UUID fileId,
                                   UUID ownerUserId,
                                   String displayName,
                                   String fileState,
                                   Instant deletedAt,
                                   Instant purgeAfter) throws SQLException {
        String sql = "INSERT INTO files (file_id, owner_user_id, display_name, file_state, deleted_at, purge_after) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, fileId);
            ps.setObject(2, ownerUserId);
            ps.setString(3, displayName);
            ps.setString(4, fileState);
            ps.setTimestamp(5, deletedAt == null ? null : Timestamp.from(deletedAt));
            ps.setTimestamp(6, purgeAfter == null ? null : Timestamp.from(purgeAfter));
            ps.executeUpdate();
        }
    }

    private static void insertVersion(Connection conn,
                                      UUID versionId,
                                      UUID fileId,
                                      UUID ownerUserId,
                                      int versionNumber,
                                      String objectKey,
                                      long sizeBytes,
                                      String contentType,
                                      String sha256Hex,
                                      String versionState,
                                      long fencingToken,
                                      Instant purgedAt) throws SQLException {
        String sql = "INSERT INTO file_versions (" +
                "version_id, file_id, owner_user_id, version_number, object_key, size_bytes, " +
                "content_type, sha256_hex, version_state, fencing_token, purged_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, versionId);
            ps.setObject(2, fileId);
            ps.setObject(3, ownerUserId);
            ps.setInt(4, versionNumber);
            ps.setString(5, objectKey);
            ps.setLong(6, sizeBytes);
            ps.setString(7, contentType);
            ps.setString(8, sha256Hex);
            ps.setString(9, versionState);
            ps.setLong(10, fencingToken);
            ps.setTimestamp(11, purgedAt == null ? null : Timestamp.from(purgedAt));
            ps.executeUpdate();
        }
    }

    private static void updateVersionState(Connection conn, UUID versionId, String newState) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE file_versions SET version_state = ? WHERE version_id = ?")) {
            ps.setString(1, newState);
            ps.setObject(2, versionId);
            ps.executeUpdate();
        }
    }

    private static String fetchVersionState(Connection conn, UUID versionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT version_state FROM file_versions WHERE version_id = ?")) {
            ps.setObject(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static String fetchObjectKey(Connection conn, UUID versionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT object_key FROM file_versions WHERE version_id = ?")) {
            ps.setObject(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static int countActiveVersions(Connection conn, UUID fileId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'")) {
            ps.setObject(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static Set<String> findExistingTables(Connection conn, Set<String> names) throws SQLException {
        Set<String> found = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT table_name FROM information_schema.tables " +
                        "WHERE table_schema = 'public' AND table_name = ANY (?)")) {
            ps.setArray(1, conn.createArrayOf("text", names.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
        }
        return found;
    }

    private static Set<String> findExistingConstraints(Connection conn, Set<String> names) throws SQLException {
        Set<String> found = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT c.conname FROM pg_constraint c " +
                        "JOIN pg_namespace n ON n.oid = c.connamespace " +
                        "WHERE n.nspname = 'public' AND c.conname = ANY (?)")) {
            ps.setArray(1, conn.createArrayOf("text", names.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
        }
        return found;
    }

    private static Set<String> findExistingIndexes(Connection conn, Set<String> names) throws SQLException {
        Set<String> found = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT indexname FROM pg_indexes " +
                        "WHERE schemaname = 'public' AND indexname = ANY (?)")) {
            ps.setArray(1, conn.createArrayOf("text", names.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
        }
        return found;
    }

    private static String uniqueKey() {
        return "objects/" + UUID.randomUUID();
    }

    private static Instant nowMicros() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
