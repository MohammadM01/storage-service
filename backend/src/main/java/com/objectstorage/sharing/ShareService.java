package com.objectstorage.sharing;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FolderHierarchyService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Application-managed revocable sharing links pinned to immutable file versions.
 *
 * Security invariants:
 * - Generates 256-bit SecureRandom tokens (URL-safe Base64, no padding).
 * - Stores ONLY the lowercase 64-char hex SHA-256 digest in {@code share_links.token_hash}.
 * - Returns the raw sharing URL strictly once on creation — never persisted, logged, or echoed later.
 */
@Service
public class ShareService {

    static final int TOKEN_BYTES = 32; // 256 bits entropy
    static final int MAX_PAGE_SIZE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final ActivityService activityService;
    private final FolderHierarchyService folderHierarchyService;
    private final Clock clock;
    private final String publicBaseUrl;
    private final SecureRandom secureRandom = new SecureRandom();

    private final boolean malwareScanEnabled;

    ShareService(JdbcTemplate jdbcTemplate,
                 ActivityService activityService,
                 FolderHierarchyService folderHierarchyService,
                 Clock clock,
                 @Value("${app.sharing.public-base-url:http://localhost:5174}") String publicBaseUrl,
                 @Value("${malware.scan.enabled:true}") boolean malwareScanEnabled) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.activityService = Objects.requireNonNull(activityService);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.clock = Objects.requireNonNull(clock);
        String trimmed = publicBaseUrl != null ? publicBaseUrl.trim() : "";
        this.publicBaseUrl = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        this.malwareScanEnabled = malwareScanEnabled;
    }

    public record CreateShareResult(
            UUID shareLinkId,
            UUID fileId,
            String displayName,
            UUID versionId,
            int versionNumber,
            String shareUrl,
            Instant createdAt,
            Instant expiresAt
    ) {
        @Override
        public String toString() {
            // Never log raw sharing URL/token!
            return "CreateShareResult{shareLinkId=" + shareLinkId + ", versionId=" + versionId + ", shareUrl=[REDACTED]}";
        }
    }

    public record ShareLinkItemDto(
            UUID shareLinkId,
            UUID fileId,
            String displayName,
            UUID versionId,
            int versionNumber,
            String versionState,
            String status,
            Instant createdAt,
            Instant expiresAt,
            Instant revokedAt,
            long versionPublicDownloads
    ) {
    }

    public record ShareLinkPageDto(
            List<ShareLinkItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record PublicDownloadTarget(
            UUID ownerUserId,
            UUID fileId,
            UUID versionId,
            String displayName,
            String objectKey,
            String contentType,
            long sizeBytes,
            Instant expiresAt
    ) {
        @Override
        public String toString() {
            return "PublicDownloadTarget{fileId=" + fileId + ", versionId=" + versionId + "}";
        }
    }

    @Transactional
    public CreateShareResult createShare(UUID ownerUserId, UUID fileId, UUID requestedVersionId, String expiresIn) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        Duration ttl = parseExpiry(expiresIn);

        // Verify owner owns an ACTIVE file and select either the requested retained version or current ACTIVE.
        List<Object[]> rows;
        String scanFilter = malwareScanEnabled ? " AND fv.scan_status = 'CLEAN' " : "";
        if (requestedVersionId != null) {
            rows = jdbcTemplate.query("""
                    SELECT f.display_name, fv.version_id, fv.version_number
                    FROM files f
                    JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                    WHERE f.file_id = ? AND f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                      AND fv.version_id = ? AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                    """ + scanFilter,
                    (rs, rowNum) -> new Object[]{rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3)},
                    fileId, ownerUserId, requestedVersionId);
        } else {
            rows = jdbcTemplate.query("""
                    SELECT f.display_name, fv.version_id, fv.version_number
                    FROM files f
                    JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                    WHERE f.file_id = ? AND f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                      AND fv.version_state = 'ACTIVE'
                    """ + scanFilter,
                    (rs, rowNum) -> new Object[]{rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3)},
                    fileId, ownerUserId);
        }

        if (rows.isEmpty()) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND, "file-not-found", "File Not Found",
                    "The requested file or version was not found.", "FILE_NOT_FOUND");
        }

        String displayName = (String) rows.get(0)[0];
        UUID versionId = (UUID) rows.get(0)[1];
        int versionNumber = (Integer) rows.get(0)[2];

        byte[] rawBytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(rawBytes);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes);
        String tokenHash = sha256Hex(rawToken);

        UUID shareLinkId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant expiresAt = now.plus(ttl);

        jdbcTemplate.update("""
                INSERT INTO share_links (
                    share_link_id, owner_user_id, file_version_id, token_hash,
                    expires_at, revoked_at, created_at
                ) VALUES (?, ?, ?, ?, ?, NULL, ?)
                """, shareLinkId, ownerUserId, versionId, tokenHash, Timestamp.from(expiresAt), Timestamp.from(now));

        activityService.recordShareCreated(ownerUserId, fileId, versionId, displayName);

        String shareUrl = publicBaseUrl + "/api/v1/public/shares/" + rawToken;
        return new CreateShareResult(shareLinkId, fileId, displayName, versionId, versionNumber, shareUrl, now, expiresAt);
    }

    @Transactional(readOnly = true)
    public ShareLinkPageDto listShares(UUID ownerUserId, int page, int size) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (page < 1) {
            throw invalidParam("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }

        Long totalBoxed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_links WHERE owner_user_id = ?", Long.class, ownerUserId);
        long total = totalBoxed != null ? totalBoxed : 0L;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new ShareLinkPageDto(List.of(), page, size, total, totalPages);
        }

        Instant now = nowMicros();
        List<ShareLinkItemDto> items = jdbcTemplate.query("""
                SELECT
                    sl.share_link_id,
                    f.file_id,
                    f.display_name,
                    fv.version_id,
                    fv.version_number,
                    fv.version_state,
                    f.file_state,
                    sl.created_at,
                    sl.expires_at,
                    sl.revoked_at,
                    (
                        SELECT COUNT(*) FROM activity_events ae
                        WHERE ae.owner_user_id = sl.owner_user_id
                          AND ae.version_id = sl.file_version_id
                          AND ae.event_type = 'SHARE_PUBLIC_DOWNLOAD_COMPLETED'
                          AND ae.occurred_at >= sl.created_at
                    ) AS completed_downloads
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.owner_user_id = ?
                ORDER BY sl.created_at DESC, sl.share_link_id ASC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> {
                    Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
                    Timestamp revokedTs = rs.getTimestamp("revoked_at");
                    Instant revokedAt = revokedTs != null ? revokedTs.toInstant() : null;
                    String versionState = rs.getString("version_state");
                    String fileState = rs.getString("file_state");
                    String status;
                    if (revokedAt != null || !"ACTIVE".equals(fileState)
                            || (!"ACTIVE".equals(versionState) && !"SUPERSEDED".equals(versionState))) {
                        status = "REVOKED";
                    } else if (!now.isBefore(expiresAt)) {
                        status = "EXPIRED";
                    } else {
                        status = "ACTIVE";
                    }
                    return new ShareLinkItemDto(
                            rs.getObject("share_link_id", UUID.class),
                            rs.getObject("file_id", UUID.class),
                            rs.getString("display_name"),
                            rs.getObject("version_id", UUID.class),
                            rs.getInt("version_number"),
                            versionState,
                            status,
                            rs.getTimestamp("created_at").toInstant(),
                            expiresAt,
                            revokedAt,
                            rs.getLong("completed_downloads"));
                },
                ownerUserId, size, offset);

        return new ShareLinkPageDto(items, page, size, total, totalPages);
    }

    @Transactional
    public void revokeShare(UUID ownerUserId, UUID shareLinkId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(shareLinkId, "shareLinkId must not be null");

        List<Object[]> existing = jdbcTemplate.query("""
                SELECT sl.file_version_id, sl.revoked_at, fv.file_id, f.display_name
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.share_link_id = ? AND sl.owner_user_id = ?
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject(1, UUID.class),
                        rs.getTimestamp(2),
                        rs.getObject(3, UUID.class),
                        rs.getString(4)
                },
                shareLinkId, ownerUserId);

        if (existing.isEmpty()) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND, "share-not-found", "Share Link Not Found",
                    "The requested sharing link was not found.", "SHARE_NOT_FOUND");
        }
        if (existing.get(0)[1] != null) {
            return; // Idempotent 204.
        }

        Instant now = nowMicros();
        int updated = jdbcTemplate.update("""
                UPDATE share_links
                SET revoked_at = GREATEST(created_at, ?)
                WHERE share_link_id = ? AND owner_user_id = ? AND revoked_at IS NULL
                """, Timestamp.from(now), shareLinkId, ownerUserId);
        if (updated == 1) {
            activityService.recordShareRevoked(
                    ownerUserId, (UUID) existing.get(0)[2], (UUID) existing.get(0)[0], (String) existing.get(0)[3]);
        }
    }

    /**
     * Validates a raw public sharing token completely inside a read-only DB check.
     * Returns consistent non-disclosing 410 Gone for any expired, revoked, disabled,
     * deleted, or pruned link (404 only when token hash doesn't match any row).
     */
    @Transactional(readOnly = true)
    public PublicDownloadTarget resolvePublicShare(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > 128) {
            throw shareUnavailable();
        }
        String tokenHash = sha256Hex(rawToken.trim());
        Instant now = nowMicros();

        List<Object[]> rows = jdbcTemplate.query("""
                SELECT
                    sl.owner_user_id,
                    sl.revoked_at,
                    sl.expires_at,
                    u.account_status,
                    u.approval_status,
                    f.file_id,
                    f.folder_id,
                    f.display_name,
                    f.file_state,
                    fv.version_id,
                    fv.object_key,
                    fv.content_type,
                    fv.size_bytes,
                    fv.version_state,
                    fv.scan_status
                FROM share_links sl
                JOIN users u ON u.user_id = sl.owner_user_id
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.token_hash = ?
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject("owner_user_id", UUID.class),
                        rs.getTimestamp("revoked_at"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("account_status"),
                        rs.getString("approval_status"),
                        rs.getObject("file_id", UUID.class),
                        rs.getObject("folder_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("file_state"),
                        rs.getObject("version_id", UUID.class),
                        rs.getString("object_key"),
                        rs.getString("content_type"),
                        rs.getLong("size_bytes"),
                        rs.getString("version_state"),
                        rs.getString("scan_status")
                },
                tokenHash);

        if (rows.isEmpty()) {
            throw shareUnavailable();
        }
        Object[] r = rows.get(0);
        boolean revoked = r[1] != null;
        Instant expiresAt = (Instant) r[2];
        boolean ownerActive = "ACTIVE".equals(r[3]) && "APPROVED".equals(r[4]);
        UUID folderId = (UUID) r[6];
        boolean fileActive = "ACTIVE".equals(r[8])
                && folderHierarchyService.isFolderChainActive((UUID) r[0], folderId);
        String verState = (String) r[13];
        // A SUPERSEDED but still retained version REMAINS accessible through its valid pinned link!
        boolean versionRetained = "ACTIVE".equals(verState) || "SUPERSEDED".equals(verState);
        boolean scanClean = !malwareScanEnabled || "CLEAN".equals(r[14]);

        if (revoked || !now.isBefore(expiresAt) || !ownerActive || !fileActive || !versionRetained || !scanClean) {
            throw shareUnavailable();
        }

        return new PublicDownloadTarget(
                (UUID) r[0], (UUID) r[5], (UUID) r[9], (String) r[7],
                (String) r[10], (String) r[11], (Long) r[12], expiresAt);
    }

    private static Duration parseExpiry(String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalidParam("Expiration duration is required (1h, 24h, or 7d).");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "1h" -> Duration.ofHours(1);
            case "24h" -> Duration.ofHours(24);
            case "7d" -> Duration.ofDays(7);
            default -> throw invalidParam("Unsupported expiration duration. Choose 1h, 24h, or 7d.");
        };
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JDK 21", ex);
        }
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException shareUnavailable() {
        return new ApiException(
                HttpStatus.GONE,
                "share-unavailable",
                "Sharing Link Unavailable",
                "This sharing link is invalid, expired, or has been revoked.",
                "SHARE_UNAVAILABLE");
    }

    private static ApiException invalidParam(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
