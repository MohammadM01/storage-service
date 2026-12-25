package com.objectstorage.sharing;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies V27 -> V28 Flyway upgrade compatibility against a realistic legacy database containing
 * active, expired, and revoked {@code share_links} rows, plus strict CHECK constraint enforcement.
 */
@Testcontainers
class V27ToV28MigrationCompatibilityTest {

    @Container
    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17.12-alpine"));

    @Test
    void upgradesFromV27PreservingLegacyShareRowsDefaultsAndConstraints() throws Exception {
        String url = POSTGRES.getJdbcUrl();
        String user = POSTGRES.getUsername();
        String pass = POSTGRES.getPassword();

        // 1. Migrate strictly to V27
        Flyway flywayV27 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("27")
                .load();
        flywayV27.migrate();

        UUID userId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID activeShareId = UUID.randomUUID();
        UUID expiredShareId = UUID.randomUUID();
        UUID revokedShareId = UUID.randomUUID();

        Instant now = Instant.now();

        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            execUpdate(c, """
                    INSERT INTO users (user_id, email, password_hash, role, account_status, approval_status, email_verified, email_verified_at)
                    VALUES (?, ?, '{argon2}dummy', 'USER', 'ACTIVE', 'APPROVED', true, now())
                    """, userId, "legacy-" + userId + "@obstrix.test");
            execUpdate(c, """
                    INSERT INTO storage_quotas (user_id, max_quota_bytes) VALUES (?, 104857600)
                    """, userId);
            execUpdate(c, """
                    INSERT INTO files (file_id, owner_user_id, display_name, file_state)
                    VALUES (?, ?, 'legacy.txt', 'ACTIVE')
                    """, fileId, userId);
            execUpdate(c, """
                    INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status)
                    VALUES (?, ?, ?, 1, ?, 128, 'text/plain', ?, 'ACTIVE', 'CLEAN')
                    """, versionId, fileId, userId, "objects/" + userId + "/" + fileId + "/" + versionId, "d".repeat(64));

            // Insert 3 legacy V5 share_links rows: ACTIVE, EXPIRED, REVOKED
            execUpdate(c, """
                    INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, expires_at, revoked_at, created_at)
                    VALUES (?, ?, ?, ?, ?, NULL, ?)
                    """, activeShareId, userId, versionId, "a".repeat(64),
                    Timestamp.from(now.plusSeconds(3600)), Timestamp.from(now.minusSeconds(60)));
            execUpdate(c, """
                    INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, expires_at, revoked_at, created_at)
                    VALUES (?, ?, ?, ?, ?, NULL, ?)
                    """, expiredShareId, userId, versionId, "b".repeat(64),
                    Timestamp.from(now.minusSeconds(60)), Timestamp.from(now.minusSeconds(3600)));
            execUpdate(c, """
                    INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, expires_at, revoked_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, revokedShareId, userId, versionId, "c".repeat(64),
                    Timestamp.from(now.plusSeconds(3600)), Timestamp.from(now.minusSeconds(30)),
                    Timestamp.from(now.minusSeconds(600)));
        }

        // 2. Apply V28 cleanly
        Flyway flywayV28 = Flyway.configure()
                .dataSource(url, user, pass)
                .locations("classpath:db/migration")
                .target("28")
                .load();
        var result = flywayV28.migrate();
        assertEquals(1, result.migrationsExecuted, "Only V28 should execute on top of V27");
        assertEquals("28", result.targetSchemaVersion);

        // 3. Verify defaults, preservation, and CHECK constraints
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            // Active row preserved with safe defaults
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT password_hash, access_mode, max_downloads, downloads_consumed, view_count, policy_revision, last_accessed_at, revoked_at, expires_at FROM share_links WHERE share_link_id = ?")) {
                ps.setObject(1, activeShareId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertNull(rs.getString("password_hash"));
                    assertEquals("PREVIEW_AND_DOWNLOAD", rs.getString("access_mode"));
                    assertNull(rs.getObject("max_downloads"));
                    assertEquals(0, rs.getInt("downloads_consumed"));
                    assertEquals(0L, rs.getLong("view_count"));
                    assertEquals(0L, rs.getLong("policy_revision"));
                    assertNull(rs.getTimestamp("last_accessed_at"));
                    assertNull(rs.getTimestamp("revoked_at"));
                    assertTrue(rs.getTimestamp("expires_at").toInstant().isAfter(now));
                }
            }

            // Revoked row stays revoked
            try (PreparedStatement ps = c.prepareStatement("SELECT revoked_at FROM share_links WHERE share_link_id = ?")) {
                ps.setObject(1, revokedShareId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertNotNull(rs.getTimestamp("revoked_at"));
                }
            }

            // Expired row stays expired
            try (PreparedStatement ps = c.prepareStatement("SELECT expires_at FROM share_links WHERE share_link_id = ?")) {
                ps.setObject(1, expiredShareId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getTimestamp("expires_at").toInstant().isBefore(now));
                }
            }

            // Constraints reject invalid mutations
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "UPDATE share_links SET access_mode = 'INVALID' WHERE share_link_id = ?", activeShareId));
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "UPDATE share_links SET max_downloads = 0 WHERE share_link_id = ?", activeShareId));
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "UPDATE share_links SET max_downloads = 1, downloads_consumed = 2 WHERE share_link_id = ?", activeShareId));
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "UPDATE share_links SET view_count = -1 WHERE share_link_id = ?", activeShareId));
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "UPDATE share_links SET policy_revision = -1 WHERE share_link_id = ?", activeShareId));
            assertThrows(SQLException.class, () -> execUpdate(c,
                    "INSERT INTO share_download_redemptions (share_link_id, idempotency_key) VALUES (?, '')", activeShareId));
        }
    }

    private static void execUpdate(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
