package com.objectstorage;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
import java.util.HashSet;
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
 * Real PostgreSQL 17 integration tests verifying Flyway V5 (share_links, background_jobs)
 * constraints, composite ownership FKs, partial indexes, sharing eligibility query semantics,
 * and deterministic concurrency demonstrations (FOR UPDATE SKIP LOCKED, lease recovery,
 * transactional outbox-style job creation, retry scheduling, and active job deduplication).
 *
 * Zero Thread.sleep, zero H2, zero mocks.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class SharingAndJobsMigrationIntegrationTest {

    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$test-placeholder-hash";
    private static final String SHA256_A = "a".repeat(64);
    private static final String SHA256_B = "b".repeat(64);

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    // --- A. Migration verification ---

    @Test
    void shouldApplyAndValidateV1ThroughV5WithAll12PlannedTables() throws Exception {
        assertDoesNotThrow(flyway::validate);

        for (String version : Set.of("1", "2", "3", "4", "5")) {
            MigrationInfo info = Arrays.stream(flyway.info().all())
                    .filter(m -> m.getVersion() != null && version.equals(m.getVersion().getVersion()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Flyway V" + version + " migration record not found"));
            assertEquals(MigrationState.SUCCESS, info.getState());
        }
        assertEquals(0, flyway.info().pending().length);
        assertFalse(Arrays.stream(flyway.info().all()).anyMatch(m -> m.getState() == MigrationState.FAILED));

        try (Connection conn = dataSource.getConnection()) {
            // Assert all 12 currently planned tables exist without forbidding future V6+ tables
            Set<String> expectedTables = Set.of(
                    "users", "recovery_tokens", "storage_quotas",
                    "spring_session", "spring_session_attributes",
                    "files", "file_versions",
                    "upload_sessions", "upload_parts", "quota_reservations",
                    "share_links", "background_jobs"
            );
            assertEquals(expectedTables, findExistingTables(conn, expectedTables));

            Set<String> expectedConstraints = Set.of(
                    "pk_share_links", "uq_share_links_token_hash",
                    "fk_share_links_owner", "fk_share_links_version_owner",
                    "chk_share_links_token_hash_sha256", "chk_share_links_expiry",
                    "chk_share_links_revoked_at",
                    "pk_background_jobs", "chk_background_jobs_type",
                    "chk_background_jobs_target_type", "chk_background_jobs_payload_object",
                    "chk_background_jobs_state", "chk_background_jobs_fencing_non_negative",
                    "chk_background_jobs_attempts", "chk_background_jobs_pending_has_attempts",
                    "chk_background_jobs_lease_state",
                    "chk_background_jobs_last_error_length", "chk_background_jobs_timestamps"
            );
            assertEquals(expectedConstraints, findExistingConstraints(conn, expectedConstraints));

            Set<String> expectedIndexes = Set.of(
                    "idx_share_links_owner_created_at",
                    "idx_share_links_active_version_id",
                    "idx_share_links_active_expires_at",
                    "uq_background_jobs_active_target_type",
                    "idx_background_jobs_pending_next_run_at",
                    "idx_background_jobs_claimed_lease_expires_at",
                    "idx_background_jobs_terminal_updated_at"
            );
            assertEquals(expectedIndexes, findExistingIndexes(conn, expectedIndexes));
        }
    }

    // --- B. Sharing link tests ---

    @Test
    void shouldPersistShareLinksEnforceOwnershipAndKeepVersionPinned() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID v1 = UUID.randomUUID();
        UUID v2 = UUID.randomUUID();
        UUID link1 = UUID.randomUUID();
        UUID link2 = UUID.randomUUID();
        String hash1 = randomSha256Hex();
        String hash2 = randomSha256Hex();
        Instant now = nowMicros();
        Instant expires1h = now.plus(1, ChronoUnit.HOURS);
        Instant expires7d = now.plus(7, ChronoUnit.DAYS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice, "ACTIVE", null, null);
            insertUser(conn, bob, "ACTIVE", null, null);
            insertFile(conn, fileId, alice, "shared.pdf", "ACTIVE", null, null);
            insertVersion(conn, v1, fileId, alice, 1, uniqueKey(), 1024L, SHA256_A, "ACTIVE");

            // Multiple legitimate sharing links for the same version (1h and 7d)
            insertShareLink(conn, link1, alice, v1, hash1, now, expires1h, null);
            insertShareLink(conn, link2, alice, v1, hash2, now, expires7d, null);

            // Duplicate token digest rejected
            expectConstraintViolation(conn, "23505", "uq_share_links_token_hash",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, v1, hash1, now, expires1h, null));

            // Unknown owner / unknown version / cross-user version rejected
            expectConstraintViolation(conn, "23503", "fk_share_links_owner",
                    c -> insertShareLink(c, UUID.randomUUID(), UUID.randomUUID(), v1, randomSha256Hex(), now, expires1h, null));
            expectConstraintViolation(conn, "23503", "fk_share_links_version_owner",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, UUID.randomUUID(), randomSha256Hex(), now, expires1h, null));
            expectConstraintViolation(conn, "23503", "fk_share_links_version_owner",
                    c -> insertShareLink(c, UUID.randomUUID(), bob, v1, randomSha256Hex(), now, expires1h, null));

            // Invalid expiration ordering and revocation ordering
            expectConstraintViolation(conn, "23514", "chk_share_links_expiry",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, v1, randomSha256Hex(), now, now, null));
            expectConstraintViolation(conn, "23514", "chk_share_links_revoked_at",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, v1, randomSha256Hex(), now, expires1h,
                            now.minusSeconds(1)));

            // Required null fields rejected
            expectSqlState(conn, "23502",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, v1, null, now, expires1h, null));
            expectSqlState(conn, "23502",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, null, randomSha256Hex(), now, expires1h, null));

            // Referenced version cannot be deleted while share_links reference it
            expectConstraintViolation(conn, "23503", "fk_share_links_version_owner", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM file_versions WHERE version_id = ?")) {
                    ps.setObject(1, v1);
                    ps.executeUpdate();
                }
            });

            // Activating V2 leaves existing link pinned to immutable V1
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE file_versions SET version_state = 'SUPERSEDED' WHERE version_id = ?")) {
                ps.setObject(1, v1);
                ps.executeUpdate();
            }
            insertVersion(conn, v2, fileId, alice, 2, uniqueKey(), 2048L, SHA256_B, "ACTIVE");

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT file_version_id FROM share_links WHERE share_link_id = ?")) {
                ps.setObject(1, link1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(v1, rs.getObject(1, UUID.class));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "short",
            "not-hex",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "gggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggg"
    })
    void shouldRejectInvalidShareTokenDigestFormat(String badDigest) throws Exception {
        UUID alice = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID v1 = UUID.randomUUID();
        Instant now = nowMicros();

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice, "ACTIVE", null, null);
            insertFile(conn, fileId, alice, "dig.pdf", "ACTIVE", null, null);
            insertVersion(conn, v1, fileId, alice, 1, uniqueKey(), 100L, SHA256_A, "ACTIVE");

            expectConstraintViolation(conn, "23514", "chk_share_links_token_hash_sha256",
                    c -> insertShareLink(c, UUID.randomUUID(), alice, v1, badDigest,
                            now, now.plus(24, ChronoUnit.HOURS), null));
        }
    }

    // --- C. Sharing eligibility query semantics demonstration ---

    /**
     * Demonstrates future application sharing-eligibility query rules (not REST authorization yet).
     */
    @Test
    void shouldDemonstrateSharingEligibilityQuerySemantics() throws Exception {
        UUID activeOwner = UUID.randomUUID();
        UUID disabledOwner = UUID.randomUUID();
        UUID activeFile = UUID.randomUUID();
        UUID deletedFile = UUID.randomUUID();
        UUID disabledFile = UUID.randomUUID();
        UUID vActive = UUID.randomUUID();
        UUID vSuperseded = UUID.randomUUID();
        UUID vPendingCleanup = UUID.randomUUID();
        UUID vDeletedFile = UUID.randomUUID();
        UUID vDisabledOwner = UUID.randomUUID();

        String tokActive = randomSha256Hex();
        String tokSuperseded = randomSha256Hex();
        String tokExpired = randomSha256Hex();
        String tokRevoked = randomSha256Hex();
        String tokSoftDeleted = randomSha256Hex();
        String tokPendingCleanup = randomSha256Hex();
        String tokDisabledOwner = randomSha256Hex();

        Instant now = nowMicros();
        Instant created = now.minus(2, ChronoUnit.HOURS);
        Instant future = now.plus(1, ChronoUnit.DAYS);
        Instant past = now.minus(1, ChronoUnit.MINUTES);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, activeOwner, "ACTIVE", null, null);
            insertUser(conn, disabledOwner, "DISABLED", created, future);

            insertFile(conn, activeFile, activeOwner, "ok.pdf", "ACTIVE", null, null);
            insertFile(conn, deletedFile, activeOwner, "trash.pdf", "SOFT_DELETED", created, future);
            insertFile(conn, disabledFile, disabledOwner, "dis.pdf", "ACTIVE", null, null);

            insertVersion(conn, vActive, activeFile, activeOwner, 2, uniqueKey(), 100L, SHA256_B, "ACTIVE");
            insertVersion(conn, vSuperseded, activeFile, activeOwner, 1, uniqueKey(), 100L, SHA256_A, "SUPERSEDED");
            insertVersion(conn, vPendingCleanup, activeFile, activeOwner, 3, uniqueKey(), 100L, SHA256_A, "PENDING_CLEANUP");
            insertVersion(conn, vDeletedFile, deletedFile, activeOwner, 1, uniqueKey(), 100L, SHA256_A, "ACTIVE");
            insertVersion(conn, vDisabledOwner, disabledFile, disabledOwner, 1, uniqueKey(), 100L, SHA256_A, "ACTIVE");

            insertShareLink(conn, UUID.randomUUID(), activeOwner, vActive, tokActive, created, future, null);
            insertShareLink(conn, UUID.randomUUID(), activeOwner, vSuperseded, tokSuperseded, created, future, null);
            insertShareLink(conn, UUID.randomUUID(), activeOwner, vActive, tokExpired, created, past, null);
            insertShareLink(conn, UUID.randomUUID(), activeOwner, vActive, tokRevoked, created, future, now);
            insertShareLink(conn, UUID.randomUUID(), activeOwner, vDeletedFile, tokSoftDeleted, created, future, null);
            insertShareLink(conn, UUID.randomUUID(), activeOwner, vPendingCleanup, tokPendingCleanup, created, future, null);
            insertShareLink(conn, UUID.randomUUID(), disabledOwner, vDisabledOwner, tokDisabledOwner, created, future, null);

            // Eligible links
            assertTrue(isShareEligible(conn, tokActive, now));
            assertTrue(isShareEligible(conn, tokSuperseded, now)); // retained SUPERSEDED remains valid

            // Ineligible links
            assertFalse(isShareEligible(conn, tokExpired, now));
            assertFalse(isShareEligible(conn, tokRevoked, now));
            assertFalse(isShareEligible(conn, tokSoftDeleted, now));
            assertFalse(isShareEligible(conn, tokPendingCleanup, now));
            assertFalse(isShareEligible(conn, tokDisabledOwner, now));

            // Restoring a soft-deleted file does NOT reactivate previously revoked links
            UUID revokedOnDeleted = UUID.randomUUID();
            String tokRevokedOnDeleted = randomSha256Hex();
            insertShareLink(conn, revokedOnDeleted, activeOwner, vDeletedFile, tokRevokedOnDeleted, created, future, created);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE files SET file_state = 'ACTIVE', deleted_at = NULL, purge_after = NULL WHERE file_id = ?")) {
                ps.setObject(1, deletedFile);
                ps.executeUpdate();
            }
            assertFalse(isShareEligible(conn, tokRevokedOnDeleted, now));
        }
    }

    // --- D. Background job tests ---

    @Test
    void shouldPersistValidJobsEnforceConstraintsAndDeduplicateOnlyActiveJobs() throws Exception {
        UUID targetId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = nowMicros();

        try (Connection conn = dataSource.getConnection()) {
            // Default creation
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO background_jobs (job_id, job_type, target_type, target_id) " +
                            "VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?)")) {
                ps.setObject(1, jobId);
                ps.setObject(2, targetId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload::text, job_state, fencing_token, attempts, max_attempts, lease_expires_at " +
                            "FROM background_jobs WHERE job_id = ?")) {
                ps.setObject(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("{}", rs.getString(1));
                    assertEquals("PENDING", rs.getString(2));
                    assertEquals(0L, rs.getLong(3));
                    assertEquals(0, rs.getInt(4));
                    assertEquals(3, rs.getInt(5));
                    assertNull(rs.getTimestamp(6));
                }
            }

            // Different job_type for the same target is allowed
            insertJob(conn, UUID.randomUUID(), "SHARE_REVOCATION", "FILE_VERSION", targetId,
                    "{}", "PENDING", 0L, null, 0, 3, now, now);

            // Duplicate active job of the same (job_type, target_type, target_id) rejected
            expectConstraintViolation(conn, "23505", "uq_background_jobs_active_target_type",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", targetId,
                            "{}", "PENDING", 0L, null, 0, 3, now, now));

            // After completion (SUCCEEDED), a legitimate future job for the same target succeeds
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'SUCCEEDED', updated_at = ? WHERE job_id = ?")) {
                ps.setTimestamp(1, Timestamp.from(now.plusSeconds(1)));
                ps.setObject(2, jobId);
                ps.executeUpdate();
            }
            insertJob(conn, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", targetId,
                    "{\"reason\":\"recheck\"}", "PENDING", 0L, null, 0, 3, now, now);

            // Constraint checks on a fresh target
            UUID t2 = UUID.randomUUID();
            expectConstraintViolation(conn, "23514", "chk_background_jobs_type",
                    c -> insertJob(c, UUID.randomUUID(), "SEND_MARKETING_EMAIL", "USER", t2,
                            "{}", "PENDING", 0L, null, 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_target_type",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "BUCKET", t2,
                            "{}", "PENDING", 0L, null, 0, 3, now, now));
            // Alphabetical CHECK: chk_background_jobs_lease_state fires before chk_background_jobs_state
            expectConstraintViolation(conn, "23514", "chk_background_jobs_lease_state",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "RUNNING", 0L, null, 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_lease_state",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "CLAIMED", 1L, null, 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_lease_state",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "SUCCEEDED", 1L, now.plusSeconds(60), 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_attempts",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "PENDING", 0L, null, -1, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_attempts",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "PENDING", 0L, null, 4, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_attempts",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "PENDING", 0L, null, 0, 0, now, now));
            // Exhausted job cannot sit in PENDING, while CLAIMED final attempt remains allowed
            expectConstraintViolation(conn, "23514", "chk_background_jobs_pending_has_attempts",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "PENDING", 3L, null, 3, 3, now, now));
            insertJob(conn, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                    "{}", "CLAIMED", 3L, now.plusSeconds(60), 3, 3, now, now);
            expectConstraintViolation(conn, "23514", "chk_background_jobs_fencing_non_negative",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "{}", "PENDING", -1L, null, 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_payload_object",
                    c -> insertJob(c, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", t2,
                            "[1,2,3]", "PENDING", 0L, null, 0, 3, now, now));
            expectConstraintViolation(conn, "23514", "chk_background_jobs_timestamps", c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO background_jobs (job_id, job_type, target_type, target_id, created_at, updated_at) " +
                                "VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, ?, ?)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, t2);
                    ps.setTimestamp(3, Timestamp.from(now));
                    ps.setTimestamp(4, Timestamp.from(now.minusSeconds(1)));
                    ps.executeUpdate();
                }
            });
        }
    }

    // --- E. Concurrency & reliability demonstrations ---

    /**
     * Deterministic two-transaction FOR UPDATE SKIP LOCKED claiming demonstration.
     */
    @Test
    void shouldSkipLockedJobsAndReturnEmptyWhenAllDueJobsAreLocked() throws Exception {
        UUID job1 = UUID.randomUUID();
        UUID job2 = UUID.randomUUID();
        UUID futureJob = UUID.randomUUID();
        // Use distinct far-past anchor timestamps so unrelated jobs from other tests never interfere
        Instant base = Instant.parse("2020-01-01T00:00:00Z");
        Instant now = Instant.parse("2020-01-02T00:00:00Z");
        Instant future = Instant.parse("2020-01-03T00:00:00Z");

        try (Connection setup = dataSource.getConnection()) {
            insertJob(setup, job1, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "PENDING", 0L, null, 0, 3, base.plusSeconds(1), base);
            insertJob(setup, job2, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "PENDING", 0L, null, 0, 3, base.plusSeconds(2), base);
            insertJob(setup, futureJob, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "PENDING", 0L, null, 0, 3, future, base);
        }

        try (Connection txA = dataSource.getConnection();
             Connection txB = dataSource.getConnection()) {
            txA.setAutoCommit(false);
            txB.setAutoCommit(false);
            boolean aCommitted = false;
            boolean bCommitted = false;
            try {
                UUID claimedA1 = claimNextDueJob(txA, now, now.plusSeconds(300),
                        Set.of(job1, job2, futureJob));
                assertEquals(job1, claimedA1);

                // Tx B skips locked job1 and claims job2 immediately
                UUID claimedB = claimNextDueJob(txB, now, now.plusSeconds(300),
                        Set.of(job1, job2, futureJob));
                assertEquals(job2, claimedB);

                // All due jobs in this set are now locked -> third claim returns null (skips futureJob!)
                assertNull(claimNextDueJob(txB, now, now.plusSeconds(300), Set.of(job1, job2, futureJob)));

                txA.commit();
                aCommitted = true;
                txB.commit();
                bCommitted = true;
            } finally {
                if (!aCommitted) {
                    txA.rollback();
                }
                if (!bCommitted) {
                    txB.rollback();
                }
                txA.setAutoCommit(true);
                txB.setAutoCommit(true);
            }
        }

        try (Connection verify = dataSource.getConnection()) {
            assertEquals("CLAIMED", fetchJobState(verify, job1));
            assertEquals("CLAIMED", fetchJobState(verify, job2));
            assertEquals("PENDING", fetchJobState(verify, futureJob));
        }
    }

    @Test
    void shouldRecoverExpiredLeaseAndRejectStaleWorkerCompletion() throws Exception {
        UUID recoverableJobId = UUID.randomUUID();
        UUID exhaustedCrashJobId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant createdAt = now.minus(10, ChronoUnit.MINUTES);
        String recoverSql = "UPDATE background_jobs " +
                "SET fencing_token = fencing_token + 1, attempts = attempts + 1, " +
                "    lease_expires_at = ?, updated_at = ? " +
                "WHERE job_id = ? AND job_state = 'CLAIMED' " +
                "  AND lease_expires_at < ? AND attempts < max_attempts";

        try (Connection conn = dataSource.getConnection()) {
            // Job A: active lease held by original worker (attempts = 1 of 3, fencing_token = 1)
            insertJob(conn, recoverableJobId, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "CLAIMED", 1L, now.plus(5, ChronoUnit.MINUTES), 1, 3, createdAt, createdAt);

            // 1. Recovery cannot steal an active lease
            try (PreparedStatement ps = conn.prepareStatement(recoverSql)) {
                ps.setTimestamp(1, Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
                ps.setTimestamp(2, Timestamp.from(now));
                ps.setObject(3, recoverableJobId);
                ps.setTimestamp(4, Timestamp.from(now));
                assertEquals(0, ps.executeUpdate());
            }

            // 2. Expire lease and recover for attempt 2 (token 1 -> 2, attempts 1 -> 2)
            expireJobLease(conn, recoverableJobId, now.minus(1, ChronoUnit.MINUTES));
            try (PreparedStatement ps = conn.prepareStatement(recoverSql)) {
                ps.setTimestamp(1, Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
                ps.setTimestamp(2, Timestamp.from(now));
                ps.setObject(3, recoverableJobId);
                ps.setTimestamp(4, Timestamp.from(now));
                assertEquals(1, ps.executeUpdate());
            }

            // 3. Stale worker (token = 1) cannot complete
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = 1")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setObject(2, recoverableJobId);
                assertEquals(0, ps.executeUpdate());
            }

            // 4. Current worker (token = 2) completes cleanly and clears lease
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = 2")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setObject(2, recoverableJobId);
                assertEquals(1, ps.executeUpdate());
            }

            // Job B: repeated crashes consume max_attempts (3) and cannot bypass the budget
            insertJob(conn, exhaustedCrashJobId, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "CLAIMED", 1L, now.minus(1, ChronoUnit.MINUTES), 1, 3, createdAt, createdAt);

            // Recovery starts attempt 2 (attempts 1 -> 2, token 1 -> 2) and attempt 3 (2 -> 3, token 2 -> 3)
            for (int step = 0; step < 2; step++) {
                expireJobLease(conn, exhaustedCrashJobId, now.minus(1, ChronoUnit.MINUTES));
                try (PreparedStatement ps = conn.prepareStatement(recoverSql)) {
                    ps.setTimestamp(1, Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
                    ps.setTimestamp(2, Timestamp.from(now));
                    ps.setObject(3, exhaustedCrashJobId);
                    ps.setTimestamp(4, Timestamp.from(now));
                    assertEquals(1, ps.executeUpdate());
                }
            }

            // Crash on final attempt (attempts == max_attempts == 3): execution recovery MUST return 0 rows
            expireJobLease(conn, exhaustedCrashJobId, now.minus(1, ChronoUnit.MINUTES));
            try (PreparedStatement ps = conn.prepareStatement(recoverSql)) {
                ps.setTimestamp(1, Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
                ps.setTimestamp(2, Timestamp.from(now));
                ps.setObject(3, exhaustedCrashJobId);
                ps.setTimestamp(4, Timestamp.from(now));
                assertEquals(0, ps.executeUpdate(), "Recovery must not bypass max_attempts");
            }

            // Exhausted terminal path marks FAILED and clears lease (distinct from starting another execution;
            // reconciliation-only inspection reads target state separately without incrementing attempts)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'FAILED', lease_expires_at = NULL, " +
                            "fencing_token = fencing_token + 1, " +
                            "last_error = 'Lease expired on final attempt', updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND lease_expires_at < ? " +
                            "  AND attempts >= max_attempts")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setObject(2, exhaustedCrashJobId);
                ps.setTimestamp(3, Timestamp.from(now));
                assertEquals(1, ps.executeUpdate());
            }
        }

        // Verify final states independently on a fresh connection
        try (Connection verify = dataSource.getConnection()) {
            assertJobState(verify, recoverableJobId, "SUCCEEDED", 2, 2L, false);
            assertJobState(verify, exhaustedCrashJobId, "FAILED", 3, 4L, false);
        }
    }

    private static void expireJobLease(Connection conn, UUID jobId, Instant expiredAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE background_jobs SET lease_expires_at = ? WHERE job_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(expiredAt));
            ps.setObject(2, jobId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    @Test
    void shouldKeepBusinessStateAndCleanupJobAtomicOnRollbackAndCommit() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = nowMicros();

        try (Connection setup = dataSource.getConnection()) {
            insertUser(setup, ownerId, "ACTIVE", null, null);
            insertFile(setup, fileId, ownerId, "atomic.pdf", "ACTIVE", null, null);
            insertVersion(setup, versionId, fileId, ownerId, 1, uniqueKey(), 100L, SHA256_A, "SUPERSEDED");
        }

        // Failure case: rollback preserves SUPERSEDED and removes cleanup job
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            boolean rolledBack = false;
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE file_versions SET version_state = 'PENDING_CLEANUP' WHERE version_id = ?")) {
                    ps.setObject(1, versionId);
                    assertEquals(1, ps.executeUpdate());
                }
                insertJob(conn, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", versionId,
                        "{}", "PENDING", 0L, null, 0, 3, now, now);

                // Deliberate duplicate job violation aborts transaction
                PSQLException thrown = assertThrows(PSQLException.class,
                        () -> insertJob(conn, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", versionId,
                                "{}", "PENDING", 0L, null, 0, 3, now, now));
                assertEquals("23505", thrown.getSQLState());
                assertNotNull(thrown.getServerErrorMessage());
                assertEquals("uq_background_jobs_active_target_type", thrown.getServerErrorMessage().getConstraint());

                conn.rollback();
                rolledBack = true;
            } finally {
                if (!rolledBack) {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
        }
        try (Connection verify = dataSource.getConnection()) {
            assertEquals("SUPERSEDED", fetchVersionState(verify, versionId));
            assertEquals(0, countJobsForTarget(verify, versionId));
        }

        // Success case: both changes commit together
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            boolean committed = false;
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE file_versions SET version_state = 'PENDING_CLEANUP' WHERE version_id = ?")) {
                    ps.setObject(1, versionId);
                    assertEquals(1, ps.executeUpdate());
                }
                insertJob(conn, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", versionId,
                        "{}", "PENDING", 0L, null, 0, 3, now, now);
                conn.commit();
                committed = true;
            } finally {
                if (!committed) {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
        }
        try (Connection verify = dataSource.getConnection()) {
            assertEquals("PENDING_CLEANUP", fetchVersionState(verify, versionId));
            assertEquals(1, countJobsForTarget(verify, versionId));
        }
    }

    @Test
    void shouldRunFullRetryLifecycleAndRecoverFinalAttemptCrash() throws Exception {
        UUID retryJobId = UUID.randomUUID();
        UUID crashJobId = UUID.randomUUID();
        UUID succeededJobId = UUID.randomUUID();
        Instant created = Instant.parse("2021-02-01T00:00:00Z");
        Instant t0 = Instant.parse("2021-02-01T00:01:00Z");
        Instant tRetry1 = t0.plusSeconds(60);
        Instant tRetry2 = tRetry1.plusSeconds(120);
        Set<UUID> scope = Set.of(retryJobId, succeededJobId);

        try (Connection conn = dataSource.getConnection()) {
            insertJob(conn, retryJobId, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "PENDING", 0L, null, 0, 3, created, created);
            insertJob(conn, succeededJobId, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "SUCCEEDED", 1L, null, 1, 3, created, created);

            // Attempt 1 claimed in its own short transaction (lock released before simulated work)
            assertEquals(retryJobId, claimInShortTransaction(dataSource, t0, t0.plusSeconds(300), scope));
            assertJobState(conn, retryJobId, "CLAIMED", 1, 1L, true);

            // Retryable failure #1 returns job to PENDING (attempts stays 1, lease cleared, backoff scheduled)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'PENDING', lease_expires_at = NULL, " +
                            "next_run_at = ?, last_error = 'Transient timeout #1', updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = 1 AND attempts < max_attempts")) {
                ps.setTimestamp(1, Timestamp.from(tRetry1));
                ps.setTimestamp(2, Timestamp.from(t0));
                ps.setObject(3, retryJobId);
                assertEquals(1, ps.executeUpdate());
            }

            // Future retry job cannot be claimed early; SUCCEEDED job cannot be reclaimed
            assertNull(claimInShortTransaction(dataSource, t0.plusSeconds(30), t0.plusSeconds(330), scope));

            // Attempt 2 claimed once due in a short transaction: attempts 1 -> 2, fencing_token 1 -> 2
            assertEquals(retryJobId, claimInShortTransaction(dataSource, tRetry1, tRetry1.plusSeconds(300), scope));
            assertJobState(conn, retryJobId, "CLAIMED", 2, 2L, true);

            // Retryable failure #2 returns job to PENDING for final attempt (attempts = 2 < 3)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'PENDING', lease_expires_at = NULL, " +
                            "next_run_at = ?, last_error = 'Transient timeout #2', updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = 2 AND attempts < max_attempts")) {
                ps.setTimestamp(1, Timestamp.from(tRetry2));
                ps.setTimestamp(2, Timestamp.from(tRetry1));
                ps.setObject(3, retryJobId);
                assertEquals(1, ps.executeUpdate());
            }

            // Final permitted attempt (Attempt 3) claimed in a short transaction: attempts 2 -> 3, token 2 -> 3
            assertEquals(retryJobId, claimInShortTransaction(dataSource, tRetry2, tRetry2.plusSeconds(300), scope));
            assertJobState(conn, retryJobId, "CLAIMED", 3, 3L, true);

            // Failure on final attempt (attempts == max_attempts) transitions to FAILED (never PENDING)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'FAILED', lease_expires_at = NULL, " +
                            "last_error = 'Exhausted after attempt 3', updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = 3 AND attempts >= max_attempts")) {
                ps.setTimestamp(1, Timestamp.from(tRetry2));
                ps.setObject(2, retryJobId);
                assertEquals(1, ps.executeUpdate());
            }

            // Neither exhausted FAILED nor SUCCEEDED jobs can be reclaimed
            assertNull(claimInShortTransaction(dataSource, tRetry2.plusSeconds(600), tRetry2.plusSeconds(900), scope));

            // Worker crash during final attempt: CLAIMED with attempts = 3 = max_attempts and expired lease
            insertJob(conn, crashJobId, "OBJECT_CLEANUP", "FILE_VERSION", UUID.randomUUID(),
                    "{}", "CLAIMED", 3L, tRetry2.minusSeconds(10), 3, 3, created, created);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE background_jobs SET job_state = 'FAILED', lease_expires_at = NULL, " +
                            "fencing_token = fencing_token + 1, " +
                            "last_error = 'Lease expired on final attempt', updated_at = ? " +
                            "WHERE job_id = ? AND job_state = 'CLAIMED' AND lease_expires_at < ? " +
                            "AND attempts >= max_attempts")) {
                ps.setTimestamp(1, Timestamp.from(tRetry2));
                ps.setObject(2, crashJobId);
                ps.setTimestamp(3, Timestamp.from(tRetry2));
                assertEquals(1, ps.executeUpdate());
            }

            // Crashed final-attempt job cannot be reclaimed again
            assertNull(claimInShortTransaction(dataSource, tRetry2.plusSeconds(600), tRetry2.plusSeconds(900), Set.of(crashJobId)));
        }

        // Verify final states independently on a fresh connection
        try (Connection verify = dataSource.getConnection()) {
            assertJobState(verify, retryJobId, "FAILED", 3, 3L, false);
            assertJobState(verify, crashJobId, "FAILED", 3, 4L, false);
            assertJobState(verify, succeededJobId, "SUCCEEDED", 1, 1L, false);
        }
    }

    private static void assertJobState(Connection conn, UUID jobId, String expectedState,
                                       int expectedAttempts, long expectedToken,
                                       boolean expectLease) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT job_state, attempts, fencing_token, lease_expires_at FROM background_jobs WHERE job_id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(expectedState, rs.getString("job_state"));
                assertEquals(expectedAttempts, rs.getInt("attempts"));
                assertEquals(expectedToken, rs.getLong("fencing_token"));
                if (expectLease) {
                    assertNotNull(rs.getTimestamp("lease_expires_at"));
                } else {
                    assertNull(rs.getTimestamp("lease_expires_at"));
                }
            }
        }
    }

    @Test
    void shouldAllowExactlyOneConcurrentActiveJobPerTypeAndTarget() throws Exception {
        UUID targetId = UUID.randomUUID();
        Instant now = nowMicros();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicInteger workerPid = new AtomicInteger();

        try (Connection connA = dataSource.getConnection();
             Connection observer = dataSource.getConnection()) {
            connA.setAutoCommit(false);
            boolean winnerCommitted = false;
            try {
                insertJob(connA, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", targetId,
                        "{}", "PENDING", 0L, null, 0, 3, now, now);

                Future<PSQLException> workerResult = executor.submit(() -> {
                    try (Connection connB = dataSource.getConnection()) {
                        workerPid.set(connB.unwrap(PgConnection.class).getBackendPID());
                        connB.setAutoCommit(false);
                        boolean workerCompleted = false;
                        workerStarted.countDown();
                        try {
                            insertJob(connB, UUID.randomUUID(), "OBJECT_CLEANUP", "FILE_VERSION", targetId,
                                    "{}", "PENDING", 0L, null, 0, 3, now, now);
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

                assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
                waitForBackendLock(observer, workerPid.get(), Duration.ofSeconds(5));

                connA.commit();
                winnerCommitted = true;

                PSQLException loserEx = workerResult.get(5, TimeUnit.SECONDS);
                assertNotNull(loserEx);
                assertEquals("23505", loserEx.getSQLState());
                assertNotNull(loserEx.getServerErrorMessage());
                assertEquals("uq_background_jobs_active_target_type", loserEx.getServerErrorMessage().getConstraint());
            } finally {
                if (!winnerCommitted) {
                    connA.rollback();
                }
                connA.setAutoCommit(true);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        try (Connection verify = dataSource.getConnection()) {
            assertEquals(1, countJobsForTarget(verify, targetId));
        }
    }

    // --- Helpers ---

    private static UUID claimInShortTransaction(DataSource dataSource,
                                                Instant now,
                                                Instant leaseUntil,
                                                Set<UUID> scope) throws SQLException {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            boolean committed = false;
            try {
                UUID claimedId = claimNextDueJob(tx, now, leaseUntil, scope);
                tx.commit();
                committed = true;
                return claimedId;
            } finally {
                if (!committed) {
                    tx.rollback();
                }
                tx.setAutoCommit(true);
            }
        }
    }

    private static UUID claimNextDueJob(Connection conn, Instant now, Instant leaseUntil, Set<UUID> scope)
            throws SQLException {
        // SELECT ... FOR UPDATE SKIP LOCKED holds the row lock only within an active transaction.
        assertFalse(conn.getAutoCommit(), "claimNextDueJob requires an explicit transaction (autoCommit = false)");
        String selectSql = "SELECT job_id FROM background_jobs " +
                "WHERE job_id = ANY (?) AND job_state = 'PENDING' " +
                "AND attempts < max_attempts AND next_run_at <= ? " +
                "ORDER BY next_run_at, job_id " +
                "FOR UPDATE SKIP LOCKED LIMIT 1";
        UUID claimedId;
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setArray(1, conn.createArrayOf("uuid", scope.toArray()));
            ps.setTimestamp(2, Timestamp.from(now));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                claimedId = rs.getObject(1, UUID.class);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE background_jobs " +
                        "SET job_state = 'CLAIMED', attempts = attempts + 1, " +
                        "    fencing_token = fencing_token + 1, " +
                        "    lease_expires_at = ?, updated_at = ? " +
                        "WHERE job_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(leaseUntil));
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setObject(3, claimedId);
            assertEquals(1, ps.executeUpdate());
        }
        return claimedId;
    }

    private static boolean isShareEligible(Connection conn, String tokenHash, Instant now) throws SQLException {
        String sql = "SELECT 1 FROM share_links sl " +
                "JOIN users u ON u.user_id = sl.owner_user_id " +
                "JOIN file_versions fv ON fv.version_id = sl.file_version_id " +
                "JOIN files f ON f.file_id = fv.file_id " +
                "WHERE sl.token_hash = ? " +
                "  AND sl.revoked_at IS NULL " +
                "  AND sl.expires_at > ? " +
                "  AND u.account_status = 'ACTIVE' " +
                "  AND f.file_state = 'ACTIVE' " +
                "  AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tokenHash);
            ps.setTimestamp(2, Timestamp.from(now));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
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
        throw new AssertionError("Timed out waiting for backend pid " + backendPid + " to block on lock");
    }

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

    private static void insertUser(Connection conn, UUID userId, String status,
                                   Instant disabledAt, Instant purgeAfter) throws SQLException {
        String sql = "INSERT INTO users (user_id, email, password_hash, account_status, disabled_at, purge_after) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, userId);
            ps.setString(2, "u-" + userId + "@example.com");
            ps.setString(3, DUMMY_HASH);
            ps.setString(4, status);
            ps.setTimestamp(5, disabledAt == null ? null : Timestamp.from(disabledAt));
            ps.setTimestamp(6, purgeAfter == null ? null : Timestamp.from(purgeAfter));
            ps.executeUpdate();
        }
    }

    private static void insertFile(Connection conn, UUID fileId, UUID ownerUserId, String name,
                                   String state, Instant deletedAt, Instant purgeAfter) throws SQLException {
        String sql = "INSERT INTO files (file_id, owner_user_id, display_name, file_state, deleted_at, purge_after) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, fileId);
            ps.setObject(2, ownerUserId);
            ps.setString(3, name);
            ps.setString(4, state);
            ps.setTimestamp(5, deletedAt == null ? null : Timestamp.from(deletedAt));
            ps.setTimestamp(6, purgeAfter == null ? null : Timestamp.from(purgeAfter));
            ps.executeUpdate();
        }
    }

    private static void insertVersion(Connection conn, UUID versionId, UUID fileId, UUID ownerUserId,
                                      int versionNumber, String objectKey, long sizeBytes,
                                      String sha256Hex, String state) throws SQLException {
        String sql = "INSERT INTO file_versions (" +
                "version_id, file_id, owner_user_id, version_number, object_key, size_bytes, " +
                "content_type, sha256_hex, version_state) VALUES (?, ?, ?, ?, ?, ?, 'application/pdf', ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, versionId);
            ps.setObject(2, fileId);
            ps.setObject(3, ownerUserId);
            ps.setInt(4, versionNumber);
            ps.setString(5, objectKey);
            ps.setLong(6, sizeBytes);
            ps.setString(7, sha256Hex);
            ps.setString(8, state);
            ps.executeUpdate();
        }
    }

    private static void insertShareLink(Connection conn, UUID shareLinkId, UUID ownerUserId,
                                        UUID fileVersionId, String tokenHash,
                                        Instant createdAt, Instant expiresAt, Instant revokedAt) throws SQLException {
        String sql = "INSERT INTO share_links (" +
                "share_link_id, owner_user_id, file_version_id, token_hash, created_at, expires_at, revoked_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, shareLinkId);
            ps.setObject(2, ownerUserId);
            ps.setObject(3, fileVersionId);
            ps.setString(4, tokenHash);
            ps.setTimestamp(5, Timestamp.from(createdAt));
            ps.setTimestamp(6, Timestamp.from(expiresAt));
            ps.setTimestamp(7, revokedAt == null ? null : Timestamp.from(revokedAt));
            ps.executeUpdate();
        }
    }

    private static void insertJob(Connection conn, UUID jobId, String jobType, String targetType,
                                  UUID targetId, String payloadJson, String jobState,
                                  long fencingToken, Instant leaseExpiresAt, int attempts, int maxAttempts,
                                  Instant nextRunAt, Instant createdAt) throws SQLException {
        String sql = "INSERT INTO background_jobs (" +
                "job_id, job_type, target_type, target_id, payload, job_state, fencing_token, " +
                "lease_expires_at, attempts, max_attempts, next_run_at, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, jobId);
            ps.setString(2, jobType);
            ps.setString(3, targetType);
            ps.setObject(4, targetId);
            ps.setString(5, payloadJson);
            ps.setString(6, jobState);
            ps.setLong(7, fencingToken);
            ps.setTimestamp(8, leaseExpiresAt == null ? null : Timestamp.from(leaseExpiresAt));
            ps.setInt(9, attempts);
            ps.setInt(10, maxAttempts);
            ps.setTimestamp(11, Timestamp.from(nextRunAt));
            ps.setTimestamp(12, Timestamp.from(createdAt));
            ps.setTimestamp(13, Timestamp.from(createdAt));
            ps.executeUpdate();
        }
    }

    private static String fetchJobState(Connection conn, UUID jobId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT job_state FROM background_jobs WHERE job_id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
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

    private static int countJobsForTarget(Connection conn, UUID targetId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM background_jobs WHERE target_id = ?")) {
            ps.setObject(1, targetId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static Set<String> findExistingTables(Connection conn, Set<String> names) throws SQLException {
        Set<String> found = new HashSet<>();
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
        Set<String> found = new HashSet<>();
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
        Set<String> found = new HashSet<>();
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

    private static String randomSha256Hex() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").toLowerCase();
    }

    private static Instant nowMicros() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
