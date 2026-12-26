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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies lossless V29 -> V30 Flyway migration compatibility on PostgreSQL 17:
 * - Zero destructive DDL in V30 SQL
 * - Representative existing V29 rows (users, folders, files, versions, quotas, resource_shares) preserved
 * - Exactly 1 migration executes on top of V29
 * - EDITOR permission allowed; invalid permissions still rejected
 * - Deleting a contributor sets attribution columns to NULL without deleting owner resources
 */
@Testcontainers
class V29ToV30MigrationCompatibilityTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17.12-alpine");

    @Test
    void upgradesFromV29PreservingExistingDataAndEnforcingEditorAndAttributionIntegrity() throws Exception {
        String v30Sql = Files.readString(Path.of("src/main/resources/db/migration/V30__add_editor_collaboration.sql"))
                .toUpperCase();
        assertFalse(v30Sql.contains("DROP TABLE"), "V30 must not drop tables");
        assertFalse(v30Sql.contains("DROP COLUMN"), "V30 must not drop columns");
        assertFalse(v30Sql.contains("TRUNCATE "), "V30 must not truncate data");
        assertFalse(v30Sql.contains("DELETE FROM"), "V30 must not delete data");

        String url = POSTGRES.getJdbcUrl();
        String user = POSTGRES.getUsername();
        String pass = POSTGRES.getPassword();

        Flyway flywayV29 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("29")
                .load();
        assertEquals(29, flywayV29.migrate().migrationsExecuted);

        UUID ownerId = UUID.randomUUID();
        UUID editorId = UUID.randomUUID();
        UUID viewerId = UUID.randomUUID();
        UUID folderId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);

        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            insertUser(c, ownerId, "owner@v29.test", "USER");
            insertUser(c, editorId, "editor@v29.test", "USER");
            insertUser(c, viewerId, "viewer@v29.test", "USER");

            execUpdate(c, """
                    INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                    VALUES (?, 104857600, 2048, 0, 0, 0, 0, ?)
                    """, ownerId, ts);
            execUpdate(c, """
                    INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name, folder_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, NULL, 'SharedRoot', 'sharedroot', 'ACTIVE', 0, ?, ?)
                    """, folderId, ownerId, ts, ts);
            execUpdate(c, """
                    INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, ?, 'notes.txt', 'ACTIVE', 0, ?, ?)
                    """, fileId, ownerId, folderId, ts, ts);
            execUpdate(c, """
                    INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, created_at)
                    VALUES (?, ?, ?, 1, 'objects/v29-notes', 2048, 'text/plain', ?, 'ACTIVE', 'CLEAN', ?)
                    """, versionId, fileId, ownerId, "a".repeat(64), ts);
            execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FOLDER', ?, ?, ?, 'VIEWER', 0, ?, ?)
                    """, UUID.randomUUID(), folderId, ownerId, viewerId, ts, ts);
        }

        Flyway flywayV30 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("30")
                .load();
        var migrateRes = flywayV30.migrate();
        assertEquals(1, migrateRes.migrationsExecuted, "Only V30 should execute on top of V29");
        assertEquals("30", migrateRes.targetSchemaVersion);
        flywayV30.validate();

        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            assertEquals(3, queryInt(c, "SELECT COUNT(*) FROM users"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM resource_shares WHERE permission = 'VIEWER'"));
            assertEquals(2048, queryInt(c, "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", ownerId));

            // EDITOR is now permitted
            execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FOLDER', ?, ?, ?, 'EDITOR', 0, ?, ?)
                    """, UUID.randomUUID(), folderId, ownerId, editorId, ts, ts);

            // Unknown role still rejected (23514)
            SQLException badRole = assertThrows(SQLException.class, () -> execUpdate(c, """
                    INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at)
                    VALUES (?, 'FILE', ?, ?, ?, 'OWNER', 0, ?, ?)
                    """, UUID.randomUUID(), fileId, ownerId, viewerId, ts, ts));
            assertEquals("23514", badRole.getSQLState());

            // Stamp attribution pointing to editorId, then delete editor user row:
            // ON DELETE SET NULL must preserve owner's file, folder, and version!
            execUpdate(c, "UPDATE folders SET created_by_user_id = ?, last_modified_by_user_id = ? WHERE folder_id = ?",
                    editorId, editorId, folderId);
            execUpdate(c, "UPDATE files SET created_by_user_id = ?, last_modified_by_user_id = ? WHERE file_id = ?",
                    editorId, editorId, fileId);
            execUpdate(c, "UPDATE file_versions SET uploaded_by_user_id = ? WHERE version_id = ?",
                    editorId, versionId);
            execUpdate(c, "DELETE FROM resource_shares WHERE recipient_user_id = ?", editorId);
            execUpdate(c, "DELETE FROM users WHERE user_id = ?", editorId);

            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM folders WHERE folder_id = ?", folderId));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM files WHERE file_id = ?", fileId));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM file_versions WHERE version_id = ?", versionId));

            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT created_by_user_id, last_modified_by_user_id FROM files WHERE file_id = ?")) {
                ps.setObject(1, fileId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertNull(rs.getObject(1));
                    assertNull(rs.getObject(2));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT uploaded_by_user_id FROM file_versions WHERE version_id = ?")) {
                ps.setObject(1, versionId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertNull(rs.getObject(1));
                }
            }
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
}
