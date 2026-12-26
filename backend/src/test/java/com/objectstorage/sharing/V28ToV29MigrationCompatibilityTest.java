package com.objectstorage.sharing;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies lossless V28 -> V29 Flyway migration compatibility on PostgreSQL 17:
 * - Zero destructive DDL in V29 SQL
 * - Representative existing V28 rows (admin, users, nested folders, files, historical versions,
 *   public share links + redemptions, quotas) preserved untouched
 * - Exactly 1 migration executes on top of V28
 * - All resource_shares ownership, XOR, self-share, permission, revision, message, timestamp,
 *   and partial unique active-grant constraints strictly enforced
 */
@Testcontainers
class V28ToV29MigrationCompatibilityTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17.12-alpine");

    @Test
    void upgradesFromV28PreservingAllExistingDataAndEnforcingAllResourceShareConstraints() throws Exception {
        // 0. Static safety check: V29 must contain zero destructive SQL operations.
        String v29Sql = Files.readString(Path.of("src/main/resources/db/migration/V29__add_private_resource_sharing.sql"))
                .toUpperCase();
        assertFalse(v29Sql.contains("DROP TABLE"), "V29 must not drop tables");
        assertFalse(v29Sql.contains("DROP COLUMN"), "V29 must not drop columns");
        assertFalse(v29Sql.contains("TRUNCATE "), "V29 must not truncate data");
        assertFalse(v29Sql.contains("DELETE FROM"), "V29 must not delete data");
        assertFalse(v29Sql.contains("ALTER TABLE"), "V29 should be purely additive");

        String url = POSTGRES.getJdbcUrl();
        String user = POSTGRES.getUsername();
        String pass = POSTGRES.getPassword();

        // 1. Migrate strictly to V28 and seed representative production-like data
        Flyway flywayV28 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("28")
                .load();
        assertEquals(28, flywayV28.migrate().migrationsExecuted);

        UUID adminId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        UUID parentFolderId = UUID.randomUUID();
        UUID childFolderId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID activeVersionId = UUID.randomUUID();
        UUID supersededVersionId = UUID.randomUUID();
        UUID shareLinkId = UUID.randomUUID();
        Instant now = Instant.now();

        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            insertUser(c, adminId, "admin@v28.test", "ADMIN");
            insertUser(c, ownerId, "owner@v28.test", "USER");
            insertUser(c, recipientId, "recipient@v28.test", "USER");

            execUpdate(c, """
                    INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                    VALUES (?, 104857600, 1024, 512, 0, 0, 0, ?)
                    """, ownerId, Timestamp.from(now));
            execUpdate(c, """
                    INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                    VALUES (?, 52428800, 0, 0, 0, 0, 0, ?)
                    """, recipientId, Timestamp.from(now));

            execUpdate(c, """
                    INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name, folder_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, NULL, 'Parent', 'parent', 'ACTIVE', 0, ?, ?)
                    """, parentFolderId, ownerId, Timestamp.from(now), Timestamp.from(now));
            execUpdate(c, """
                    INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name, folder_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, ?, 'Child', 'child', 'ACTIVE', 0, ?, ?)
                    """, childFolderId, ownerId, parentFolderId, Timestamp.from(now), Timestamp.from(now));

            execUpdate(c, """
                    INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, ?, 'contract.pdf', 'ACTIVE', 0, ?, ?)
                    """, fileId, ownerId, childFolderId, Timestamp.from(now), Timestamp.from(now));
            execUpdate(c, """
                    INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, created_at)
                    VALUES (?, ?, ?, 1, 'objects/v1', 512, 'application/pdf', ?, 'SUPERSEDED', 'CLEAN', ?)
                    """, supersededVersionId, fileId, ownerId, "1".repeat(64), Timestamp.from(now));
            execUpdate(c, """
                    INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, created_at)
                    VALUES (?, ?, ?, 2, 'objects/v2', 1024, 'application/pdf', ?, 'ACTIVE', 'CLEAN', ?)
                    """, activeVersionId, fileId, ownerId, "2".repeat(64), Timestamp.from(now));

            execUpdate(c, """
                    INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, access_mode, max_downloads, downloads_consumed, view_count, policy_revision, expires_at, created_at)
                    VALUES (?, ?, ?, ?, 'PREVIEW_AND_DOWNLOAD', 5, 1, 3, 2, ?, ?)
                    """, shareLinkId, ownerId, activeVersionId, "a".repeat(64),
                    Timestamp.from(now.plusSeconds(3600)), Timestamp.from(now));
            execUpdate(c, """
                    INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at)
                    VALUES (?, 'idem-key-1', ?)
                    """, shareLinkId, Timestamp.from(now));
        }

        // 2. Apply V29 cleanly and confirm exactly 1 migration ran
        Flyway flywayV29 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("29")
                .load();
        var migrateRes = flywayV29.migrate();
        assertEquals(1, migrateRes.migrationsExecuted, "Only V29 should execute on top of V28");
        assertEquals("29", migrateRes.targetSchemaVersion);
        flywayV29.validate();

        // 3. Verify all V28 records and quotas preserved identically
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            assertEquals(3, queryInt(c, "SELECT COUNT(*) FROM users"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM users WHERE role = 'ADMIN'"));
            assertEquals(2, queryInt(c, "SELECT COUNT(*) FROM folders"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM files"));
            assertEquals(2, queryInt(c, "SELECT COUNT(*) FROM file_versions"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM share_links WHERE share_link_id = ? AND downloads_consumed = 1 AND view_count = 3", shareLinkId));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM share_download_redemptions WHERE share_link_id = ?", shareLinkId));
            assertEquals(1024, queryInt(c, "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", ownerId));
            assertEquals(512, queryInt(c, "SELECT historical_bytes FROM storage_quotas WHERE user_id = ?", ownerId));
            assertEquals(0, queryInt(c, "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", recipientId));

            // 4. Verify resource_shares constraints strictly enforce integrity
            Timestamp ts = Timestamp.from(now);
            // Valid file grant succeeds
            execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, recipientId, ts, ts);
            // Duplicate active file grant fails (23505)
            assertSqlError("23505", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'DOWNLOADER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, recipientId, ts, ts));
            // Valid folder grant succeeds
            execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FOLDER', ?, ?, ?, 'DOWNLOADER', 0, ?, ?)
                    """, UUID.randomUUID(), childFolderId, ownerId, recipientId, ts, ts);
            // Duplicate active folder grant fails (23505)
            assertSqlError("23505", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FOLDER', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), childFolderId, ownerId, recipientId, ts, ts));
            // Cross-owner file FK spoofing fails (23503)
            assertSqlError("23503", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, recipientId, adminId, ts, ts));
            // Cross-owner folder FK spoofing fails (23503)
            assertSqlError("23503", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FOLDER', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), childFolderId, recipientId, adminId, ts, ts));
            // Self-share fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, ownerId, ts, ts));
            // Invalid permission (EDITOR rejected in Phase 20.1!) fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'EDITOR', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, adminId, ts, ts));
            // XOR target violation (both non-null) fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, childFolderId, ownerId, adminId, ts, ts));
            // XOR target violation (both null) fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', NULL, NULL, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), ownerId, adminId, ts, ts));
            // Message > 280 chars fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, message, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', ?, 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, adminId, "x".repeat(281), ts, ts));
            // Negative revision fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', -1, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, adminId, ts, ts));
            // revoked_at < created_at fails (23514)
            assertSqlError("23514", () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at, revoked_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'VIEWER', 0, ?, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, adminId, ts, ts, Timestamp.from(now.minusSeconds(10))));

            assertTrue(queryInt(c, "SELECT COUNT(*) FROM resource_shares") == 2,
                    "Only the two valid grants should persist after rejecting all invalid grants");
        }
    }

    private static void insertUser(Connection c, UUID id, String email, String role) throws SQLException {
        execUpdate(c, """
                INSERT INTO users (user_id, email, password_hash, role, approval_status, account_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, '!HASH!', ?, 'APPROVED', 'ACTIVE', TRUE, now(), now(), now())
                """, id, email, role);
    }

    private static void execUpdate(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }

    private static int queryInt(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    @FunctionalInterface
    private interface SqlRunnable {
        void run() throws SQLException;
    }

    private static void assertSqlError(String expectedState, SqlRunnable op) {
        SQLException ex = assertThrows(SQLException.class, op::run);
        assertEquals(expectedState, ex.getSQLState(), "Unexpected SQLState: " + ex.getMessage());
    }
}
