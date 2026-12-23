package com.objectstorage.upload;

import com.objectstorage.identity.AuthenticatedUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped read endpoint exposing genuine malware scan status for the caller's
 * quarantined, scanning, recently cleared, or rejected uploads.
 * Never exposes internal object keys, hostnames, or other users' files.
 */
@RestController
@RequestMapping("/api/v1/uploads/scans")
class UserScanStatusController {

    private final JdbcTemplate jdbcTemplate;

    UserScanStatusController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
    }

    record UserScanItemDto(
            UUID versionId,
            UUID fileId,
            String displayName,
            long sizeBytes,
            String scanStatus,
            int scanAttempts,
            String scanThreatName,
            String scanErrorCode,
            Instant scanRequestedAt,
            Instant scanStartedAt,
            Instant scanCompletedAt
    ) {
    }

    @GetMapping
    ResponseEntity<List<UserScanItemDto>> listRecentScans(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        List<UserScanItemDto> items = jdbcTemplate.query("""
                SELECT
                    fv.version_id,
                    fv.file_id,
                    f.display_name,
                    fv.size_bytes,
                    fv.scan_status,
                    fv.scan_attempts,
                    fv.scan_threat_name,
                    fv.scan_error_code,
                    fv.scan_requested_at,
                    fv.scan_started_at,
                    fv.scan_completed_at
                FROM file_versions fv
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = fv.owner_user_id
                WHERE fv.owner_user_id = ?
                  AND fv.scan_status IN ('PENDING_SCAN', 'SCANNING', 'INFECTED', 'SCAN_FAILED')
                ORDER BY COALESCE(fv.scan_completed_at, fv.scan_started_at, fv.scan_requested_at, fv.created_at) DESC
                LIMIT 25
                """,
                (rs, rowNum) -> new UserScanItemDto(
                        rs.getObject("version_id", UUID.class),
                        rs.getObject("file_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getLong("size_bytes"),
                        rs.getString("scan_status"),
                        rs.getInt("scan_attempts"),
                        rs.getString("scan_threat_name"),
                        rs.getString("scan_error_code"),
                        toInstant(rs.getTimestamp("scan_requested_at")),
                        toInstant(rs.getTimestamp("scan_started_at")),
                        toInstant(rs.getTimestamp("scan_completed_at"))),
                principal.userId());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(items);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }
}
