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
 * Real PostgreSQL 17 integration tests verifying Flyway V4 (upload_sessions, upload_parts,
 * quota_reservations) constraints, composite cross-user/cross-file FKs, partial indexes,
 * and deterministic concurrency / fencing demonstrations.
 *
 * Uses explicit rollback-on-error helpers and pg_stat_activity lock observation
 * (zero Thread.sleep, zero H2, zero mocks).
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class UploadsAndReservationsMigrationIntegrationTest {

    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$test-placeholder-hash";
    private static final String SHA256_A = "a".repeat(64);
    private static final String SHA256_B = "b".repeat(64);
    private static final String FINGERPRINT_A = "f".repeat(64);
    private static final long MIB = 1024L * 1024L;
    private static final long EIGHT_MIB = 8L * MIB;
    private static final long ONE_GIB = 1024L * MIB;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    // --- A. Migration verification ---

    @Test
    void shouldApplyAndValidateV1ThroughV4WithExpectedTablesConstraintsAndIndexes() throws Exception {
        assertDoesNotThrow(flyway::validate);

        for (String version : Set.of("1", "2", "3", "4")) {
            MigrationInfo info = Arrays.stream(flyway.info().all())
                    .filter(m -> m.getVersion() != null && version.equals(m.getVersion().getVersion()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Flyway V" + version + " migration record not found"));
            assertEquals(MigrationState.SUCCESS, info.getState());
        }
        assertEquals(0, flyway.info().pending().length);
        assertFalse(Arrays.stream(flyway.info().all()).anyMatch(m -> m.getState() == MigrationState.FAILED));

        try (Connection conn = dataSource.getConnection()) {
            Set<String> expectedTables = Set.of("upload_sessions", "upload_parts", "quota_reservations");
            assertEquals(expectedTables, findExistingTables(conn, expectedTables));

            Set<String> expectedConstraints = Set.of(
                    "pk_upload_sessions", "uq_upload_sessions_id_owner",
                    "uq_upload_sessions_object_key", "uq_upload_sessions_owner_idempotency_key",
                    "fk_upload_sessions_owner", "fk_upload_sessions_target_file_owner",
                    "fk_upload_sessions_target_version_owner", "fk_upload_sessions_target_version_file",
                    "chk_upload_sessions_version_requires_file", "chk_upload_sessions_completed_has_targets",
                    "chk_upload_sessions_duplicate_policy",
                    "chk_upload_sessions_new_version_requires_file", "chk_upload_sessions_provider_upload_id",
                    "chk_upload_sessions_object_key_present", "chk_upload_sessions_upload_mode",
                    "chk_upload_sessions_simple_no_provider_id", "chk_upload_sessions_expected_size_positive",
                    "chk_upload_sessions_part_size", "chk_upload_sessions_expected_sha256_format",
                    "chk_upload_sessions_declared_filename_present", "chk_upload_sessions_idempotency_key_present",
                    "chk_upload_sessions_request_fingerprint_sha256", "chk_upload_sessions_state",
                    "chk_upload_sessions_fencing_positive", "chk_upload_sessions_timestamps",
                    "pk_upload_parts", "fk_upload_parts_upload",
                    "chk_upload_parts_part_number_positive", "chk_upload_parts_size_positive",
                    "chk_upload_parts_etag_present", "chk_upload_parts_verification_state",
                    "pk_quota_reservations", "uq_quota_reservations_upload_id",
                    "uq_quota_reservations_destination_version_id", "fk_quota_reservations_quota",
                    "fk_quota_reservations_upload_owner", "fk_quota_reservations_source_version_owner",
                    "fk_quota_reservations_dest_version_owner", "chk_quota_reservations_exclusive_origin",
                    "chk_quota_reservations_dest_restore_only", "chk_quota_reservations_converted_restore_has_dest",
                    "chk_quota_reservations_dest_differs_from_source",
                    "chk_quota_reservations_reserved_bytes_positive", "chk_quota_reservations_state",
                    "chk_quota_reservations_lifecycle"
            );
            assertEquals(expectedConstraints, findExistingConstraints(conn, expectedConstraints));

            Set<String> expectedIndexes = Set.of(
                    "idx_upload_sessions_active_owner_created_at",
                    "idx_upload_sessions_active_expires_at",
                    "idx_upload_sessions_active_lease_expires_at",
                    "idx_upload_sessions_provider_upload_id",
                    "idx_quota_reservations_held_user_id",
                    "idx_quota_reservations_held_created_at"
            );
            assertEquals(expectedIndexes, findExistingIndexes(conn, expectedIndexes));
        }
    }

    // --- B. Upload session tests ---

    @Test
    void shouldInsertValidSimpleAndMultipartSessionsAndAllowIncompleteInit() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID simpleId = UUID.randomUUID();
        UUID multipartId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);

            // Simple upload: provider_upload_id NULL, part_size_bytes NULL, expected_sha256_hex NULL
            insertUploadSession(conn, simpleId, ownerId, null, null, null,
                    uniqueKey(), "SIMPLE", 5 * MIB, null, null,
                    "KEEP_BOTH", "simple.pdf", "idem-simple", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);

            // Multipart initiation: provider_upload_id legitimately NULL before S3 returns it
            insertUploadSession(conn, multipartId, ownerId, null, null, null,
                    uniqueKey(), "MULTIPART", ONE_GIB, (int) EIGHT_MIB, SHA256_A,
                    "KEEP_BOTH", "large.mp4", "idem-multi", FINGERPRINT_A,
                    "INITIATING", 1L, now.plus(5, ChronoUnit.MINUTES), now, expires);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT session_state, fencing_token, provider_upload_id FROM upload_sessions WHERE upload_id = ?")) {
                ps.setObject(1, multipartId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("INITIATING", rs.getString("session_state"));
                    assertEquals(1L, rs.getLong("fencing_token"));
                    assertNull(rs.getString("provider_upload_id"));
                }
            }
        }
    }

    @Test
    void shouldEnforceIdempotencyKeyUniquenessPerOwnerAndAllowSameKeyAcrossOwners() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice);
            insertUser(conn, bob);

            insertUploadSession(conn, UUID.randomUUID(), alice, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "a.pdf", "shared-idem-key", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);

            // Same owner + same idempotency key rejected
            expectConstraintViolation(conn, "23505", "uq_upload_sessions_owner_idempotency_key",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 2048L, null, null,
                            "KEEP_BOTH", "b.pdf", "shared-idem-key", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Different owner with same idempotency key allowed
            insertUploadSession(conn, UUID.randomUUID(), bob, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "a.pdf", "shared-idem-key", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
        }
    }

    @Test
    void shouldRejectInvalidUploadSessionFieldsOwnershipAndState() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID aliceFile = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, alice);
            insertUser(conn, bob);
            insertFile(conn, aliceFile, alice, "target.pdf", "ACTIVE");

            // Unknown owner
            expectConstraintViolation(conn, "23503", "fk_upload_sessions_owner",
                    c -> insertUploadSession(c, UUID.randomUUID(), UUID.randomUUID(), null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k1", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Cross-user file target (Bob targeting Alice's file)
            expectConstraintViolation(conn, "23503", "fk_upload_sessions_target_file_owner",
                    c -> insertUploadSession(c, UUID.randomUUID(), bob, aliceFile, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "NEW_VERSION", "x.pdf", "k2", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Invalid state
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_state",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k3", FINGERPRINT_A,
                            "PAUSED", 1L, null, now, expires));

            // Invalid expected_size_bytes
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_expected_size_positive",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 0L, null, null,
                            "KEEP_BOTH", "x.pdf", "k4", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Missing and invalid request_fingerprint
            expectSqlState(conn, "23502",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k5", null,
                            "INITIATING", 1L, null, now, expires));
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_request_fingerprint_sha256",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k6", "NOT-A-HASH",
                            "INITIATING", 1L, null, now, expires));

            // Invalid empty idempotency key
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_idempotency_key_present",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "   ", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Invalid fencing token (<= 0)
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_fencing_positive",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k7", FINGERPRINT_A,
                            "INITIATING", 0L, null, now, expires));

            // Invalid lifecycle timestamp (expires_at <= created_at)
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_timestamps",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k8", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, now));

            // Invalid SIMPLE with provider_upload_id
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_simple_no_provider_id",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, "prov-1",
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k9", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // Invalid MULTIPART missing part_size_bytes
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_part_size",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, "prov-2",
                            uniqueKey(), "MULTIPART", 100L, null, null,
                            "KEEP_BOTH", "x.pdf", "k10", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));

            // NEW_VERSION without target_file_id rejected
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_new_version_requires_file",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, null,
                            "NEW_VERSION", "x.pdf", "k11", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "short",
            "not-hex",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "gggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggg"
    })
    void shouldRejectInvalidExpectedSha256Format(String badSha256) throws Exception {
        UUID ownerId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_expected_sha256_format",
                    c -> insertUploadSession(c, UUID.randomUUID(), ownerId, null, null, null,
                            uniqueKey(), "SIMPLE", 100L, null, badSha256,
                            "KEEP_BOTH", "x.pdf", "bad-sha", FINGERPRINT_A,
                            "INITIATING", 1L, null, now, expires));
        }
    }

    // --- C. Multipart part tests ---

    @Test
    void shouldPersistReplaceAndConstrainMultipartParts() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID sessionA = UUID.randomUUID();
        UUID sessionB = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertUploadSession(conn, sessionA, ownerId, null, null, "prov-a",
                    uniqueKey(), "MULTIPART", 17 * MIB, (int) EIGHT_MIB, null,
                    "KEEP_BOTH", "big.mp4", "mp-a", FINGERPRINT_A,
                    "UPLOADING", 1L, null, now, expires);
            insertUploadSession(conn, sessionB, ownerId, null, null, "prov-b",
                    uniqueKey(), "MULTIPART", 17 * MIB, (int) EIGHT_MIB, null,
                    "KEEP_BOTH", "big2.mp4", "mp-b", FINGERPRINT_A,
                    "UPLOADING", 1L, null, now, expires);

            // Full 8 MiB parts + smaller 1 MiB final part (non-SHA256 opaque provider ETags allowed)
            insertPart(conn, sessionA, 1, EIGHT_MIB, "\"etag-part-1\"", "VERIFIED");
            insertPart(conn, sessionA, 2, EIGHT_MIB, "\"etag-part-2\"", "VERIFIED");
            insertPart(conn, sessionA, 3, MIB, "\"etag-part-3\"", "TENTATIVE");

            // Same part number on another session allowed
            insertPart(conn, sessionB, 1, EIGHT_MIB, "\"etag-b-1\"", "VERIFIED");

            // Duplicate (upload_id, part_number) rejected
            expectConstraintViolation(conn, "23505", "pk_upload_parts",
                    c -> insertPart(c, sessionA, 1, EIGHT_MIB, "\"etag-dup\"", "VERIFIED"));

            // Orphan part rejected
            expectConstraintViolation(conn, "23503", "fk_upload_parts_upload",
                    c -> insertPart(c, UUID.randomUUID(), 1, EIGHT_MIB, "\"etag-orphan\"", "TENTATIVE"));

            // Invalid part numbers, sizes, blank ETag, invalid verification_state
            expectConstraintViolation(conn, "23514", "chk_upload_parts_part_number_positive",
                    c -> insertPart(c, sessionA, 0, EIGHT_MIB, "\"etag\"", "TENTATIVE"));
            expectConstraintViolation(conn, "23514", "chk_upload_parts_part_number_positive",
                    c -> insertPart(c, sessionA, -2, EIGHT_MIB, "\"etag\"", "TENTATIVE"));
            expectConstraintViolation(conn, "23514", "chk_upload_parts_size_positive",
                    c -> insertPart(c, sessionA, 4, 0L, "\"etag\"", "TENTATIVE"));
            expectConstraintViolation(conn, "23514", "chk_upload_parts_etag_present",
                    c -> insertPart(c, sessionA, 4, MIB, "   ", "TENTATIVE"));
            expectConstraintViolation(conn, "23514", "chk_upload_parts_verification_state",
                    c -> insertPart(c, sessionA, 4, MIB, "\"etag\"", "COMPLETE"));

            // Controlled replacement of existing part metadata succeeds without creating duplicates
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_parts SET etag = ?, verification_state = 'VERIFIED' " +
                            "WHERE upload_id = ? AND part_number = 3")) {
                ps.setString(1, "\"etag-part-3-replaced\"");
                ps.setObject(2, sessionA);
                assertEquals(1, ps.executeUpdate());
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*), MAX(etag) FROM upload_parts WHERE upload_id = ? AND part_number = 3")) {
                ps.setObject(1, sessionA);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                    assertEquals("\"etag-part-3-replaced\"", rs.getString(2));
                }
            }
        }
    }

    // --- D. Reservation tests ---

    @Test
    void shouldEnforceExclusiveOriginRepeatRestoresAndCrossUserIsolation() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID aliceFile = UUID.randomUUID();
        UUID aliceV1 = UUID.randomUUID();
        UUID aliceV2 = UUID.randomUUID();
        UUID aliceV3 = UUID.randomUUID();
        UUID bobFile = UUID.randomUUID();
        UUID bobV1 = UUID.randomUUID();
        UUID aliceUpload = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUserWithQuota(conn, alice, 500 * MIB);
            insertUserWithQuota(conn, bob, 500 * MIB);
            insertFile(conn, aliceFile, alice, "hist.pdf", "ACTIVE");
            insertVersion(conn, aliceV1, aliceFile, alice, 1, uniqueKey(), 1024L, SHA256_A, "SUPERSEDED");
            insertVersion(conn, aliceV2, aliceFile, alice, 2, uniqueKey(), 1024L, SHA256_B, "ACTIVE");
            insertVersion(conn, aliceV3, aliceFile, alice, 3, uniqueKey(), 1024L, SHA256_A, "PENDING");
            insertFile(conn, bobFile, bob, "bob.pdf", "ACTIVE");
            insertVersion(conn, bobV1, bobFile, bob, 1, uniqueKey(), 1024L, SHA256_A, "ACTIVE");
            insertUploadSession(conn, aliceUpload, alice, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "up.pdf", "res-up", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);

            // Valid upload reservation
            insertReservation(conn, UUID.randomUUID(), alice, aliceUpload, null, null, 1024L, "HELD", null);

            // Duplicate reservation for same upload rejected
            expectConstraintViolation(conn, "23505", "uq_quota_reservations_upload_id",
                    c -> insertReservation(c, UUID.randomUUID(), alice, aliceUpload, null, null, 1024L, "HELD", null));

            // Repeated independent restores of the SAME historical source version allowed
            insertReservation(conn, UUID.randomUUID(), alice, null, aliceV1, aliceV2, 1024L,
                    "CONVERTED", now.plusSeconds(1));
            insertReservation(conn, UUID.randomUUID(), alice, null, aliceV1, aliceV3, 1024L,
                    "HELD", null);

            // Both origins set rejected; neither origin set rejected
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_exclusive_origin",
                    c -> insertReservation(c, UUID.randomUUID(), alice, aliceUpload, aliceV1, null, 1024L, "HELD", null));
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_exclusive_origin",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, null, null, 1024L, "HELD", null));

            // Upload reservation cannot also set destination_version_id
            UUID aliceUpload2 = UUID.randomUUID();
            insertUploadSession(conn, aliceUpload2, alice, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "up2.pdf", "res-up-2", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_dest_restore_only",
                    c -> insertReservation(c, UUID.randomUUID(), alice, aliceUpload2, null, bobV1, 1024L, "HELD", null));

            // Source and destination version cannot be identical
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_dest_differs_from_source",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, aliceV1, 1024L, "HELD", null));

            // Duplicate destination_version_id rejected
            expectConstraintViolation(conn, "23505", "uq_quota_reservations_destination_version_id",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, aliceV2, 1024L, "HELD", null));

            // Unknown owner / unknown upload
            expectConstraintViolation(conn, "23503", "fk_quota_reservations_quota",
                    c -> insertReservation(c, UUID.randomUUID(), UUID.randomUUID(), null, aliceV1, null, 1024L, "HELD", null));
            expectConstraintViolation(conn, "23503", "fk_quota_reservations_upload_owner",
                    c -> insertReservation(c, UUID.randomUUID(), alice, UUID.randomUUID(), null, null, 1024L, "HELD", null));

            // Cross-user upload, source version, and destination version rejected (use unreserved IDs so FK fires, not UNIQUE)
            UUID aliceV4 = UUID.randomUUID();
            insertVersion(conn, aliceV4, aliceFile, alice, 4, uniqueKey(), 1024L, SHA256_B, "PENDING");
            expectConstraintViolation(conn, "23503", "fk_quota_reservations_upload_owner",
                    c -> insertReservation(c, UUID.randomUUID(), bob, aliceUpload2, null, null, 1024L, "HELD", null));
            expectConstraintViolation(conn, "23503", "fk_quota_reservations_source_version_owner",
                    c -> insertReservation(c, UUID.randomUUID(), bob, null, aliceV1, null, 1024L, "HELD", null));
            expectConstraintViolation(conn, "23503", "fk_quota_reservations_dest_version_owner",
                    c -> insertReservation(c, UUID.randomUUID(), bob, null, bobV1, aliceV4, 1024L, "HELD", null));

            // Invalid reserved bytes, lifecycle timestamps, and state (alphabetical CHECK: lifecycle before state)
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_reserved_bytes_positive",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, null, 0L, "HELD", null));
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_lifecycle",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, aliceV4, 1024L, "CONVERTED", null));
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_lifecycle",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, null, 1024L, "HELD", now));
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_lifecycle",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, aliceV1, null, 1024L, "EXPIRED", null));
        }
    }

    // --- E. Cross-file integrity and deletion protection ---

    @Test
    void shouldRejectCrossFileVersionReferenceAndProtectReferencedRecords() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID fileA = UUID.randomUUID();
        UUID fileB = UUID.randomUUID();
        UUID versionOfB = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUserWithQuota(conn, alice, 500 * MIB);
            insertFile(conn, fileA, alice, "fileA.pdf", "ACTIVE");
            insertFile(conn, fileB, alice, "fileB.pdf", "ACTIVE");
            insertVersion(conn, versionOfB, fileB, alice, 1, uniqueKey(), 1024L, SHA256_A, "ACTIVE");

            // Same owner, but target_version_id belongs to File B while target_file_id is File A -> REJECTED!
            expectConstraintViolation(conn, "23503", "fk_upload_sessions_target_version_file",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, fileA, versionOfB, null,
                            uniqueKey(), "SIMPLE", 1024L, null, null,
                            "NEW_VERSION", "fileA.pdf", "cross-file", FINGERPRINT_A,
                            "COMPLETED", 1L, null, now, expires));

            // target_version_id set while target_file_id is NULL in a non-COMPLETED state -> blocked by
            // chk_upload_sessions_version_requires_file (prevents MATCH SIMPLE from skipping composite FK)
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_version_requires_file",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, versionOfB, null,
                            uniqueKey(), "SIMPLE", 1024L, null, null,
                            "KEEP_BOTH", "fileB.pdf", "ver-no-file", FINGERPRINT_A,
                            "UPLOADING", 1L, null, now, expires));

            // Referenced upload and version cannot be deleted prematurely (RESTRICT)
            insertUploadSession(conn, uploadId, alice, fileB, versionOfB, null,
                    uniqueKey(), "MULTIPART", 1024L, (int) EIGHT_MIB, null,
                    "NEW_VERSION", "fileB.pdf", "protect-up", FINGERPRINT_A,
                    "COMPLETED", 1L, null, now, expires);
            insertPart(conn, uploadId, 1, 1024L, "\"etag-1\"", "VERIFIED");
            insertReservation(conn, UUID.randomUUID(), alice, uploadId, null, null, 1024L, "CONVERTED", now.plusSeconds(1));

            expectConstraintViolation(conn, "23503", "fk_upload_parts_upload", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM upload_sessions WHERE upload_id = ?")) {
                    ps.setObject(1, uploadId);
                    ps.executeUpdate();
                }
            });
            expectConstraintViolation(conn, "23503", "fk_upload_sessions_target_version_owner", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM file_versions WHERE version_id = ?")) {
                    ps.setObject(1, versionOfB);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void shouldRequireTargetsForCompletedUploadAndDestinationForConvertedRestore() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID fileA = UUID.randomUUID();
        UUID v1 = UUID.randomUUID();
        UUID v2 = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection conn = dataSource.getConnection()) {
            insertUserWithQuota(conn, alice, 500 * MIB);
            insertFile(conn, fileA, alice, "done.pdf", "ACTIVE");
            insertVersion(conn, v1, fileA, alice, 1, uniqueKey(), 1024L, SHA256_A, "SUPERSEDED");
            insertVersion(conn, v2, fileA, alice, 2, uniqueKey(), 1024L, SHA256_B, "ACTIVE");

            // Legitimate incomplete upload initialization with null targets
            insertUploadSession(conn, UUID.randomUUID(), alice, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "init.pdf", "init-null", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);

            // COMPLETED without target_file_id rejected
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_completed_has_targets",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, null, v2, null,
                            uniqueKey(), "SIMPLE", 1024L, null, null,
                            "KEEP_BOTH", "no-file.pdf", "comp-no-file", FINGERPRINT_A,
                            "COMPLETED", 1L, null, now, expires));

            // COMPLETED without target_version_id rejected
            expectConstraintViolation(conn, "23514", "chk_upload_sessions_completed_has_targets",
                    c -> insertUploadSession(c, UUID.randomUUID(), alice, fileA, null, null,
                            uniqueKey(), "SIMPLE", 1024L, null, null,
                            "KEEP_BOTH", "no-ver.pdf", "comp-no-ver", FINGERPRINT_A,
                            "COMPLETED", 1L, null, now, expires));

            // COMPLETED with valid matching references succeeds
            insertUploadSession(conn, UUID.randomUUID(), alice, fileA, v2, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "done.pdf", "comp-ok", FINGERPRINT_A,
                    "COMPLETED", 1L, null, now, expires);

            // HELD and RELEASED restore reservations legitimately allow NULL destination_version_id
            insertReservation(conn, UUID.randomUUID(), alice, null, v1, null, 1024L, "HELD", null);
            insertReservation(conn, UUID.randomUUID(), alice, null, v1, null, 1024L, "RELEASED", now.plusSeconds(1));

            // CONVERTED restore reservation without destination_version_id rejected
            expectConstraintViolation(conn, "23514", "chk_quota_reservations_converted_restore_has_dest",
                    c -> insertReservation(c, UUID.randomUUID(), alice, null, v1, null, 1024L,
                            "CONVERTED", now.plusSeconds(1)));

            // CONVERTED restore reservation with valid destination_version_id succeeds
            insertReservation(conn, UUID.randomUUID(), alice, null, v1, v2, 1024L,
                    "CONVERTED", now.plusSeconds(1));
        }
    }

    @Test
    void shouldRollbackQuotaReservationAndCounterOnConstraintViolation() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        long limit = 500 * MIB;
        long requestBytes = 350 * MIB;
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection setup = dataSource.getConnection()) {
            insertUserWithQuota(setup, ownerId, limit);
            insertUploadSession(setup, uploadId, ownerId, null, null, null,
                    uniqueKey(), "MULTIPART", requestBytes, (int) EIGHT_MIB, null,
                    "KEEP_BOTH", "rb.bin", "rb-key", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
        }

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            boolean rolledBack = false;
            try {
                // Lock quota row, insert valid reservation, update reserved_bytes
                assertTrue(tryReserveWithRowLock(conn, ownerId, uploadId, requestBytes));

                // Deliberate duplicate reservation violation before commit
                PSQLException thrown = assertThrows(PSQLException.class,
                        () -> insertReservation(conn, UUID.randomUUID(), ownerId, uploadId, null, null,
                                requestBytes, "HELD", null));
                assertEquals("23505", thrown.getSQLState());
                assertNotNull(thrown.getServerErrorMessage());
                assertEquals("uq_quota_reservations_upload_id", thrown.getServerErrorMessage().getConstraint());

                conn.rollback();
                rolledBack = true;
            } finally {
                if (!rolledBack) {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
        }

        // Verify independently on a fresh connection: zero partial updates survived rollback
        try (Connection verify = dataSource.getConnection()) {
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT COUNT(*) FROM quota_reservations WHERE user_id = ?")) {
                ps.setObject(1, ownerId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getInt(1));
                }
            }
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT reserved_bytes, " +
                            "(max_quota_bytes - (active_bytes + historical_bytes + recycle_bin_bytes + pending_cleanup_bytes + reserved_bytes)) AS available " +
                            "FROM storage_quotas WHERE user_id = ?")) {
                ps.setObject(1, ownerId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0L, rs.getLong("reserved_bytes"));
                    assertEquals(limit, rs.getLong("available"));
                }
            }
        }
    }

    // --- F. Focused concurrency & fencing demonstrations ---

    @Test
    void shouldAllowExactlyOneConcurrentIdempotencyKeyPerOwner() throws Exception {
        UUID ownerId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);
        try (Connection setup = dataSource.getConnection()) {
            insertUser(setup, ownerId);
        }

        runTwoConnectionConflictTest(
                "uq_upload_sessions_owner_idempotency_key",
                conn -> insertUploadSession(conn, UUID.randomUUID(), ownerId, null, null, null,
                        uniqueKey(), "SIMPLE", 1024L, null, null,
                        "KEEP_BOTH", "race.pdf", "concurrent-idem", FINGERPRINT_A,
                        "INITIATING", 1L, null, now, expires),
                conn -> insertUploadSession(conn, UUID.randomUUID(), ownerId, null, null, null,
                        uniqueKey(), "SIMPLE", 1024L, null, null,
                        "KEEP_BOTH", "race.pdf", "concurrent-idem", FINGERPRINT_A,
                        "INITIATING", 1L, null, now, expires)
        );

        try (Connection verify = dataSource.getConnection();
             PreparedStatement ps = verify.prepareStatement(
                     "SELECT COUNT(*) FROM upload_sessions WHERE owner_user_id = ? AND idempotency_key = 'concurrent-idem'")) {
            ps.setObject(1, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test
    void shouldAllowExactlyOneConcurrentReservationPerUpload() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);
        try (Connection setup = dataSource.getConnection()) {
            insertUserWithQuota(setup, ownerId, 500 * MIB);
            insertUploadSession(setup, uploadId, ownerId, null, null, null,
                    uniqueKey(), "SIMPLE", 1024L, null, null,
                    "KEEP_BOTH", "race-res.pdf", "race-res-key", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
        }

        runTwoConnectionConflictTest(
                "uq_quota_reservations_upload_id",
                conn -> insertReservation(conn, UUID.randomUUID(), ownerId, uploadId, null, null, 1024L, "HELD", null),
                conn -> insertReservation(conn, UUID.randomUUID(), ownerId, uploadId, null, null, 1024L, "HELD", null)
        );

        try (Connection verify = dataSource.getConnection();
             PreparedStatement ps = verify.prepareStatement(
                     "SELECT COUNT(*) FROM quota_reservations WHERE upload_id = ?")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    /**
     * Database-level demonstration of the approved short per-user SELECT ... FOR UPDATE
     * quota reservation protocol (production QuotaService is not implemented yet).
     */
    @Test
    void shouldSerializeCompetingQuotaReservationsViaSelectForUpdate() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID uploadA = UUID.randomUUID();
        UUID uploadB = UUID.randomUUID();
        long limit = 500 * MIB;
        long requestBytes = 350 * MIB;
        Instant now = nowMicros();
        Instant expires = now.plus(24, ChronoUnit.HOURS);

        try (Connection setup = dataSource.getConnection()) {
            insertUserWithQuota(setup, ownerId, limit);
            insertUploadSession(setup, uploadA, ownerId, null, null, null,
                    uniqueKey(), "MULTIPART", requestBytes, (int) EIGHT_MIB, null,
                    "KEEP_BOTH", "a.bin", "quota-a", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
            insertUploadSession(setup, uploadB, ownerId, null, null, null,
                    uniqueKey(), "MULTIPART", requestBytes, (int) EIGHT_MIB, null,
                    "KEEP_BOTH", "b.bin", "quota-b", FINGERPRINT_A,
                    "INITIATING", 1L, null, now, expires);
        }

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicInteger workerPid = new AtomicInteger();

        try (Connection connA = dataSource.getConnection();
             Connection observer = dataSource.getConnection()) {
            connA.setAutoCommit(false);
            boolean winnerCommitted = false;
            try {
                // Transaction A locks the quota row, sees 500 MiB available, reserves 350 MiB
                assertTrue(tryReserveWithRowLock(connA, ownerId, uploadA, requestBytes));

                // Transaction B starts and blocks deterministically on SELECT ... FOR UPDATE
                Future<Boolean> secondResult = executor.submit(() -> {
                    try (Connection connB = dataSource.getConnection()) {
                        workerPid.set(connB.unwrap(PgConnection.class).getBackendPID());
                        connB.setAutoCommit(false);
                        boolean workerDone = false;
                        workerStarted.countDown();
                        try {
                            boolean reserved = tryReserveWithRowLock(connB, ownerId, uploadB, requestBytes);
                            if (reserved) {
                                connB.commit();
                            } else {
                                connB.rollback();
                            }
                            workerDone = true;
                            return reserved;
                        } finally {
                            if (!workerDone) {
                                connB.rollback();
                            }
                        }
                    }
                });

                assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
                waitForBackendLock(observer, workerPid.get(), Duration.ofSeconds(5));

                connA.commit();
                winnerCommitted = true;

                // Transaction B wakes up, sees only 150 MiB left, rejects cleanly
                assertFalse(secondResult.get(5, TimeUnit.SECONDS));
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

        // Verify final committed state independently (no orphan reservation, zero counter drift)
        try (Connection verify = dataSource.getConnection()) {
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT max_quota_bytes, reserved_bytes, " +
                            "(max_quota_bytes - (active_bytes + historical_bytes + recycle_bin_bytes + pending_cleanup_bytes + reserved_bytes)) AS available " +
                            "FROM storage_quotas WHERE user_id = ?")) {
                ps.setObject(1, ownerId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(limit, rs.getLong("max_quota_bytes"));
                    assertEquals(requestBytes, rs.getLong("reserved_bytes"));
                    assertEquals(150 * MIB, rs.getLong("available"));
                }
            }
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT COUNT(*), COALESCE(SUM(reserved_bytes), 0) FROM quota_reservations " +
                            "WHERE user_id = ? AND reservation_state = 'HELD'")) {
                ps.setObject(1, ownerId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                    assertEquals(requestBytes, rs.getLong(2));
                }
            }
        }
    }

    /**
     * Database-level demonstration of lease-expiry claiming and conditional fencing-token protection.
     */
    @Test
    void shouldRejectStaleWorkerFinalizeAfterRecoveryBumpsFencingToken() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant createdAt = now.minus(10, ChronoUnit.MINUTES);
        Instant activeLease = now.plus(5, ChronoUnit.MINUTES);

        try (Connection conn = dataSource.getConnection()) {
            insertUser(conn, ownerId);
            insertFile(conn, fileId, ownerId, "fence.mp4", "ACTIVE");
            insertVersion(conn, versionId, fileId, ownerId, 1, uniqueKey(), 16 * MIB, SHA256_A, "ACTIVE");
            insertUploadSession(conn, uploadId, ownerId, fileId, versionId, "prov-fence",
                    uniqueKey(), "MULTIPART", 16 * MIB, (int) EIGHT_MIB, null,
                    "NEW_VERSION", "fence.mp4", "fence-key", FINGERPRINT_A,
                    "UPLOADING", 1L, activeLease, createdAt, now.plus(24, ChronoUnit.HOURS));

            // 1. Recovery MUST NOT claim an unexpired lease
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_sessions " +
                            "SET session_state = 'COMPLETING', fencing_token = fencing_token + 1, " +
                            "    lease_expires_at = ? " +
                            "WHERE upload_id = ? AND fencing_token = 1 AND lease_expires_at < ?")) {
                ps.setTimestamp(1, Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
                ps.setObject(2, uploadId);
                ps.setTimestamp(3, Timestamp.from(now));
                assertEquals(0, ps.executeUpdate(), "Recovery must not steal an active lease");
            }

            // 2. Simulate lease expiry (created 10m ago, expired 1m ago)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_sessions SET lease_expires_at = ? WHERE upload_id = ?")) {
                ps.setTimestamp(1, Timestamp.from(now.minus(1, ChronoUnit.MINUTES)));
                ps.setObject(2, uploadId);
                assertEquals(1, ps.executeUpdate());
            }

            // 3. Recovery claims expired lease and bumps token 1 -> 2 atomically
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_sessions " +
                            "SET session_state = 'COMPLETING', fencing_token = fencing_token + 1, " +
                            "    lease_expires_at = ? " +
                            "WHERE upload_id = ? AND fencing_token = 1 AND lease_expires_at < ?")) {
                ps.setTimestamp(1, Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
                ps.setObject(2, uploadId);
                ps.setTimestamp(3, Timestamp.from(now));
                assertEquals(1, ps.executeUpdate());
            }

            // 4. Original stale worker attempts to finalize with token = 1 -> 0 rows affected
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_sessions SET session_state = 'COMPLETED' " +
                            "WHERE upload_id = ? AND fencing_token = 1")) {
                ps.setObject(1, uploadId);
                assertEquals(0, ps.executeUpdate());
            }

            // 5. Current valid worker holding token = 2 performs its authorized transition
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE upload_sessions SET session_state = 'COMPLETED', updated_at = ? " +
                            "WHERE upload_id = ? AND fencing_token = 2 AND session_state = 'COMPLETING'")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setObject(2, uploadId);
                assertEquals(1, ps.executeUpdate());
            }
        }

        // 6. Verify final committed state independently on a fresh connection
        try (Connection verify = dataSource.getConnection();
             PreparedStatement ps = verify.prepareStatement(
                     "SELECT session_state, fencing_token, target_file_id, target_version_id " +
                             "FROM upload_sessions WHERE upload_id = ?")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("COMPLETED", rs.getString("session_state"));
                assertEquals(2L, rs.getLong("fencing_token"));
                assertEquals(fileId, rs.getObject("target_file_id", UUID.class));
                assertEquals(versionId, rs.getObject("target_version_id", UUID.class));
            }
        }
    }

    // --- Helpers ---

    private boolean tryReserveWithRowLock(Connection conn, UUID userId, UUID uploadId, long bytesToReserve)
            throws SQLException {
        long available;
        String lockSql = "SELECT max_quota_bytes - (active_bytes + historical_bytes + recycle_bin_bytes + " +
                "pending_cleanup_bytes + reserved_bytes) " +
                "FROM storage_quotas WHERE user_id = ? FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                available = rs.getLong(1);
            }
        }
        if (available < bytesToReserve) {
            return false;
        }
        insertReservation(conn, UUID.randomUUID(), userId, uploadId, null, null, bytesToReserve, "HELD", null);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE storage_quotas SET reserved_bytes = reserved_bytes + ?, updated_at = now() WHERE user_id = ?")) {
            ps.setLong(1, bytesToReserve);
            ps.setObject(2, userId);
            assertEquals(1, ps.executeUpdate());
        }
        return true;
    }

    private void runTwoConnectionConflictTest(String expectedConstraint,
                                              SqlAction firstInsert,
                                              SqlAction secondInsert) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicInteger workerPid = new AtomicInteger();

        try (Connection connA = dataSource.getConnection();
             Connection observer = dataSource.getConnection()) {
            connA.setAutoCommit(false);
            boolean winnerCommitted = false;
            try {
                firstInsert.run(connA);

                Future<PSQLException> workerResult = executor.submit(() -> {
                    try (Connection connB = dataSource.getConnection()) {
                        workerPid.set(connB.unwrap(PgConnection.class).getBackendPID());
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

                assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
                waitForBackendLock(observer, workerPid.get(), Duration.ofSeconds(5));

                connA.commit();
                winnerCommitted = true;

                PSQLException loserEx = workerResult.get(5, TimeUnit.SECONDS);
                assertNotNull(loserEx);
                assertEquals("23505", loserEx.getSQLState());
                assertNotNull(loserEx.getServerErrorMessage());
                assertEquals(expectedConstraint, loserEx.getServerErrorMessage().getConstraint());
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

    private static void insertUser(Connection conn, UUID userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO users (user_id, email, password_hash) VALUES (?, ?, ?)")) {
            ps.setObject(1, userId);
            ps.setString(2, "u-" + userId + "@example.com");
            ps.setString(3, DUMMY_HASH);
            ps.executeUpdate();
        }
    }

    private static void insertUserWithQuota(Connection conn, UUID userId, long maxQuotaBytes) throws SQLException {
        insertUser(conn, userId);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO storage_quotas (user_id, max_quota_bytes) VALUES (?, ?)")) {
            ps.setObject(1, userId);
            ps.setLong(2, maxQuotaBytes);
            ps.executeUpdate();
        }
    }

    private static void insertFile(Connection conn, UUID fileId, UUID ownerUserId, String name, String state)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO files (file_id, owner_user_id, display_name, file_state) VALUES (?, ?, ?, ?)")) {
            ps.setObject(1, fileId);
            ps.setObject(2, ownerUserId);
            ps.setString(3, name);
            ps.setString(4, state);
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

    private static void insertUploadSession(Connection conn, UUID uploadId, UUID ownerUserId,
                                            UUID targetFileId, UUID targetVersionId, String providerUploadId,
                                            String objectKey, String uploadMode, long expectedSizeBytes,
                                            Integer partSizeBytes, String expectedSha256Hex,
                                            String duplicatePolicy, String declaredFilename,
                                            String idempotencyKey, String requestFingerprint,
                                            String sessionState, long fencingToken, Instant leaseExpiresAt,
                                            Instant createdAt, Instant expiresAt) throws SQLException {
        String sql = "INSERT INTO upload_sessions (" +
                "upload_id, owner_user_id, target_file_id, target_version_id, provider_upload_id, " +
                "object_key, upload_mode, expected_size_bytes, part_size_bytes, expected_sha256_hex, " +
                "duplicate_policy, declared_filename, idempotency_key, request_fingerprint, " +
                "session_state, fencing_token, lease_expires_at, last_activity_at, expires_at, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, uploadId);
            ps.setObject(2, ownerUserId);
            ps.setObject(3, targetFileId);
            ps.setObject(4, targetVersionId);
            ps.setString(5, providerUploadId);
            ps.setString(6, objectKey);
            ps.setString(7, uploadMode);
            ps.setLong(8, expectedSizeBytes);
            if (partSizeBytes == null) {
                ps.setNull(9, java.sql.Types.INTEGER);
            } else {
                ps.setInt(9, partSizeBytes);
            }
            ps.setString(10, expectedSha256Hex);
            ps.setString(11, duplicatePolicy);
            ps.setString(12, declaredFilename);
            ps.setString(13, idempotencyKey);
            ps.setString(14, requestFingerprint);
            ps.setString(15, sessionState);
            ps.setLong(16, fencingToken);
            ps.setTimestamp(17, leaseExpiresAt == null ? null : Timestamp.from(leaseExpiresAt));
            ps.setTimestamp(18, Timestamp.from(createdAt));
            ps.setTimestamp(19, Timestamp.from(expiresAt));
            ps.setTimestamp(20, Timestamp.from(createdAt));
            ps.setTimestamp(21, Timestamp.from(createdAt));
            ps.executeUpdate();
        }
    }

    private static void insertPart(Connection conn, UUID uploadId, int partNumber,
                                   long sizeBytes, String etag, String verificationState) throws SQLException {
        String sql = "INSERT INTO upload_parts (upload_id, part_number, size_bytes, etag, verification_state) " +
                "VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, uploadId);
            ps.setInt(2, partNumber);
            ps.setLong(3, sizeBytes);
            ps.setString(4, etag);
            ps.setString(5, verificationState);
            ps.executeUpdate();
        }
    }

    private static void insertReservation(Connection conn, UUID reservationId, UUID userId,
                                          UUID uploadId, UUID sourceVersionId, UUID destinationVersionId,
                                          long reservedBytes, String state, Instant resolvedAt) throws SQLException {
        String sql = "INSERT INTO quota_reservations (" +
                "reservation_id, user_id, upload_id, source_version_id, destination_version_id, " +
                "reserved_bytes, reservation_state, resolved_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, reservationId);
            ps.setObject(2, userId);
            ps.setObject(3, uploadId);
            ps.setObject(4, sourceVersionId);
            ps.setObject(5, destinationVersionId);
            ps.setLong(6, reservedBytes);
            ps.setString(7, state);
            ps.setTimestamp(8, resolvedAt == null ? null : Timestamp.from(resolvedAt));
            ps.executeUpdate();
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

    private static Instant nowMicros() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
