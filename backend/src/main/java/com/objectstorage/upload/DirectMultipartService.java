package com.objectstorage.upload;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.UploadAvailabilityGuard;
import com.objectstorage.storage.MultipartStoragePort;
import com.objectstorage.storage.MultipartStoragePort.MultipartPartInfo;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.storage.StorageUrlSigner;
import com.objectstorage.storage.s3.S3UrlSignerAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Direct browser-to-object-storage multipart part signing & authoritative confirmation service.
 *
 * Security & consistency invariants:
 * - Zero DB transactions or JDBC connections held during object storage ListParts calls.
 * - Never exposes {@code objectKey}, {@code providerUploadId}, or permanent storage credentials.
 * - Signed URLs are redacted from {@code toString()} and never stored in DB, logs, or activity rows.
 * - Part confirmation NEVER trusts browser-reported ETag or size alone — reconciles against
 *   authoritative provider {@code ListParts} inventory before marking {@code VERIFIED}.
 * - Direct uploads do NOT increment app-server {@code network_bytes_transferred} (truthful metrics).
 */
@Service
public class DirectMultipartService {

    static final int MAX_PART_PRESIGN_PER_MIN = 240;
    static final int MAX_BATCH_PARTS = 32;
    private static final Duration PRESIGN_RATE_WINDOW = Duration.ofMinutes(1);

    private final JdbcTemplate jdbcTemplate;
    private final AuthService authService;
    private final ActivityService activityService;
    private final RateLimiter rateLimiter;
    private final MultipartUploadProperties multipartProps;
    private final ObjectProvider<StorageProperties> storagePropsProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;
    private final ObjectProvider<MultipartStoragePort> multipartStorageProvider;
    private final ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider;
    private final TransactionTemplate tx;
    private final Clock clock;

    DirectMultipartService(JdbcTemplate jdbcTemplate,
                           AuthService authService,
                           ActivityService activityService,
                           RateLimiter rateLimiter,
                           MultipartUploadProperties multipartProps,
                           ObjectProvider<StorageProperties> storagePropsProvider,
                           ObjectProvider<StorageUrlSigner> urlSignerProvider,
                           ObjectProvider<MultipartStoragePort> multipartStorageProvider,
                           ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider,
                           PlatformTransactionManager transactionManager,
                           Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.authService = Objects.requireNonNull(authService);
        this.activityService = Objects.requireNonNull(activityService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.multipartProps = Objects.requireNonNull(multipartProps);
        this.storagePropsProvider = Objects.requireNonNull(storagePropsProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
        this.multipartStorageProvider = Objects.requireNonNull(multipartStorageProvider);
        this.uploadAvailabilityGuardProvider = uploadAvailabilityGuardProvider;
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    public record TransferConfigDto(
            boolean directUploadsEnabled,
            boolean directDownloadsEnabled,
            boolean directOnlyTransfers,
            int defaultPartSizeBytes,
            long maxPartUrlTtlSeconds,
            long maxDownloadUrlTtlSeconds,
            boolean uploadsAvailable,
            String uploadUnavailableCode,
            String uploadUnavailableReason
    ) {
        public TransferConfigDto(boolean directUploadsEnabled,
                                 boolean directDownloadsEnabled,
                                 boolean directOnlyTransfers,
                                 int defaultPartSizeBytes,
                                 long maxPartUrlTtlSeconds,
                                 long maxDownloadUrlTtlSeconds) {
            this(directUploadsEnabled, directDownloadsEnabled, directOnlyTransfers,
                    defaultPartSizeBytes, maxPartUrlTtlSeconds, maxDownloadUrlTtlSeconds,
                    true, null, null);
        }
    }

    public record PresignedPartDto(
            UUID uploadId,
            int partNumber,
            String uploadUrl,
            String method,
            Map<String, String> requiredHeaders,
            Instant expiresAt,
            long expectedPartSizeBytes
    ) {
        @Override
        public String toString() {
            return "PresignedPartDto{uploadId=" + uploadId + ", partNumber=" + partNumber
                    + ", expiresAt=" + expiresAt + ", uploadUrl=[REDACTED]}";
        }
    }

    public record ConfirmPartResult(
            boolean idempotentReplay,
            UUID uploadId,
            int partNumber,
            long sizeBytes,
            String verificationState,
            long verifiedBytes,
            int completedParts,
            int totalParts
    ) {
    }

    public record PresignBatchItem(
            int partNumber,
            Long expectedPartSizeBytes,
            String partSha256
    ) {
    }

    public record BatchPresignResult(
            UUID uploadId,
            List<PresignedPartDto> parts
    ) {
    }

    public record ConfirmBatchItem(
            int partNumber,
            String etag,
            String partSha256
    ) {
    }

    public record BatchConfirmResult(
            UUID uploadId,
            int confirmedCount,
            long verifiedBytes,
            int completedParts,
            int totalParts
    ) {
    }

    public TransferConfigDto getTransferConfig() {
        StorageProperties props = storagePropsProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        boolean available = props != null && signer != null;
        UploadAvailabilityGuard guard = uploadAvailabilityGuardProvider != null
                ? uploadAvailabilityGuardProvider.getIfAvailable()
                : null;
        boolean restricted = guard != null && guard.isRestrictedMode();
        String unavailableCode = restricted ? "SCANNER_UNAVAILABLE" : null;
        String unavailableReason = restricted
                ? "Malware scanning is unavailable in this deployment, so new cloud uploads are paused. "
                        + "Nothing was uploaded or quarantined. Existing verified files, previews, downloads, "
                        + "sharing, and the local /demo workspace remain available."
                : null;
        return new TransferConfigDto(
                available && props.directUploadsEnabled(),
                available && props.directDownloadsEnabled(),
                available && props.directOnlyTransfers(),
                multipartProps.defaultPartSizeBytes(),
                S3UrlSignerAdapter.MAX_UPLOAD_PART_TTL.toSeconds(),
                S3UrlSignerAdapter.MAX_DOWNLOAD_TTL.toSeconds(),
                !restricted,
                unavailableCode,
                unavailableReason);
    }

    public PresignedPartDto presignPart(UUID ownerUserId,
                                        UUID uploadId,
                                        int partNumber,
                                        Long expectedPartSizeBytes,
                                        String rawPartSha256Hex) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");

        StorageProperties props = storagePropsProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props == null || !props.directUploadsEnabled() || signer == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "direct-upload-disabled", "Direct Uploads Unavailable",
                    "Direct pre-signed uploads are disabled. Use the proxied part upload endpoint.",
                    "DIRECT_TRANSFER_DISABLED");
        }

        // Enforce 240/min/user part-signing rate limit.
        var limit = rateLimiter.tryConsumeTokenBucket("mp:presign:user:" + ownerUserId, MAX_PART_PRESIGN_PER_MIN, PRESIGN_RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }

        String partShaHex = validateRequiredPartSha256(rawPartSha256Hex);

        record SignContext(
                String objectKey,
                String providerUploadId,
                long expectedSizeBytes,
                UUID fileId,
                UUID versionId,
                String filename,
                Duration ttl
        ) {
        }

        SignContext ctx = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            // Fetch session + existing part in one single round trip (saves ~1 RTT per part on cloud links).
            List<Map<String, Object>> joined = jdbcTemplate.queryForList("""
                    SELECT s.object_key, s.provider_upload_id, s.expected_size_bytes, s.part_size_bytes,
                           s.total_parts, s.declared_filename, s.target_file_id,
                           s.target_version_id, s.session_state, s.expires_at,
                           p.verification_state AS part_verification_state, p.sha256_hex AS part_sha256_hex
                    FROM upload_sessions s
                    LEFT JOIN upload_parts p
                      ON p.upload_id = s.upload_id AND p.part_number = ?
                    WHERE s.upload_id = ? AND s.owner_user_id = ? AND s.upload_mode = 'MULTIPART'
                    """, partNumber, uploadId, ownerUserId);
            if (joined.isEmpty()) {
                throw uploadNotFound();
            }
            Map<String, Object> r = joined.get(0);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Cannot sign parts when session state is " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            Instant now = nowMicros();
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!now.isBefore(expiresAt)) {
                throw sessionExpired();
            }
            int totalParts = ((Number) r.get("total_parts")).intValue();
            if (partNumber < 1 || partNumber > totalParts) {
                throw invalidPartNumber(totalParts);
            }
            long expectedFileSize = ((Number) r.get("expected_size_bytes")).longValue();
            int partSize = ((Number) r.get("part_size_bytes")).intValue();
            long expectedLen = MultipartUploadService.expectedPartSize(expectedFileSize, partSize, totalParts, partNumber);
            if (expectedPartSizeBytes != null && expectedPartSizeBytes != expectedLen) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch", "Part Size Mismatch",
                        "Expected part " + partNumber + " size is " + expectedLen + " bytes.", "SIZE_MISMATCH");
            }

            // Prevent overwriting an already VERIFIED part with conflicting content.
            String existingState = (String) r.get("part_verification_state");
            String existingSha = (String) r.get("part_sha256_hex");
            if ("VERIFIED".equals(existingState) && existingSha != null && !existingSha.equals(partShaHex)) {
                throw partConflict(partNumber);
            }

            Duration remaining = Duration.between(now, expiresAt);
            Duration ttl = remaining.compareTo(S3UrlSignerAdapter.MAX_UPLOAD_PART_TTL) < 0
                    ? remaining
                    : S3UrlSignerAdapter.MAX_UPLOAD_PART_TTL;
            if (ttl.compareTo(Duration.ofSeconds(1)) < 0) {
                throw sessionExpired();
            }

            String providerUploadId = (String) r.get("provider_upload_id");
            if (providerUploadId == null || providerUploadId.isBlank()) {
                throw uploadNotFound();
            }
            return new SignContext(
                    (String) r.get("object_key"),
                    providerUploadId,
                    expectedLen,
                    (UUID) r.get("target_file_id"),
                    (UUID) r.get("target_version_id"),
                    (String) r.get("declared_filename"),
                    ttl);
        });

        if (ctx == null) {
            throw uploadNotFound();
        }

        String expectedBase64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(partShaHex));
        StorageUrlSigner.PresignedRequest signed = signer.presignUploadPart(
                ctx.objectKey(),
                ctx.providerUploadId(),
                partNumber,
                ctx.expectedSizeBytes(),
                expectedBase64,
                ctx.ttl());

        // Record issuance ONLY — never persist raw signed URLs or count issuance as completion!
        activityService.recordEventBestEffort(
                ownerUserId, ctx.fileId(), ctx.versionId(), uploadId, ctx.filename(),
                ActivityEventType.DIRECT_PART_URL_ISSUED, null, null, null);

        return new PresignedPartDto(
                uploadId,
                partNumber,
                signed.url().toString(),
                signed.method(),
                signed.requiredHeaders(),
                signed.expiresAt(),
                ctx.expectedSizeBytes());
    }

    /**
     * Authoritatively confirms a directly uploaded part by querying provider {@code ListParts}
     * (never trusts client-reported ETag, size, or completion alone).
     */
    public ConfirmPartResult confirmPart(UUID ownerUserId,
                                         UUID uploadId,
                                         int partNumber,
                                         String reportedSha256Hex,
                                         String reportedEtag) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        MultipartStoragePort mpStorage = multipartStorageProvider.getIfAvailable();
        if (mpStorage == null) {
            throw storageUnavailable();
        }
        String normalizedReportedSha = parseOptionalSha256(reportedSha256Hex);

        record ConfirmCtx(
                String objectKey,
                String providerUploadId,
                long expectedPartSize,
                int totalParts,
                long fencingToken,
                UUID fileId,
                UUID versionId,
                String filename
        ) {
        }

        ConfirmCtx ctx = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            Map<String, Object> r = loadOwnedMultipartSession(ownerUserId, uploadId);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Cannot confirm parts when session state is " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!nowMicros().isBefore(expiresAt)) {
                throw sessionExpired();
            }
            int totalParts = ((Number) r.get("total_parts")).intValue();
            if (partNumber < 1 || partNumber > totalParts) {
                throw invalidPartNumber(totalParts);
            }
            long expectedFileSize = ((Number) r.get("expected_size_bytes")).longValue();
            int partSize = ((Number) r.get("part_size_bytes")).intValue();
            long expectedLen = MultipartUploadService.expectedPartSize(expectedFileSize, partSize, totalParts, partNumber);
            String providerUploadId = (String) r.get("provider_upload_id");
            if (providerUploadId == null || providerUploadId.isBlank()) {
                throw uploadNotFound();
            }
            return new ConfirmCtx(
                    (String) r.get("object_key"),
                    providerUploadId,
                    expectedLen,
                    totalParts,
                    ((Number) r.get("fencing_token")).longValue(),
                    (UUID) r.get("target_file_id"),
                    (UUID) r.get("target_version_id"),
                    (String) r.get("declared_filename"));
        });

        if (ctx == null) {
            throw uploadNotFound();
        }

        // Query authoritative provider inventory strictly OUTSIDE any DB transaction!
        StorageResult<List<MultipartPartInfo>> listRes =
                mpStorage.listParts(ctx.objectKey(), ctx.providerUploadId());
        if (!listRes.isSuccess()) {
            if (listRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                throw sessionExpired();
            }
            throw storageUnavailable();
        }

        MultipartPartInfo actual = listRes.value().stream()
                .filter(p -> p.partNumber() == partNumber)
                .findFirst()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "part-not-found-in-storage", "Part Not Found",
                        "Part " + partNumber + " was not found in object storage yet.", "INCOMPLETE_MANIFEST"));

        if (actual.sizeBytes() != ctx.expectedPartSize()) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch", "Part Size Mismatch",
                    "Stored part size (" + actual.sizeBytes() + ") does not match expected size ("
                            + ctx.expectedPartSize() + ").", "SIZE_MISMATCH");
        }
        if (actual.eTag() == null || actual.eTag().isBlank()) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "missing-provider-etag", "Invalid Part Receipt",
                    "Storage provider did not supply a valid ETag for part " + partNumber + ".", "INCOMPLETE_MANIFEST");
        }
        if (reportedEtag != null && !reportedEtag.isBlank()
                && !normalizeEtag(reportedEtag).equals(normalizeEtag(actual.eTag()))) {
            throw partConflict(partNumber);
        }

        record ConfirmTxOut(boolean idempotent, long verifiedBytes, int completedParts) {}

        ConfirmTxOut out = tx.execute(status -> {
            List<Object[]> sessionCheck = jdbcTemplate.query("""
                    SELECT session_state, fencing_token FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ?
                    """, (rs, i) -> new Object[]{rs.getString(1), rs.getLong(2)}, uploadId, ownerUserId);
            if (sessionCheck.isEmpty() || !"UPLOADING".equals(sessionCheck.get(0)[0])
                    || ((Number) sessionCheck.get(0)[1]).longValue() != ctx.fencingToken()) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Upload session changed state before part confirmation finished.", "UPLOAD_STATE_CONFLICT");
            }

            List<Object[]> existing = jdbcTemplate.query("""
                    SELECT verification_state, etag, sha256_hex FROM upload_parts
                    WHERE upload_id = ? AND part_number = ?
                    """, (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)},
                    uploadId, partNumber);

            boolean replay = false;
            if (!existing.isEmpty() && "VERIFIED".equals(existing.get(0)[0])) {
                String oldEtag = (String) existing.get(0)[1];
                String oldSha = (String) existing.get(0)[2];
                if (oldEtag != null && !normalizeEtag(oldEtag).equals(normalizeEtag(actual.eTag()))) {
                    throw partConflict(partNumber);
                }
                if (oldSha != null && normalizedReportedSha != null && !oldSha.equals(normalizedReportedSha)) {
                    throw partConflict(partNumber);
                }
                replay = true;
            } else {
                Instant now = nowMicros();
                Timestamp ts = Timestamp.from(now);
                jdbcTemplate.update("""
                        INSERT INTO upload_parts (upload_id, part_number, size_bytes, etag, sha256_hex, verification_state, updated_at)
                        VALUES (?, ?, ?, ?, ?, 'VERIFIED', ?)
                        ON CONFLICT (upload_id, part_number) DO UPDATE SET
                            size_bytes = EXCLUDED.size_bytes,
                            etag = EXCLUDED.etag,
                            sha256_hex = COALESCE(EXCLUDED.sha256_hex, upload_parts.sha256_hex),
                            verification_state = 'VERIFIED',
                            updated_at = EXCLUDED.updated_at
                        """, uploadId, partNumber, actual.sizeBytes(), actual.eTag(), normalizedReportedSha, ts);

                // Genuine provider-verified activity advances last_activity_at.
                jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET last_activity_at = GREATEST(last_activity_at, ?),
                            updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND session_state = 'UPLOADING' AND fencing_token = ?
                        """, ts, ts, uploadId, ctx.fencingToken());

                activityService.recordMultipartEvent(
                        ownerUserId, ctx.fileId(), ctx.versionId(), uploadId, ctx.filename(),
                        ActivityEventType.DIRECT_PART_CONFIRMED, actual.sizeBytes(), null, null);
            }

            // Compute stats inside the same connection/transaction (eliminates extra standalone round trip).
            Map<String, Object> stats = jdbcTemplate.queryForMap("""
                    SELECT COALESCE(SUM(size_bytes), 0) AS vb, COUNT(*) AS cp
                    FROM upload_parts
                    WHERE upload_id = ? AND verification_state = 'VERIFIED'
                    """, uploadId);
            return new ConfirmTxOut(
                    replay,
                    ((Number) stats.get("vb")).longValue(),
                    ((Number) stats.get("cp")).intValue());
        });

        if (out == null) {
            throw uploadNotFound();
        }
        return new ConfirmPartResult(
                out.idempotent(),
                uploadId,
                partNumber,
                actual.sizeBytes(),
                "VERIFIED",
                out.verifiedBytes(),
                out.completedParts(),
                ctx.totalParts());
    }

    /**
     * Batch-presigns up to {@value #MAX_BATCH_PARTS} multipart parts in ONE DB round trip and
     * zero remote storage calls (AWS SDK v2 {@code S3Presigner} signs locally via HMAC-SHA256).
     * Never logs or persists signed URLs.
     */
    public BatchPresignResult presignPartsBatch(UUID ownerUserId,
                                                UUID uploadId,
                                                List<PresignBatchItem> rawItems) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        if (rawItems == null || rawItems.isEmpty() || rawItems.size() > MAX_BATCH_PARTS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-batch", "Invalid Batch Size",
                    "parts must contain between 1 and " + MAX_BATCH_PARTS + " entries.", "INVALID_REQUEST");
        }

        StorageProperties props = storagePropsProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props == null || !props.directUploadsEnabled() || signer == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "direct-upload-disabled", "Direct Uploads Unavailable",
                    "Direct pre-signed uploads are disabled. Use the proxied part upload endpoint.",
                    "DIRECT_TRANSFER_DISABLED");
        }

        var limit = rateLimiter.tryConsumeTokenBucket("mp:presign:user:" + ownerUserId, MAX_PART_PRESIGN_PER_MIN, PRESIGN_RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }

        Map<Integer, String> shaByPart = new java.util.LinkedHashMap<>();
        Map<Integer, Long> declaredSizeByPart = new java.util.HashMap<>();
        for (PresignBatchItem item : rawItems) {
            if (item == null || item.partNumber() < 1) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-number", "Invalid Part Number",
                        "Each partNumber must be a positive integer.", "INVALID_PART_NUMBER");
            }
            String sha = validateRequiredPartSha256(item.partSha256());
            String prev = shaByPart.putIfAbsent(item.partNumber(), sha);
            if (prev != null && !prev.equals(sha)) {
                throw partConflict(item.partNumber());
            }
            declaredSizeByPart.put(item.partNumber(), item.expectedPartSizeBytes());
        }

        record SignBatchCtx(
                String objectKey,
                String providerUploadId,
                long expectedFileSize,
                int partSize,
                int totalParts,
                UUID fileId,
                UUID versionId,
                String filename,
                Duration ttl
        ) {
        }

        SignBatchCtx ctx = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            Map<String, Object> r = loadOwnedMultipartSession(ownerUserId, uploadId);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Cannot sign parts when session state is " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            Instant now = nowMicros();
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!now.isBefore(expiresAt)) {
                throw sessionExpired();
            }
            int totalParts = ((Number) r.get("total_parts")).intValue();
            long expectedFileSize = ((Number) r.get("expected_size_bytes")).longValue();
            int partSize = ((Number) r.get("part_size_bytes")).intValue();
            for (Map.Entry<Integer, String> e : shaByPart.entrySet()) {
                int pn = e.getKey();
                if (pn < 1 || pn > totalParts) {
                    throw invalidPartNumber(totalParts);
                }
                long expectedLen = MultipartUploadService.expectedPartSize(expectedFileSize, partSize, totalParts, pn);
                Long declared = declaredSizeByPart.get(pn);
                if (declared != null && declared != expectedLen) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch", "Part Size Mismatch",
                            "Expected part " + pn + " size is " + expectedLen + " bytes.", "SIZE_MISMATCH");
                }
            }

            // Single query checking existing VERIFIED parts for the entire batch!
            String placeholders = String.join(",", java.util.Collections.nCopies(shaByPart.size(), "?"));
            Object[] qArgs = new Object[shaByPart.size() + 1];
            qArgs[0] = uploadId;
            int qi = 1;
            for (int pn : shaByPart.keySet()) qArgs[qi++] = pn;
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                    "SELECT part_number, verification_state, sha256_hex FROM upload_parts WHERE upload_id = ? AND part_number IN (" + placeholders + ")",
                    qArgs);
            for (Map<String, Object> er : existingRows) {
                if ("VERIFIED".equals(er.get("verification_state"))) {
                    int pn = ((Number) er.get("part_number")).intValue();
                    String oldSha = (String) er.get("sha256_hex");
                    String reqSha = shaByPart.get(pn);
                    if (oldSha != null && !oldSha.equals(reqSha)) {
                        throw partConflict(pn);
                    }
                }
            }

            Duration remaining = Duration.between(now, expiresAt);
            Duration ttl = remaining.compareTo(S3UrlSignerAdapter.MAX_UPLOAD_PART_TTL) < 0
                    ? remaining
                    : S3UrlSignerAdapter.MAX_UPLOAD_PART_TTL;
            if (ttl.compareTo(Duration.ofSeconds(1)) < 0) {
                throw sessionExpired();
            }
            String providerUploadId = (String) r.get("provider_upload_id");
            if (providerUploadId == null || providerUploadId.isBlank()) {
                throw uploadNotFound();
            }
            return new SignBatchCtx(
                    (String) r.get("object_key"),
                    providerUploadId,
                    expectedFileSize,
                    partSize,
                    totalParts,
                    (UUID) r.get("target_file_id"),
                    (UUID) r.get("target_version_id"),
                    (String) r.get("declared_filename"),
                    ttl);
        });

        if (ctx == null) {
            throw uploadNotFound();
        }

        List<PresignedPartDto> signedParts = new java.util.ArrayList<>(shaByPart.size());
        for (Map.Entry<Integer, String> e : shaByPart.entrySet()) {
            int pn = e.getKey();
            long expectedLen = MultipartUploadService.expectedPartSize(ctx.expectedFileSize(), ctx.partSize(), ctx.totalParts(), pn);
            String expectedBase64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(e.getValue()));
            StorageUrlSigner.PresignedRequest signed = signer.presignUploadPart(
                    ctx.objectKey(),
                    ctx.providerUploadId(),
                    pn,
                    expectedLen,
                    expectedBase64,
                    ctx.ttl());
            signedParts.add(new PresignedPartDto(
                    uploadId,
                    pn,
                    signed.url().toString(),
                    signed.method(),
                    signed.requiredHeaders(),
                    signed.expiresAt(),
                    expectedLen));
        }

        activityService.recordEventBestEffort(
                ownerUserId, ctx.fileId(), ctx.versionId(), uploadId, ctx.filename(),
                ActivityEventType.DIRECT_PART_URL_ISSUED, null, null, null);

        return new BatchPresignResult(uploadId, signedParts);
    }

    /**
     * Authoritatively confirms up to {@value #MAX_BATCH_PARTS} directly uploaded parts using ONE
     * single provider {@code ListParts} call (outside any DB transaction) and ONE batch upsert
     * transaction — eliminating N-1 redundant B2 round trips and DB queries on large uploads.
     */
    public BatchConfirmResult confirmPartsBatch(UUID ownerUserId,
                                                UUID uploadId,
                                                List<ConfirmBatchItem> rawItems) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        if (rawItems == null || rawItems.isEmpty() || rawItems.size() > MAX_BATCH_PARTS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-batch", "Invalid Batch Size",
                    "parts must contain between 1 and " + MAX_BATCH_PARTS + " entries.", "INVALID_REQUEST");
        }
        MultipartStoragePort mpStorage = multipartStorageProvider.getIfAvailable();
        if (mpStorage == null) {
            throw storageUnavailable();
        }

        record NormalizedItem(int partNumber, String reportedEtag, String reportedSha) {}
        Map<Integer, NormalizedItem> itemsByPart = new java.util.LinkedHashMap<>();
        for (ConfirmBatchItem item : rawItems) {
            if (item == null || item.partNumber() < 1) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-number", "Invalid Part Number",
                        "Each partNumber must be a positive integer.", "INVALID_PART_NUMBER");
            }
            itemsByPart.put(item.partNumber(),
                    new NormalizedItem(item.partNumber(), item.etag(), parseOptionalSha256(item.partSha256())));
        }

        record BatchCtx(
                String objectKey,
                String providerUploadId,
                long expectedFileSize,
                int partSize,
                int totalParts,
                long fencingToken,
                UUID fileId,
                UUID versionId,
                String filename
        ) {
        }

        BatchCtx ctx = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            Map<String, Object> r = loadOwnedMultipartSession(ownerUserId, uploadId);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Cannot confirm parts when session state is " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!nowMicros().isBefore(expiresAt)) {
                throw sessionExpired();
            }
            int totalParts = ((Number) r.get("total_parts")).intValue();
            for (int pn : itemsByPart.keySet()) {
                if (pn < 1 || pn > totalParts) {
                    throw invalidPartNumber(totalParts);
                }
            }
            String providerUploadId = (String) r.get("provider_upload_id");
            if (providerUploadId == null || providerUploadId.isBlank()) {
                throw uploadNotFound();
            }
            return new BatchCtx(
                    (String) r.get("object_key"),
                    providerUploadId,
                    ((Number) r.get("expected_size_bytes")).longValue(),
                    ((Number) r.get("part_size_bytes")).intValue(),
                    totalParts,
                    ((Number) r.get("fencing_token")).longValue(),
                    (UUID) r.get("target_file_id"),
                    (UUID) r.get("target_version_id"),
                    (String) r.get("declared_filename"));
        });

        if (ctx == null) {
            throw uploadNotFound();
        }

        // ONE authoritative provider ListParts call for the entire batch (outside DB tx)!
        StorageResult<List<MultipartPartInfo>> listRes =
                mpStorage.listParts(ctx.objectKey(), ctx.providerUploadId());
        if (!listRes.isSuccess()) {
            if (listRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                throw sessionExpired();
            }
            throw storageUnavailable();
        }

        Map<Integer, MultipartPartInfo> providerParts = new java.util.HashMap<>();
        for (MultipartPartInfo info : listRes.value()) {
            providerParts.put(info.partNumber(), info);
        }

        List<MultipartPartInfo> verifiedActual = new java.util.ArrayList<>(itemsByPart.size());
        for (NormalizedItem item : itemsByPart.values()) {
            int pn = item.partNumber();
            MultipartPartInfo actual = providerParts.get(pn);
            if (actual == null) {
                throw new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "part-not-found-in-storage", "Part Not Found",
                        "Part " + pn + " was not found in object storage yet.", "INCOMPLETE_MANIFEST");
            }
            long expectedLen = MultipartUploadService.expectedPartSize(ctx.expectedFileSize(), ctx.partSize(), ctx.totalParts(), pn);
            if (actual.sizeBytes() != expectedLen) {
                throw new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch", "Part Size Mismatch",
                        "Stored part size (" + actual.sizeBytes() + ") does not match expected size ("
                                + expectedLen + ").", "SIZE_MISMATCH");
            }
            if (actual.eTag() == null || actual.eTag().isBlank()) {
                throw new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "missing-provider-etag", "Invalid Part Receipt",
                        "Storage provider did not supply a valid ETag for part " + pn + ".", "INCOMPLETE_MANIFEST");
            }
            if (item.reportedEtag() != null && !item.reportedEtag().isBlank()
                    && !normalizeEtag(item.reportedEtag()).equals(normalizeEtag(actual.eTag()))) {
                throw partConflict(pn);
            }
            verifiedActual.add(actual);
        }

        record BatchTxOut(int confirmedCount, long verifiedBytes, int completedParts) {}

        BatchTxOut out = tx.execute(status -> {
            List<Object[]> sessionCheck = jdbcTemplate.query("""
                    SELECT session_state, fencing_token FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ?
                    """, (rs, i) -> new Object[]{rs.getString(1), rs.getLong(2)}, uploadId, ownerUserId);
            if (sessionCheck.isEmpty() || !"UPLOADING".equals(sessionCheck.get(0)[0])
                    || ((Number) sessionCheck.get(0)[1]).longValue() != ctx.fencingToken()) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Upload session changed state before part confirmation finished.", "UPLOAD_STATE_CONFLICT");
            }

            String placeholders = String.join(",", java.util.Collections.nCopies(itemsByPart.size(), "?"));
            Object[] qArgs = new Object[itemsByPart.size() + 1];
            qArgs[0] = uploadId;
            int qi = 1;
            for (int pn : itemsByPart.keySet()) qArgs[qi++] = pn;
            Map<Integer, Map<String, Object>> existingByPart = new java.util.HashMap<>();
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                    "SELECT part_number, verification_state, etag, sha256_hex FROM upload_parts WHERE upload_id = ? AND part_number IN (" + placeholders + ")",
                    qArgs);
            for (Map<String, Object> er : existingRows) {
                existingByPart.put(((Number) er.get("part_number")).intValue(), er);
            }

            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            List<Object[]> upsertArgs = new java.util.ArrayList<>();
            long newBytes = 0L;
            for (MultipartPartInfo actual : verifiedActual) {
                int pn = actual.partNumber();
                NormalizedItem item = itemsByPart.get(pn);
                Map<String, Object> existing = existingByPart.get(pn);
                if (existing != null && "VERIFIED".equals(existing.get("verification_state"))) {
                    String oldEtag = (String) existing.get("etag");
                    String oldSha = (String) existing.get("sha256_hex");
                    if (oldEtag != null && !normalizeEtag(oldEtag).equals(normalizeEtag(actual.eTag()))) {
                        throw partConflict(pn);
                    }
                    if (oldSha != null && item.reportedSha() != null && !oldSha.equals(item.reportedSha())) {
                        throw partConflict(pn);
                    }
                    continue;
                }
                upsertArgs.add(new Object[]{uploadId, pn, actual.sizeBytes(), actual.eTag(), item.reportedSha(), ts});
                newBytes += actual.sizeBytes();
            }

            if (!upsertArgs.isEmpty()) {
                jdbcTemplate.batchUpdate("""
                        INSERT INTO upload_parts (upload_id, part_number, size_bytes, etag, sha256_hex, verification_state, updated_at)
                        VALUES (?, ?, ?, ?, ?, 'VERIFIED', ?)
                        ON CONFLICT (upload_id, part_number) DO UPDATE SET
                            size_bytes = EXCLUDED.size_bytes,
                            etag = EXCLUDED.etag,
                            sha256_hex = COALESCE(EXCLUDED.sha256_hex, upload_parts.sha256_hex),
                            verification_state = 'VERIFIED',
                            updated_at = EXCLUDED.updated_at
                        """, upsertArgs);
                jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET last_activity_at = GREATEST(last_activity_at, ?),
                            updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND session_state = 'UPLOADING' AND fencing_token = ?
                        """, ts, ts, uploadId, ctx.fencingToken());
                activityService.recordMultipartEvent(
                        ownerUserId, ctx.fileId(), ctx.versionId(), uploadId, ctx.filename(),
                        ActivityEventType.DIRECT_PART_CONFIRMED, newBytes, null, null);
            }

            Map<String, Object> stats = jdbcTemplate.queryForMap("""
                    SELECT COALESCE(SUM(size_bytes), 0) AS vb, COUNT(*) AS cp
                    FROM upload_parts
                    WHERE upload_id = ? AND verification_state = 'VERIFIED'
                    """, uploadId);
            return new BatchTxOut(
                    verifiedActual.size(),
                    ((Number) stats.get("vb")).longValue(),
                    ((Number) stats.get("cp")).intValue());
        });

        if (out == null) {
            throw uploadNotFound();
        }
        return new BatchConfirmResult(
                uploadId,
                out.confirmedCount(),
                out.verifiedBytes(),
                out.completedParts(),
                ctx.totalParts());
    }

    private Map<String, Object> loadOwnedMultipartSession(UUID ownerUserId, UUID uploadId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT object_key, provider_upload_id, expected_size_bytes, part_size_bytes,
                       total_parts, fencing_token, declared_filename, target_file_id,
                       target_version_id, session_state, expires_at
                FROM upload_sessions
                WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                """, uploadId, ownerUserId);
        if (rows.isEmpty()) {
            throw uploadNotFound();
        }
        return rows.get(0);
    }

    private static String validateRequiredPartSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing-checksum", "Missing Part SHA-256",
                    "partSha256 (64-character hex digest) is required for direct part signing.", "VALIDATION_FAILED");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("^[0-9a-f]{64}$")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-checksum", "Invalid Part SHA-256",
                    "partSha256 must be a 64-character lowercase hexadecimal SHA-256 digest.", "VALIDATION_FAILED");
        }
        return normalized;
    }

    private static String parseOptionalSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("^[0-9a-f]{64}$")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-checksum", "Invalid Part SHA-256",
                    "partSha256 must be a 64-character hexadecimal SHA-256 digest.", "VALIDATION_FAILED");
        }
        return normalized;
    }

    private static String normalizeEtag(String etag) {
        if (etag == null) {
            return "";
        }
        String trimmed = etag.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException uploadNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "upload-not-found", "Upload Session Not Found",
                "The requested multipart upload session was not found.", "UPLOAD_NOT_FOUND");
    }

    private static ApiException sessionExpired() {
        return new ApiException(HttpStatus.GONE, "upload-session-expired", "Upload Session Expired",
                "This multipart upload session exceeded its 24-hour inactivity limit.", "UPLOAD_EXPIRED");
    }

    private static ApiException invalidPartNumber(int totalParts) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-number", "Invalid Part Number",
                "partNumber must be between 1 and " + totalParts + ".", "INVALID_PART_NUMBER");
    }

    private static ApiException partConflict(int partNumber) {
        return new ApiException(HttpStatus.CONFLICT, "part-conflict", "Conflicting Duplicate Part",
                "Part " + partNumber + " conflicts with a previously confirmed part.", "PART_CONFLICT");
    }

    private static ApiException accountDisabled() {
        return new ApiException(HttpStatus.FORBIDDEN, "account-disabled", "Account Disabled",
                "This account is not active.", "ACCOUNT_DISABLED");
    }

    private static ApiException storageUnavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again shortly.", "STORAGE_UNAVAILABLE");
    }
}
