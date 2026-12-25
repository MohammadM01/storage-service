package com.objectstorage.sharing;

import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.PasswordHasher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Application-managed revocable sharing links pinned to immutable file versions.
 *
 * Security invariants:
 * - Generates 256-bit SecureRandom tokens (URL-safe Base64, no padding).
 * - Stores ONLY the lowercase 64-char hex SHA-256 digest in {@code share_links.token_hash}.
 * - Password protection uses existing Argon2id {@link PasswordHasher} outside DB transactions.
 * - Never persists, logs, or echoes raw sharing tokens or passwords.
 * - {@code policy_revision} increments on password/access-mode/regeneration changes to immediately
 *   invalidate active browser-session access grants.
 * - Download limits are enforced atomically in PostgreSQL with optional bounded idempotency.
 */
@Service
public class ShareService {

    public static final int TOKEN_BYTES = 32; // 256 bits entropy
    public static final int MAX_PAGE_SIZE = 100;
    public static final Duration MAX_EXPIRY = Duration.ofDays(30);
    public static final Duration ACCESS_GRANT_TTL = Duration.ofMinutes(15);
    public static final int MIN_PASSWORD_LENGTH = 8;
    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int MAX_DOWNLOAD_LIMIT = 1_000_000;
    private static final Logger log = LoggerFactory.getLogger(ShareService.class);
    private static final Duration MIN_SAFE_REDEMPTION_RETENTION = Duration.ofHours(1);

    public static final Set<String> VALID_ACCESS_MODES = Set.of(
            "PREVIEW_AND_DOWNLOAD",
            "PREVIEW_ONLY",
            "DOWNLOAD_ONLY"
    );

    public static final Set<String> INLINE_PREVIEW_MIMES = Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "application/pdf",
            "video/mp4",
            "text/plain",
            "text/csv"
    );

    public static final Set<String> CLIENT_DOCUMENT_PREVIEW_MIMES = Set.of(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ActivityService activityService;
    private final FolderHierarchyService folderHierarchyService;
    private final PasswordHasher passwordHasher;
    private final Clock clock;
    private final String publicBaseUrl;
    private final boolean malwareScanEnabled;
    private final Duration idempotencyReplayWindow;
    private final Duration redemptionRetention;
    private final int redemptionCleanupBatchSize;
    private final boolean redemptionCleanupEnabled;
    private final SecureRandom secureRandom = new SecureRandom();

    ShareService(JdbcTemplate jdbcTemplate,
                 PlatformTransactionManager txManager,
                 ActivityService activityService,
                 FolderHierarchyService folderHierarchyService,
                 PasswordHasher passwordHasher,
                 Clock clock,
                 @Value("${app.sharing.public-base-url:http://localhost:5174}") String publicBaseUrl,
                 @Value("${malware.scan.enabled:true}") boolean malwareScanEnabled,
                 @Value("${app.sharing.idempotency-replay-window-minutes:5}") int replayWindowMinutes,
                 @Value("${app.sharing.redemption-retention-hours:168}") int redemptionRetentionHours,
                 @Value("${app.sharing.redemption-cleanup-batch-size:500}") int redemptionCleanupBatchSize,
                 @Value("${app.sharing.redemption-cleanup-enabled:true}") boolean redemptionCleanupEnabled) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.txTemplate = new TransactionTemplate(Objects.requireNonNull(txManager));
        this.activityService = Objects.requireNonNull(activityService);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.clock = Objects.requireNonNull(clock);
        String trimmed = publicBaseUrl != null ? publicBaseUrl.trim() : "";
        this.publicBaseUrl = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        this.malwareScanEnabled = malwareScanEnabled;
        int clampedReplayMins = Math.max(1, Math.min(replayWindowMinutes, 30));
        this.idempotencyReplayWindow = Duration.ofMinutes(clampedReplayMins);
        long safeHours = Math.max(1L, redemptionRetentionHours);
        this.redemptionRetention = Duration.ofHours(safeHours);
        this.redemptionCleanupBatchSize = Math.max(1, Math.min(redemptionCleanupBatchSize, 1000));
        this.redemptionCleanupEnabled = redemptionCleanupEnabled;
    }

    public record CreateShareCommand(
            UUID ownerUserId,
            UUID fileId,
            UUID versionId,
            String expiresIn,
            Instant customExpiresAt,
            String accessMode,
            Integer maxDownloads,
            String password,
            String confirmPassword
    ) {
        @Override
        public String toString() {
            return "CreateShareCommand{fileId=" + fileId + ", accessMode=" + accessMode
                    + ", maxDownloads=" + maxDownloads + ", password=" + (password != null ? "[REDACTED]" : "none") + "}";
        }
    }

    public record UpdateShareCommand(
            UUID ownerUserId,
            UUID shareLinkId,
            String expiresIn,
            Instant customExpiresAt,
            String accessMode,
            boolean updateMaxDownloads,
            Integer maxDownloads,
            String newPassword,
            String confirmPassword,
            boolean removePassword
    ) {
        @Override
        public String toString() {
            return "UpdateShareCommand{shareLinkId=" + shareLinkId + ", accessMode=" + accessMode
                    + ", updateMaxDownloads=" + updateMaxDownloads
                    + ", newPassword=" + (newPassword != null ? "[REDACTED]" : "none")
                    + ", removePassword=" + removePassword + "}";
        }
    }

    public record CreateShareResult(
            UUID shareLinkId,
            UUID fileId,
            String displayName,
            UUID versionId,
            int versionNumber,
            String shareUrl,
            Instant createdAt,
            Instant expiresAt,
            String accessMode,
            boolean passwordProtected,
            Integer maxDownloads,
            int downloadsConsumed,
            Integer remainingDownloads,
            long policyRevision
    ) {
        @Override
        public String toString() {
            return "CreateShareResult{shareLinkId=" + shareLinkId + ", versionId=" + versionId + ", shareUrl=[REDACTED]}";
        }
    }

    public record ShareLinkItemDto(
            UUID shareLinkId,
            UUID fileId,
            String displayName,
            String contentType,
            long sizeBytes,
            UUID versionId,
            int versionNumber,
            String versionState,
            String status,
            String accessMode,
            boolean passwordProtected,
            Integer maxDownloads,
            int downloadsConsumed,
            Integer remainingDownloads,
            long viewCount,
            Instant createdAt,
            Instant expiresAt,
            Instant revokedAt,
            Instant lastAccessedAt,
            long versionPublicDownloads,
            long policyRevision
    ) {
    }

    public record ShareStatusCountsDto(
            long all,
            long active,
            long expired,
            long exhausted,
            long revoked
    ) {
    }

    public record ShareLinkPageDto(
            List<ShareLinkItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages,
            ShareStatusCountsDto counts
    ) {
    }

    public record PublicShareSnapshot(
            UUID shareLinkId,
            UUID ownerUserId,
            UUID fileId,
            UUID versionId,
            int versionNumber,
            String displayName,
            String objectKey,
            String contentType,
            long sizeBytes,
            String accessMode,
            boolean passwordProtected,
            String passwordHash,
            long policyRevision,
            Instant expiresAt,
            Integer maxDownloads,
            int downloadsConsumed,
            long viewCount
    ) {
        public Integer remainingDownloads() {
            if (maxDownloads == null) {
                return null;
            }
            return Math.max(0, maxDownloads - downloadsConsumed);
        }

        public boolean canPreview() {
            return "PREVIEW_AND_DOWNLOAD".equals(accessMode) || "PREVIEW_ONLY".equals(accessMode);
        }

        public boolean canDownload() {
            return "PREVIEW_AND_DOWNLOAD".equals(accessMode) || "DOWNLOAD_ONLY".equals(accessMode);
        }

        public String normalizedMime() {
            if (contentType == null) {
                return "application/octet-stream";
            }
            return contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        }

        public boolean previewSupported() {
            String mime = normalizedMime();
            return INLINE_PREVIEW_MIMES.contains(mime) || CLIENT_DOCUMENT_PREVIEW_MIMES.contains(mime);
        }

        @Override
        public String toString() {
            return "PublicShareSnapshot{shareLinkId=" + shareLinkId + ", fileId=" + fileId
                    + ", passwordProtected=" + passwordProtected + "}";
        }
    }

    public record PublicDownloadTarget(
            UUID shareLinkId,
            UUID ownerUserId,
            UUID fileId,
            UUID versionId,
            String displayName,
            String objectKey,
            String contentType,
            long sizeBytes,
            Instant expiresAt,
            Integer maxDownloads,
            int downloadsConsumed,
            Integer remainingDownloads,
            boolean alreadyRedeemed
    ) {
        @Override
        public String toString() {
            return "PublicDownloadTarget{shareLinkId=" + shareLinkId + ", fileId=" + fileId
                    + ", versionId=" + versionId + "}";
        }
    }

    public record PublicShareMetaDto(
            boolean locked,
            boolean passwordProtected,
            String displayName,
            String contentType,
            long sizeBytes,
            Integer versionNumber,
            String accessMode,
            boolean canPreview,
            boolean canDownload,
            boolean previewSupported,
            boolean downloadExhausted,
            Integer maxDownloads,
            Integer downloadsConsumed,
            Integer remainingDownloads,
            Instant expiresAt,
            Instant grantExpiresAt
    ) {
    }

    /**
     * Legacy convenience overload preserving existing internal callers.
     */
    public CreateShareResult createShare(UUID ownerUserId, UUID fileId, UUID requestedVersionId, String expiresIn) {
        return createShare(new CreateShareCommand(
                ownerUserId, fileId, requestedVersionId, expiresIn, null,
                "PREVIEW_AND_DOWNLOAD", null, null, null));
    }

    /**
     * Creates a new share link. Password hashing runs BEFORE acquiring a DB transaction.
     */
    public CreateShareResult createShare(CreateShareCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        Objects.requireNonNull(cmd.ownerUserId(), "ownerUserId must not be null");
        Objects.requireNonNull(cmd.fileId(), "fileId must not be null");

        String accessMode = normalizeAccessMode(cmd.accessMode());
        Integer maxDownloads = validateMaxDownloads(cmd.maxDownloads());
        Instant now = nowMicros();
        Instant expiresAt = resolveExpiryInstant(now, cmd.expiresIn(), cmd.customExpiresAt());

        String rawPasswordHash = null;
        if (cmd.password() != null && !cmd.password().isEmpty()) {
            validatePasswordPair(cmd.password(), cmd.confirmPassword());
            EncodedPassword encoded = passwordHasher.encode(cmd.password());
            rawPasswordHash = encoded.value();
        }
        final String passwordHash = rawPasswordHash;

        return Objects.requireNonNull(txTemplate.execute(
                status -> insertShareTransactional(cmd, accessMode, maxDownloads, passwordHash, now, expiresAt)));
    }

    private CreateShareResult insertShareTransactional(CreateShareCommand cmd,
                                                         String accessMode,
                                                         Integer maxDownloads,
                                                         String passwordHash,
                                                         Instant now,
                                                         Instant expiresAt) {
        List<Object[]> rows;
        String scanFilter = malwareScanEnabled
                ? " AND fv.scan_status = 'CLEAN' "
                : " AND fv.scan_status IN ('CLEAN', 'SKIPPED') ";
        if (cmd.versionId() != null) {
            rows = jdbcTemplate.query("""
                    SELECT f.display_name, fv.version_id, fv.version_number, f.folder_id
                    FROM files f
                    JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                    WHERE f.file_id = ? AND f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                      AND fv.version_id = ? AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                    """ + scanFilter,
                    (rs, rowNum) -> new Object[]{
                            rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getObject(4, UUID.class)},
                    cmd.fileId(), cmd.ownerUserId(), cmd.versionId());
        } else {
            rows = jdbcTemplate.query("""
                    SELECT f.display_name, fv.version_id, fv.version_number, f.folder_id
                    FROM files f
                    JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                    WHERE f.file_id = ? AND f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                      AND fv.version_state = 'ACTIVE'
                    """ + scanFilter,
                    (rs, rowNum) -> new Object[]{
                            rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getObject(4, UUID.class)},
                    cmd.fileId(), cmd.ownerUserId());
        }

        if (rows.isEmpty() || !folderHierarchyService.isFolderChainActive(
                cmd.ownerUserId(), (UUID) rows.get(0)[3])) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND, "file-not-found", "File Not Found",
                    "The requested file or version was not found.", "FILE_NOT_FOUND");
        }

        String displayName = (String) rows.get(0)[0];
        UUID versionId = (UUID) rows.get(0)[1];
        int versionNumber = (Integer) rows.get(0)[2];

        String rawToken = generateRawToken();
        String tokenHash = sha256Hex(rawToken);
        UUID shareLinkId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO share_links (
                    share_link_id, owner_user_id, file_version_id, token_hash,
                    expires_at, revoked_at, created_at,
                    password_hash, access_mode, max_downloads, downloads_consumed,
                    view_count, policy_revision, last_accessed_at
                ) VALUES (?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, 0, 0, 0, NULL)
                """,
                shareLinkId, cmd.ownerUserId(), versionId, tokenHash,
                Timestamp.from(expiresAt), Timestamp.from(now),
                passwordHash, accessMode, maxDownloads);

        activityService.recordShareCreated(cmd.ownerUserId(), cmd.fileId(), versionId, displayName);

        String shareUrl = publicBaseUrl + "/s/" + rawToken;
        return new CreateShareResult(
                shareLinkId, cmd.fileId(), displayName, versionId, versionNumber, shareUrl,
                now, expiresAt, accessMode, passwordHash != null, maxDownloads, 0, maxDownloads, 0L);
    }

    /**
     * Updates share settings (permissions, expiration, download limit, password).
     * Password hashing runs outside the DB transaction. Increments {@code policy_revision}
     * whenever policy/password changes so existing browser-session grants are invalidated immediately.
     */
    public ShareLinkItemDto updateShareSettings(UpdateShareCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        Objects.requireNonNull(cmd.ownerUserId(), "ownerUserId must not be null");
        Objects.requireNonNull(cmd.shareLinkId(), "shareLinkId must not be null");

        if (cmd.removePassword() && cmd.newPassword() != null && !cmd.newPassword().isEmpty()) {
            throw invalidParam("Cannot set a new password and remove password at the same time.");
        }

        String newAccessMode = cmd.accessMode() != null ? normalizeAccessMode(cmd.accessMode()) : null;
        Integer validatedMaxDownloads = cmd.updateMaxDownloads() ? validateMaxDownloads(cmd.maxDownloads()) : null;

        String rawNewPasswordHash = null;
        if (cmd.newPassword() != null && !cmd.newPassword().isEmpty()) {
            validatePasswordPair(cmd.newPassword(), cmd.confirmPassword());
            rawNewPasswordHash = passwordHasher.encode(cmd.newPassword()).value();
        }
        final String newPasswordHash = rawNewPasswordHash;

        return Objects.requireNonNull(txTemplate.execute(
                status -> updateShareSettingsTransactional(cmd, newAccessMode, validatedMaxDownloads, newPasswordHash)));
    }

    private ShareLinkItemDto updateShareSettingsTransactional(UpdateShareCommand cmd,
                                                                String newAccessMode,
                                                                Integer validatedMaxDownloads,
                                                                String newPasswordHash) {
        Instant now = nowMicros();
        List<Object[]> rows = jdbcTemplate.query("""
                SELECT sl.share_link_id, sl.revoked_at, sl.expires_at, sl.access_mode,
                       sl.password_hash, sl.max_downloads, sl.downloads_consumed,
                       sl.policy_revision, f.file_state, fv.version_state
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.share_link_id = ? AND sl.owner_user_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject("share_link_id", UUID.class),
                        rs.getTimestamp("revoked_at"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("access_mode"),
                        rs.getString("password_hash"),
                        rs.getObject("max_downloads", Integer.class),
                        rs.getInt("downloads_consumed"),
                        rs.getLong("policy_revision"),
                        rs.getString("file_state"),
                        rs.getString("version_state")
                },
                cmd.shareLinkId(), cmd.ownerUserId());

        if (rows.isEmpty()) {
            throw shareNotFound();
        }
        Object[] r = rows.get(0);
        boolean revoked = r[1] != null;
        Instant currentExpiresAt = (Instant) r[2];
        String currentAccessMode = (String) r[3];
        String currentPasswordHash = (String) r[4];
        Integer currentMaxDownloads = (Integer) r[5];
        int downloadsConsumed = (Integer) r[6];
        long currentRevision = (Long) r[7];
        String fileState = (String) r[8];
        String versionState = (String) r[9];

        if (revoked || !"ACTIVE".equals(fileState)
                || (!"ACTIVE".equals(versionState) && !"SUPERSEDED".equals(versionState))) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "share-revoked", "Share Link Revoked",
                    "Revoked or unavailable share links cannot be modified or reactivated.", "SHARE_REVOKED");
        }
        if (!now.isBefore(currentExpiresAt)) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "share-expired", "Share Link Expired",
                    "Expired share links cannot be extended or modified. Create a new share link instead.",
                    "SHARE_EXPIRED");
        }

        Instant targetExpiresAt = currentExpiresAt;
        if ((cmd.expiresIn() != null && !cmd.expiresIn().isBlank()) || cmd.customExpiresAt() != null) {
            targetExpiresAt = resolveExpiryInstant(now, cmd.expiresIn(), cmd.customExpiresAt());
        }

        String targetAccessMode = newAccessMode != null ? newAccessMode : currentAccessMode;

        Integer targetMaxDownloads = currentMaxDownloads;
        if (cmd.updateMaxDownloads()) {
            if (validatedMaxDownloads != null && validatedMaxDownloads < downloadsConsumed) {
                throw new ApiException(
                        HttpStatus.CONFLICT, "invalid-download-limit", "Invalid Download Limit",
                        "Maximum downloads cannot be lower than downloads already consumed (" + downloadsConsumed + ").",
                        "INVALID_DOWNLOAD_LIMIT");
            }
            targetMaxDownloads = validatedMaxDownloads;
        }

        String targetPasswordHash = currentPasswordHash;
        boolean passwordChanged = false;
        if (cmd.removePassword()) {
            passwordChanged = currentPasswordHash != null;
            targetPasswordHash = null;
        } else if (newPasswordHash != null) {
            passwordChanged = true;
            targetPasswordHash = newPasswordHash;
        }

        boolean bumpRevision = passwordChanged
                || !targetAccessMode.equals(currentAccessMode)
                || !targetExpiresAt.equals(currentExpiresAt)
                || !Objects.equals(targetMaxDownloads, currentMaxDownloads);
        long targetRevision = bumpRevision ? currentRevision + 1L : currentRevision;

        jdbcTemplate.update("""
                UPDATE share_links
                SET expires_at = ?,
                    access_mode = ?,
                    max_downloads = ?,
                    password_hash = ?,
                    policy_revision = ?
                WHERE share_link_id = ? AND owner_user_id = ?
                """,
                Timestamp.from(targetExpiresAt),
                targetAccessMode,
                targetMaxDownloads,
                targetPasswordHash,
                targetRevision,
                cmd.shareLinkId(),
                cmd.ownerUserId());

        return fetchShareItemForOwner(cmd.ownerUserId(), cmd.shareLinkId(), now);
    }

    /**
     * Rotates the share link token while preserving settings, returning the new raw URL strictly once.
     * Bumps {@code policy_revision} so all previous browser-session grants become invalid.
     */
    @Transactional
    public CreateShareResult regenerateShareLink(UUID ownerUserId, UUID shareLinkId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(shareLinkId, "shareLinkId must not be null");
        Instant now = nowMicros();

        List<Object[]> rows = jdbcTemplate.query("""
                SELECT sl.share_link_id, sl.revoked_at, sl.expires_at, sl.created_at,
                       sl.access_mode, sl.password_hash IS NOT NULL, sl.max_downloads,
                       sl.downloads_consumed, sl.policy_revision,
                       f.file_id, f.display_name, f.file_state,
                       fv.version_id, fv.version_number, fv.version_state
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.share_link_id = ? AND sl.owner_user_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject("share_link_id", UUID.class),
                        rs.getTimestamp("revoked_at"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("access_mode"),
                        rs.getBoolean(6),
                        rs.getObject("max_downloads", Integer.class),
                        rs.getInt("downloads_consumed"),
                        rs.getLong("policy_revision"),
                        rs.getObject("file_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("file_state"),
                        rs.getObject("version_id", UUID.class),
                        rs.getInt("version_number"),
                        rs.getString("version_state")
                },
                shareLinkId, ownerUserId);

        if (rows.isEmpty()) {
            throw shareNotFound();
        }
        Object[] r = rows.get(0);
        boolean revoked = r[1] != null;
        Instant expiresAt = (Instant) r[2];
        String fileState = (String) r[11];
        String versionState = (String) r[14];
        if (revoked || !"ACTIVE".equals(fileState)
                || (!"ACTIVE".equals(versionState) && !"SUPERSEDED".equals(versionState))) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "share-revoked", "Share Link Revoked",
                    "Revoked or unavailable share links cannot be regenerated.", "SHARE_REVOKED");
        }
        if (!now.isBefore(expiresAt)) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "share-expired", "Share Link Expired",
                    "Expired share links cannot be regenerated. Create a new share link instead.",
                    "SHARE_EXPIRED");
        }

        String rawToken = generateRawToken();
        String newTokenHash = sha256Hex(rawToken);
        long newRevision = (Long) r[8] + 1L;

        jdbcTemplate.update("""
                UPDATE share_links
                SET token_hash = ?, policy_revision = ?
                WHERE share_link_id = ? AND owner_user_id = ?
                """, newTokenHash, newRevision, shareLinkId, ownerUserId);

        Integer maxDownloads = (Integer) r[6];
        int consumed = (Integer) r[7];
        Integer remaining = maxDownloads != null ? Math.max(0, maxDownloads - consumed) : null;
        return new CreateShareResult(
                shareLinkId,
                (UUID) r[9],
                (String) r[10],
                (UUID) r[12],
                (Integer) r[13],
                publicBaseUrl + "/s/" + rawToken,
                (Instant) r[3],
                expiresAt,
                (String) r[4],
                (Boolean) r[5],
                maxDownloads,
                consumed,
                remaining,
                newRevision);
    }

    @Transactional(readOnly = true)
    public ShareLinkPageDto listShares(UUID ownerUserId, int page, int size) {
        return listShares(ownerUserId, page, size, "ALL", null, "NEWEST");
    }

    @Transactional(readOnly = true)
    public ShareLinkPageDto listShares(UUID ownerUserId,
                                       int page,
                                       int size,
                                       String statusFilter,
                                       String searchQuery,
                                       String sortBy) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (page < 1) {
            throw invalidParam("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }

        Instant now = nowMicros();
        Timestamp nowTs = Timestamp.from(now);

        String normalizedStatus = statusFilter == null || statusFilter.isBlank()
                ? "ALL"
                : statusFilter.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ALL", "ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED").contains(normalizedStatus)) {
            throw invalidParam("Unsupported status filter. Use ALL, ACTIVE, EXPIRED, EXHAUSTED, or REVOKED.");
        }

        String trimmedQ = searchQuery == null ? "" : searchQuery.trim();
        String likePattern = trimmedQ.isEmpty()
                ? null
                : "%" + trimmedQ.toLowerCase(Locale.ROOT)
                        .replace("\\", "\\\\")
                        .replace("%", "\\%")
                        .replace("_", "\\_") + "%";

        // Compute status counts across all owner shares for tabs.
        ShareStatusCountsDto counts = jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) AS cnt_all,
                    COUNT(*) FILTER (WHERE sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                        AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                        AND sl.expires_at > ?
                        AND (sl.max_downloads IS NULL OR sl.downloads_consumed < sl.max_downloads)) AS cnt_active,
                    COUNT(*) FILTER (WHERE sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                        AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                        AND sl.expires_at <= ?) AS cnt_expired,
                    COUNT(*) FILTER (WHERE sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                        AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                        AND sl.expires_at > ?
                        AND sl.max_downloads IS NOT NULL
                        AND sl.downloads_consumed >= sl.max_downloads) AS cnt_exhausted,
                    COUNT(*) FILTER (WHERE sl.revoked_at IS NOT NULL OR f.file_state <> 'ACTIVE'
                        OR fv.version_state NOT IN ('ACTIVE', 'SUPERSEDED')) AS cnt_revoked
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                WHERE sl.owner_user_id = ?
                """,
                (rs, rowNum) -> new ShareStatusCountsDto(
                        rs.getLong("cnt_all"),
                        rs.getLong("cnt_active"),
                        rs.getLong("cnt_expired"),
                        rs.getLong("cnt_exhausted"),
                        rs.getLong("cnt_revoked")),
                nowTs, nowTs, nowTs, ownerUserId);

        StringBuilder where = new StringBuilder(" WHERE sl.owner_user_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ownerUserId);

        if (likePattern != null) {
            where.append(" AND LOWER(f.display_name) LIKE ? ESCAPE '\\' ");
            params.add(likePattern);
        }

        switch (normalizedStatus) {
            case "ACTIVE" -> {
                where.append("""
                         AND sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                         AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                         AND sl.expires_at > ?
                         AND (sl.max_downloads IS NULL OR sl.downloads_consumed < sl.max_downloads)
                        """);
                params.add(nowTs);
            }
            case "EXPIRED" -> {
                where.append("""
                         AND sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                         AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                         AND sl.expires_at <= ?
                        """);
                params.add(nowTs);
            }
            case "EXHAUSTED" -> {
                where.append("""
                         AND sl.revoked_at IS NULL AND f.file_state = 'ACTIVE'
                         AND fv.version_state IN ('ACTIVE', 'SUPERSEDED')
                         AND sl.expires_at > ?
                         AND sl.max_downloads IS NOT NULL
                         AND sl.downloads_consumed >= sl.max_downloads
                        """);
                params.add(nowTs);
            }
            case "REVOKED" -> where.append("""
                     AND (sl.revoked_at IS NOT NULL OR f.file_state <> 'ACTIVE'
                          OR fv.version_state NOT IN ('ACTIVE', 'SUPERSEDED'))
                    """);
            default -> {
            }
        }

        Long totalBoxed = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM share_links sl
                JOIN file_versions fv ON fv.version_id = sl.file_version_id AND fv.owner_user_id = sl.owner_user_id
                JOIN files f ON f.file_id = fv.file_id AND f.owner_user_id = sl.owner_user_id
                """ + where, Long.class, params.toArray());
        long total = totalBoxed != null ? totalBoxed : 0L;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new ShareLinkPageDto(List.of(), page, size, total, totalPages, counts);
        }

        String orderBy = switch (sortBy == null ? "NEWEST" : sortBy.trim().toUpperCase(Locale.ROOT)) {
            case "OLDEST" -> "sl.created_at ASC, sl.share_link_id ASC";
            case "EXPIRING_SOON" -> "sl.expires_at ASC, sl.share_link_id ASC";
            case "MOST_DOWNLOADED" -> "sl.downloads_consumed DESC, sl.created_at DESC, sl.share_link_id ASC";
            case "MOST_VIEWED" -> "sl.view_count DESC, sl.created_at DESC, sl.share_link_id ASC";
            case "NAME_ASC" -> "LOWER(f.display_name) ASC, sl.created_at DESC, sl.share_link_id ASC";
            default -> "sl.created_at DESC, sl.share_link_id ASC";
        };

        List<Object> queryParams = new ArrayList<>(params);
        queryParams.add(size);
        queryParams.add(offset);

        List<ShareLinkItemDto> items = jdbcTemplate.query("""
                SELECT
                    sl.share_link_id,
                    f.file_id,
                    f.display_name,
                    fv.content_type,
                    fv.size_bytes,
                    fv.version_id,
                    fv.version_number,
                    fv.version_state,
                    f.file_state,
                    sl.access_mode,
                    (sl.password_hash IS NOT NULL) AS password_protected,
                    sl.max_downloads,
                    sl.downloads_consumed,
                    sl.view_count,
                    sl.policy_revision,
                    sl.created_at,
                    sl.expires_at,
                    sl.revoked_at,
                    sl.last_accessed_at,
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
                """ + where + " ORDER BY " + orderBy + " LIMIT ? OFFSET ?",
                (rs, rowNum) -> mapShareLinkItem(rs, now),
                queryParams.toArray());

        return new ShareLinkPageDto(items, page, size, total, totalPages, counts);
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
            throw shareNotFound();
        }
        if (existing.get(0)[1] != null) {
            return; // Idempotent 204.
        }

        Instant now = nowMicros();
        int updated = jdbcTemplate.update("""
                UPDATE share_links
                SET revoked_at = GREATEST(created_at, ?),
                    policy_revision = policy_revision + 1
                WHERE share_link_id = ? AND owner_user_id = ? AND revoked_at IS NULL
                """, Timestamp.from(now), shareLinkId, ownerUserId);
        if (updated == 1) {
            activityService.recordShareRevoked(
                    ownerUserId, (UUID) existing.get(0)[2], (UUID) existing.get(0)[0], (String) existing.get(0)[3]);
        }
    }

    /**
     * Loads and validates the current state of a public share link without modifying counters.
     * Enforces revocation, expiration, active owner, active file, active ancestor folder chain,
     * retained version, and malware-CLEAN gates.
     */
    @Transactional(readOnly = true)
    public PublicShareSnapshot loadValidSnapshot(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > 128) {
            throw shareUnavailable();
        }
        String tokenHash = sha256Hex(rawToken.trim());
        Instant now = nowMicros();

        List<PublicShareSnapshot> rows = jdbcTemplate.query("""
                SELECT
                    sl.share_link_id,
                    sl.owner_user_id,
                    sl.revoked_at,
                    sl.expires_at,
                    sl.access_mode,
                    sl.password_hash,
                    sl.policy_revision,
                    sl.max_downloads,
                    sl.downloads_consumed,
                    sl.view_count,
                    u.account_status,
                    u.approval_status,
                    f.file_id,
                    f.folder_id,
                    f.display_name,
                    f.file_state,
                    fv.version_id,
                    fv.version_number,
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
                (rs, rowNum) -> {
                    boolean revoked = rs.getTimestamp("revoked_at") != null;
                    Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
                    boolean ownerActive = "ACTIVE".equals(rs.getString("account_status"))
                            && "APPROVED".equals(rs.getString("approval_status"));
                    UUID ownerUserId = rs.getObject("owner_user_id", UUID.class);
                    UUID folderId = rs.getObject("folder_id", UUID.class);
                    boolean fileActive = "ACTIVE".equals(rs.getString("file_state"))
                            && folderHierarchyService.isFolderChainActive(ownerUserId, folderId);
                    String verState = rs.getString("version_state");
                    boolean versionRetained = "ACTIVE".equals(verState) || "SUPERSEDED".equals(verState);
                    String scanStatus = rs.getString("scan_status");
                    boolean scanClean = malwareScanEnabled
                            ? "CLEAN".equals(scanStatus)
                            : ("CLEAN".equals(scanStatus) || "SKIPPED".equals(scanStatus));
                    if (revoked || !now.isBefore(expiresAt) || !ownerActive || !fileActive
                            || !versionRetained || !scanClean) {
                        return null;
                    }
                    String pwHash = rs.getString("password_hash");
                    return new PublicShareSnapshot(
                            rs.getObject("share_link_id", UUID.class),
                            ownerUserId,
                            rs.getObject("file_id", UUID.class),
                            rs.getObject("version_id", UUID.class),
                            rs.getInt("version_number"),
                            rs.getString("display_name"),
                            rs.getString("object_key"),
                            rs.getString("content_type"),
                            rs.getLong("size_bytes"),
                            rs.getString("access_mode"),
                            pwHash != null && !pwHash.isEmpty(),
                            pwHash,
                            rs.getLong("policy_revision"),
                            expiresAt,
                            rs.getObject("max_downloads", Integer.class),
                            rs.getInt("downloads_consumed"),
                            rs.getLong("view_count"));
                },
                tokenHash);

        if (rows.isEmpty() || rows.get(0) == null) {
            throw shareUnavailable();
        }
        return rows.get(0);
    }

    /**
     * Backward-compatible resolver for direct/unprotected links.
     */
    @Transactional(readOnly = true)
    public PublicDownloadTarget resolvePublicShare(String rawToken) {
        PublicShareSnapshot s = loadValidSnapshot(rawToken);
        return new PublicDownloadTarget(
                s.shareLinkId(), s.ownerUserId(), s.fileId(), s.versionId(),
                s.displayName(), s.objectKey(), s.contentType(), s.sizeBytes(),
                s.expiresAt(), s.maxDownloads(), s.downloadsConsumed(), s.remainingDownloads(), false);
    }

    /**
     * Verifies a submitted share password using Argon2id outside any DB transaction.
     */
    public boolean verifySharePassword(PublicShareSnapshot snapshot, String rawPassword) {
        if (!snapshot.passwordProtected()) {
            return true;
        }
        if (rawPassword == null || rawPassword.isEmpty() || rawPassword.length() > MAX_PASSWORD_LENGTH) {
            return false;
        }
        return passwordHasher.matchesRawHash(rawPassword, snapshot.passwordHash());
    }

    /**
     * Records a single authorized share page view strictly after authorization succeeds.
     */
    @Transactional
    public void recordAuthorizedView(UUID shareLinkId) {
        Instant now = nowMicros();
        jdbcTemplate.update("""
                UPDATE share_links
                SET view_count = view_count + 1,
                    last_accessed_at = GREATEST(created_at, ?)
                WHERE share_link_id = ?
                  AND revoked_at IS NULL
                  AND expires_at > ?
                """, Timestamp.from(now), shareLinkId, Timestamp.from(now));
    }

    /**
     * Atomically validates link state and consumes one download authorization (unless the
     * optional bounded idempotency key was already redeemed for this share link).
     */
    @Transactional
    public PublicDownloadTarget consumeDownloadAuthorization(String rawToken,
                                                             boolean passwordGrantValid,
                                                             String rawIdempotencyKey) {
        PublicShareSnapshot s = loadValidSnapshot(rawToken);
        if (s.passwordProtected() && !passwordGrantValid) {
            throw sharePasswordRequired();
        }
        if (!s.canDownload()) {
            throw shareDownloadForbidden();
        }

        String idempotencyKey = sanitizeIdempotencyKey(rawIdempotencyKey);
        Instant now = nowMicros();
        Timestamp nowTs = Timestamp.from(now);

        if (idempotencyKey != null) {
            int inserted = jdbcTemplate.update("""
                    INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT (share_link_id, idempotency_key) DO NOTHING
                    """, s.shareLinkId(), idempotencyKey, nowTs);
            if (inserted == 0) {
                // Retry of an already-authorized download request — bound strictly to the short replay window
                // so a saved Idempotency-Key can NEVER harvest unlimited fresh URLs after exhaustion or delay.
                Timestamp existingCreatedAt = jdbcTemplate.queryForObject("""
                        SELECT created_at
                        FROM share_download_redemptions
                        WHERE share_link_id = ? AND idempotency_key = ?
                        """, Timestamp.class, s.shareLinkId(), idempotencyKey);
                if (existingCreatedAt == null
                        || existingCreatedAt.toInstant().plus(idempotencyReplayWindow).isBefore(now)) {
                    throw shareIdempotencyExpired();
                }
                return new PublicDownloadTarget(
                        s.shareLinkId(), s.ownerUserId(), s.fileId(), s.versionId(),
                        s.displayName(), s.objectKey(), s.contentType(), s.sizeBytes(),
                        s.expiresAt(), s.maxDownloads(), s.downloadsConsumed(), s.remainingDownloads(), true);
            }
        }

        int updated = jdbcTemplate.update("""
                UPDATE share_links
                SET downloads_consumed = downloads_consumed + 1,
                    last_accessed_at = GREATEST(created_at, ?)
                WHERE share_link_id = ?
                  AND policy_revision = ?
                  AND revoked_at IS NULL
                  AND expires_at > ?
                  AND access_mode IN ('PREVIEW_AND_DOWNLOAD', 'DOWNLOAD_ONLY')
                  AND (max_downloads IS NULL OR downloads_consumed < max_downloads)
                """, nowTs, s.shareLinkId(), s.policyRevision(), nowTs);

        if (updated == 0) {
            // Re-check whether the share was exhausted versus revoked/expired/modified concurrently.
            List<Object[]> check = jdbcTemplate.query("""
                    SELECT revoked_at, expires_at, max_downloads, downloads_consumed, access_mode, policy_revision
                    FROM share_links
                    WHERE share_link_id = ?
                    """,
                    (rs, rowNum) -> new Object[]{
                            rs.getTimestamp("revoked_at"),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getObject("max_downloads", Integer.class),
                            rs.getInt("downloads_consumed"),
                            rs.getString("access_mode"),
                            rs.getLong("policy_revision")
                    },
                    s.shareLinkId());
            if (!check.isEmpty()) {
                Object[] c = check.get(0);
                boolean revoked = c[0] != null;
                Instant exp = (Instant) c[1];
                Integer max = (Integer) c[2];
                int consumed = (Integer) c[3];
                String mode = (String) c[4];
                if (!revoked && now.isBefore(exp) && !"PREVIEW_ONLY".equals(mode)
                        && max != null && consumed >= max) {
                    throw shareDownloadExhausted();
                }
            }
            throw shareUnavailable();
        }

        int newConsumed = s.downloadsConsumed() + 1;
        Integer remaining = s.maxDownloads() != null ? Math.max(0, s.maxDownloads() - newConsumed) : null;
        return new PublicDownloadTarget(
                s.shareLinkId(), s.ownerUserId(), s.fileId(), s.versionId(),
                s.displayName(), s.objectKey(), s.contentType(), s.sizeBytes(),
                s.expiresAt(), s.maxDownloads(), newConsumed, remaining, false);
    }

    /**
     * Compensating rollback called strictly when storage signing or object stream setup fails
     * AFTER a fresh download authorization was incremented (never called for idempotent replays
     * or after a URL/nonce has already been handed to the client).
     */
    @Transactional
    public void releaseFailedDownloadAuthorization(UUID shareLinkId, String rawIdempotencyKey) {
        String idempotencyKey = sanitizeIdempotencyKey(rawIdempotencyKey);
        if (idempotencyKey != null) {
            jdbcTemplate.update("""
                    DELETE FROM share_download_redemptions
                    WHERE share_link_id = ? AND idempotency_key = ?
                    """, shareLinkId, idempotencyKey);
        }
        jdbcTemplate.update("""
                UPDATE share_links
                SET downloads_consumed = GREATEST(0, downloads_consumed - 1)
                WHERE share_link_id = ?
                """, shareLinkId);
    }

    /**
     * Scheduled hourly bounded cleanup for non-cloud deployments (disabled in cloud profile
     * where {@code GET /api/internal/maintenance} invokes {@link #cleanupOldRedemptionsBatch()}).
     */
    @Scheduled(cron = "${app.sharing.redemption-cleanup-cron:0 15 * * * *}")
    void scheduledCleanupOldRedemptions() {
        if (!redemptionCleanupEnabled) {
            return;
        }
        try {
            int deleted = cleanupOldRedemptionsBatch();
            if (deleted > 0) {
                log.info("Pruned {} expired share download idempotency record(s).", deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("Scheduled share redemption cleanup failed safely (reason={}).",
                    ex.getClass().getSimpleName());
        }
    }

    /**
     * Cleans up expired share download idempotency records using configured retention and batch size.
     * Never modifies {@code share_links.downloads_consumed}, {@code expires_at}, or {@code revoked_at}.
     */
    @Transactional
    public int cleanupOldRedemptionsBatch() {
        return cleanupOldRedemptions(redemptionRetention, redemptionCleanupBatchSize);
    }

    /**
     * Bounded, concurrency-safe cleanup helper for old download idempotency keys (zero PII stored).
     * Enforces a strict {@code >= 1 hour} retention floor so active retry windows are never pruned.
     */
    @Transactional
    public int cleanupOldRedemptions(Duration retention, int batchSize) {
        Objects.requireNonNull(retention, "retention must not be null");
        Duration safeRetention = retention.compareTo(MIN_SAFE_REDEMPTION_RETENTION) < 0
                ? MIN_SAFE_REDEMPTION_RETENTION
                : retention;
        int safeBatch = Math.max(1, Math.min(batchSize, 1000));
        Instant cutoff = nowMicros().minus(safeRetention);
        return jdbcTemplate.update("""
                DELETE FROM share_download_redemptions
                WHERE (share_link_id, idempotency_key) IN (
                    SELECT share_link_id, idempotency_key
                    FROM share_download_redemptions
                    WHERE created_at < ?
                    ORDER BY created_at ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                """, Timestamp.from(cutoff), safeBatch);
    }

    private ShareLinkItemDto fetchShareItemForOwner(UUID ownerUserId, UUID shareLinkId, Instant now) {
        List<ShareLinkItemDto> items = jdbcTemplate.query("""
                SELECT
                    sl.share_link_id,
                    f.file_id,
                    f.display_name,
                    fv.content_type,
                    fv.size_bytes,
                    fv.version_id,
                    fv.version_number,
                    fv.version_state,
                    f.file_state,
                    sl.access_mode,
                    (sl.password_hash IS NOT NULL) AS password_protected,
                    sl.max_downloads,
                    sl.downloads_consumed,
                    sl.view_count,
                    sl.policy_revision,
                    sl.created_at,
                    sl.expires_at,
                    sl.revoked_at,
                    sl.last_accessed_at,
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
                WHERE sl.share_link_id = ? AND sl.owner_user_id = ?
                """,
                (rs, rowNum) -> mapShareLinkItem(rs, now),
                shareLinkId, ownerUserId);
        if (items.isEmpty()) {
            throw shareNotFound();
        }
        return items.get(0);
    }

    private static ShareLinkItemDto mapShareLinkItem(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
        Timestamp revokedTs = rs.getTimestamp("revoked_at");
        Instant revokedAt = revokedTs != null ? revokedTs.toInstant() : null;
        Timestamp lastAccessedTs = rs.getTimestamp("last_accessed_at");
        Instant lastAccessedAt = lastAccessedTs != null ? lastAccessedTs.toInstant() : null;
        String versionState = rs.getString("version_state");
        String fileState = rs.getString("file_state");
        Integer maxDownloads = rs.getObject("max_downloads", Integer.class);
        int consumed = rs.getInt("downloads_consumed");
        Integer remaining = maxDownloads != null ? Math.max(0, maxDownloads - consumed) : null;

        String status;
        if (revokedAt != null || !"ACTIVE".equals(fileState)
                || (!"ACTIVE".equals(versionState) && !"SUPERSEDED".equals(versionState))) {
            status = "REVOKED";
        } else if (!now.isBefore(expiresAt)) {
            status = "EXPIRED";
        } else if (maxDownloads != null && consumed >= maxDownloads) {
            status = "EXHAUSTED";
        } else {
            status = "ACTIVE";
        }

        return new ShareLinkItemDto(
                rs.getObject("share_link_id", UUID.class),
                rs.getObject("file_id", UUID.class),
                rs.getString("display_name"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getObject("version_id", UUID.class),
                rs.getInt("version_number"),
                versionState,
                status,
                rs.getString("access_mode"),
                rs.getBoolean("password_protected"),
                maxDownloads,
                consumed,
                remaining,
                rs.getLong("view_count"),
                rs.getTimestamp("created_at").toInstant(),
                expiresAt,
                revokedAt,
                lastAccessedAt,
                rs.getLong("completed_downloads"),
                rs.getLong("policy_revision"));
    }

    private static String normalizeAccessMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "PREVIEW_AND_DOWNLOAD";
        }
        String mode = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ACCESS_MODES.contains(mode)) {
            throw invalidParam("Unsupported accessMode. Choose PREVIEW_AND_DOWNLOAD, PREVIEW_ONLY, or DOWNLOAD_ONLY.");
        }
        return mode;
    }

    private static Integer validateMaxDownloads(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < 1 || raw > MAX_DOWNLOAD_LIMIT) {
            throw invalidParam("maxDownloads must be between 1 and " + MAX_DOWNLOAD_LIMIT + ", or omitted for unlimited.");
        }
        return raw;
    }

    private static void validatePasswordPair(String password, String confirmPassword) {
        if (password.length() < MIN_PASSWORD_LENGTH || password.length() > MAX_PASSWORD_LENGTH) {
            throw invalidParam("Share password must be between " + MIN_PASSWORD_LENGTH
                    + " and " + MAX_PASSWORD_LENGTH + " characters.");
        }
        if (confirmPassword != null && !password.equals(confirmPassword)) {
            throw invalidParam("Password and confirmation do not match.");
        }
    }

    private static Instant resolveExpiryInstant(Instant now, String expiresIn, Instant customExpiresAt) {
        if (customExpiresAt != null) {
            Instant truncated = customExpiresAt.truncatedTo(ChronoUnit.MICROS);
            if (!truncated.isAfter(now)) {
                throw invalidParam("Custom expiration must be in the future.");
            }
            Instant maxAllowed = now.plus(MAX_EXPIRY);
            if (truncated.isAfter(maxAllowed)) {
                throw invalidParam("Expiration cannot exceed 30 days from now.");
            }
            return truncated;
        }
        Duration ttl = parseExpiry(expiresIn);
        return now.plus(ttl);
    }

    public static Instant parseOptionalInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw invalidParam("Invalid expiresAt timestamp. Use ISO-8601 UTC format (e.g. 2026-12-31T23:59:00Z).");
        }
    }

    private static Duration parseExpiry(String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalidParam("Expiration duration is required (1h, 6h, 24h, 3d, 7d, 30d, or custom expiresAt).");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "1h" -> Duration.ofHours(1);
            case "6h" -> Duration.ofHours(6);
            case "24h" -> Duration.ofHours(24);
            case "3d" -> Duration.ofDays(3);
            case "7d" -> Duration.ofDays(7);
            case "30d" -> Duration.ofDays(30);
            default -> throw invalidParam("Unsupported expiration duration. Choose 1h, 6h, 24h, 3d, 7d, or 30d.");
        };
    }

    private static String sanitizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 128) {
            throw invalidParam("Idempotency-Key must not exceed 128 characters.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) {
                throw invalidParam("Idempotency-Key contains invalid characters.");
            }
        }
        return trimmed;
    }

    private String generateRawToken() {
        byte[] rawBytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(rawBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes);
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JDK 21", ex);
        }
    }

    Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException shareNotFound() {
        return new ApiException(
                HttpStatus.NOT_FOUND, "share-not-found", "Share Link Not Found",
                "The requested sharing link was not found.", "SHARE_NOT_FOUND");
    }

    static ApiException shareUnavailable() {
        return new ApiException(
                HttpStatus.GONE,
                "share-unavailable",
                "Sharing Link Unavailable",
                "This sharing link is invalid, expired, or has been revoked.",
                "SHARE_UNAVAILABLE");
    }

    static ApiException shareDownloadExhausted() {
        return new ApiException(
                HttpStatus.GONE,
                "share-download-limit-reached",
                "Download Limit Reached",
                "This sharing link has reached its maximum number of downloads.",
                "SHARE_DOWNLOAD_LIMIT_REACHED");
    }

    static ApiException shareIdempotencyExpired() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "share-idempotency-expired",
                "Download Retry Expired",
                "This download retry window has expired. Request a new download if remaining limits allow.",
                "SHARE_IDEMPOTENCY_EXPIRED");
    }

    static ApiException sharePasswordRequired() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "share-password-required",
                "Password Required",
                "Enter the password to access this shared file.",
                "SHARE_PASSWORD_REQUIRED");
    }

    static ApiException sharePasswordInvalid() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "share-password-invalid",
                "Incorrect Password",
                "The password you entered is incorrect.",
                "SHARE_PASSWORD_INVALID");
    }

    static ApiException shareDownloadForbidden() {
        return new ApiException(
                HttpStatus.FORBIDDEN,
                "share-download-forbidden",
                "Downloads Disabled",
                "This sharing link is view-only and does not allow downloads.",
                "SHARE_DOWNLOAD_FORBIDDEN");
    }

    static ApiException sharePreviewForbidden() {
        return new ApiException(
                HttpStatus.FORBIDDEN,
                "share-preview-forbidden",
                "Preview Disabled",
                "This sharing link is download-only and does not allow online previews.",
                "SHARE_PREVIEW_FORBIDDEN");
    }

    private static ApiException invalidParam(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
