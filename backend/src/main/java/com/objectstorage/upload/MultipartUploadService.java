package com.objectstorage.upload;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.ContentTypeValidator;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.identity.AuthService;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.MultipartStoragePort;
import com.objectstorage.storage.MultipartStoragePort.CompletedPartSpec;
import com.objectstorage.storage.MultipartStoragePort.MultipartCompleteReceipt;
import com.objectstorage.storage.MultipartStoragePort.MultipartInitReceipt;
import com.objectstorage.storage.MultipartStoragePort.MultipartPartInfo;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Application-proxied multipart & resumable upload orchestrator.
 *
 * Security & reliability invariants:
 * - Zero DB transactions or JDBC connections held across object storage I/O.
 * - Never exposes {@code objectKey} or {@code providerUploadId} through public DTOs or logs.
 * - Enforces shared 3-active-upload cap across SIMPLE + MULTIPART uploads atomically.
 * - Reserves full {@code expectedSizeBytes} upfront; converts or releases quota strictly once.
 * - Never blindly constructs CompleteMultipartUpload from provider ListParts — reconciles
 *   against the persisted application-owned manifest in {@code upload_parts}.
 */
@Service
@EnableConfigurationProperties(MultipartUploadProperties.class)
public class MultipartUploadService {

    private static final Logger log = LoggerFactory.getLogger(MultipartUploadService.class);
    private static final int SNIFF_PEEK_BYTES = 8 * 1024;
    private static final int MAX_PARTS_ALLOWED = 10_000;

    private final JdbcTemplate jdbcTemplate;
    private final AuthService authService;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final ActivityService activityService;
    private final ObjectProvider<MultipartStoragePort> multipartStorageProvider;
    private final ObjectProvider<ObjectStoragePort> objectStorageProvider;
    private final MultipartUploadProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private ObjectProvider<CollaborativeFinalizationGuard> collaborativeGuardProvider;

    @org.springframework.beans.factory.annotation.Autowired
    void setCollaborativeGuardProvider(ObjectProvider<CollaborativeFinalizationGuard> provider) {
        this.collaborativeGuardProvider = provider;
    }

    MultipartUploadService(JdbcTemplate jdbcTemplate,
                           AuthService authService,
                           QuotaService quotaService,
                           FileLifecycleService fileLifecycleService,
                           ActivityService activityService,
                           ObjectProvider<MultipartStoragePort> multipartStorageProvider,
                           ObjectProvider<ObjectStoragePort> objectStorageProvider,
                           MultipartUploadProperties properties,
                           PlatformTransactionManager transactionManager,
                           Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.authService = Objects.requireNonNull(authService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.activityService = Objects.requireNonNull(activityService);
        this.multipartStorageProvider = Objects.requireNonNull(multipartStorageProvider);
        this.objectStorageProvider = Objects.requireNonNull(objectStorageProvider);
        this.properties = Objects.requireNonNull(properties);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    // --- Public API DTOs (strictly omit objectKey & providerUploadId) ---

    public record InitiateCommand(
            UUID ownerUserId,
            String rawFilename,
            long expectedSizeBytes,
            String expectedSha256Hex,
            String declaredContentType,
            String duplicatePolicyRaw,
            UUID targetFileId,
            String ifMatchHeader,
            String idempotencyKey,
            Integer requestedPartSizeBytes,
            UUID destinationFolderId,
            UUID actorUserId,
            boolean collaborativeUpload
    ) {
        public InitiateCommand(
                UUID ownerUserId,
                String rawFilename,
                long expectedSizeBytes,
                String expectedSha256Hex,
                String declaredContentType,
                String duplicatePolicyRaw,
                UUID targetFileId,
                String ifMatchHeader,
                String idempotencyKey,
                Integer requestedPartSizeBytes,
                UUID destinationFolderId) {
            this(ownerUserId, rawFilename, expectedSizeBytes, expectedSha256Hex,
                    declaredContentType, duplicatePolicyRaw, targetFileId, ifMatchHeader,
                    idempotencyKey, requestedPartSizeBytes, destinationFolderId, null, false);
        }

        public InitiateCommand(
                UUID ownerUserId,
                String rawFilename,
                long expectedSizeBytes,
                String expectedSha256Hex,
                String declaredContentType,
                String duplicatePolicyRaw,
                UUID targetFileId,
                String ifMatchHeader,
                String idempotencyKey,
                Integer requestedPartSizeBytes) {
            this(ownerUserId, rawFilename, expectedSizeBytes, expectedSha256Hex,
                    declaredContentType, duplicatePolicyRaw, targetFileId, ifMatchHeader,
                    idempotencyKey, requestedPartSizeBytes, null, null, false);
        }
    }

    public record PartSummaryDto(
            int partNumber,
            long sizeBytes,
            String verificationState,
            Instant updatedAt
    ) {
    }

    public record MultipartSessionDto(
            UUID uploadId,
            String sessionState,
            String filename,
            long expectedSizeBytes,
            int partSizeBytes,
            int totalParts,
            long verifiedBytes,
            long networkBytesTransferred,
            String duplicatePolicy,
            UUID targetFileId,
            UUID targetVersionId,
            String expectedSha256,
            List<Integer> completedPartNumbers,
            List<Integer> missingPartNumbers,
            List<PartSummaryDto> parts,
            Instant lastActivityAt,
            Instant expiresAt,
            Instant createdAt,
            String errorCode,
            Integer resultVersionNumber
    ) {
    }

    public record InitiateResult(boolean replayed, MultipartSessionDto session) {
    }

    public record UploadPartCommand(
            UUID ownerUserId,
            UUID uploadId,
            int partNumber,
            String expectedPartSizeHeader,
            long contentLength,
            String expectedPartSha256Header,
            String declaredContentType,
            InputStream bodyStream
    ) {
    }

    public record PartUploadResult(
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

    public record CompleteResult(
            int httpStatus,
            MultipartSessionDto session
    ) {
    }

    public record ResumableSessionItemDto(
            UUID uploadId,
            String sessionState,
            String filename,
            long expectedSizeBytes,
            int partSizeBytes,
            int totalParts,
            long verifiedBytes,
            int completedParts,
            String expectedSha256,
            String duplicatePolicy,
            UUID targetFileId,
            Instant lastActivityAt,
            Instant expiresAt,
            String errorCode
    ) {
    }

    // --- 1. Initiate ---

    public InitiateResult initiate(InitiateCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        MultipartStoragePort mpStorage = requireMultipartStorage();

        String sanitizedFilename = FilenameSanitizer.validate(cmd.rawFilename());
        String idempotencyKey = validateIdempotencyKey(cmd.idempotencyKey());
        String expectedSha = validateRequiredSha256(cmd.expectedSha256Hex());
        if (cmd.expectedSizeBytes() <= 0L) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-file-size", "Invalid File Size",
                    "expectedSizeBytes must be a positive integer.", "INVALID_FILE_SIZE");
        }
        if (cmd.expectedSizeBytes() > MultipartUploadProperties.MULTIPART_MAX_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "payload-too-large", "File Too Large",
                    "Multipart upload exceeds the maximum size of 1 GiB.", "PAYLOAD_TOO_LARGE");
        }

        int partSize = resolvePartSize(cmd.requestedPartSizeBytes());
        int totalParts = computeTotalParts(cmd.expectedSizeBytes(), partSize);
        if (totalParts > MAX_PARTS_ALLOWED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "too-many-parts", "Too Many Parts",
                    "File size requires more than " + MAX_PARTS_ALLOWED + " parts.", "INVALID_REQUEST");
        }

        DuplicatePolicy policy = parsePolicy(cmd.duplicatePolicyRaw());
        // Fail fast on disallowed extensions or glaring declared MIME mismatches BEFORE reserving quota.
        String normalizedContentType = ContentTypeValidator.validateDeclaration(
                sanitizedFilename, cmd.declaredContentType());
        String fingerprint = RequestFingerprint.compute(
                UploadMode.MULTIPART,
                cmd.targetFileId(),
                sanitizedFilename,
                cmd.expectedSizeBytes(),
                policy,
                expectedSha);

        record PreparedInit(
                boolean replayed,
                UUID uploadId,
                UUID fileId,
                UUID versionId,
                String objectKey,
                long fencingToken,
                boolean isReplacement,
                String displayName
        ) {
        }

        PreparedInit prepared = tx.execute(status -> {
            if (!authService.isUserActive(cmd.ownerUserId())) {
                throw accountDisabled();
            }
            if (cmd.collaborativeUpload() && (cmd.actorUserId() == null || !authService.isUserActive(cmd.actorUserId()))) {
                throw accountDisabled();
            }

            // Lock user quota row FIRST so concurrent session creations serialize on the 3-upload cap!
            lockUserQuotaRow(cmd.ownerUserId());

            String effectiveIdemKey = cmd.collaborativeUpload() && cmd.actorUserId() != null
                    ? "collab:" + cmd.actorUserId() + ":" + idempotencyKey
                    : idempotencyKey;

            // Check idempotency key (owner/actor-scoped).
            List<Object[]> existing = jdbcTemplate.query("""
                    SELECT upload_id, request_fingerprint, session_state
                    FROM upload_sessions
                    WHERE owner_user_id = ? AND idempotency_key = ?
                    """,
                    (rs, rowNum) -> new Object[]{
                            rs.getObject(1, UUID.class),
                            rs.getString(2),
                            rs.getString(3)
                    },
                    cmd.ownerUserId(), effectiveIdemKey);

            if (!existing.isEmpty()) {
                UUID existingId = (UUID) existing.get(0)[0];
                String existingFp = (String) existing.get(0)[1];
                String existingState = (String) existing.get(0)[2];
                if (!Objects.equals(existingFp, fingerprint)) {
                    throw new ApiException(HttpStatus.CONFLICT, "idempotency-conflict", "Idempotency Conflict",
                            "Idempotency-Key was already used with different upload parameters.", "IDEMPOTENCY_CONFLICT");
                }
                if ("INITIATING".equals(existingState) || "COMPLETING".equals(existingState)
                        || "PENDING_VERIFICATION".equals(existingState)) {
                    throw new ApiException(HttpStatus.CONFLICT, "upload-in-progress", "Upload In Progress",
                            "An upload with this Idempotency-Key is currently processing.", "UPLOAD_IN_PROGRESS");
                }
                if ("UPLOADING".equals(existingState) || "COMPLETED".equals(existingState)) {
                    return new PreparedInit(true, existingId, null, null, null, 0L, false, null);
                }
                throw new ApiException(HttpStatus.CONFLICT, "idempotency-key-exhausted", "Idempotency Key Exhausted",
                        "A previous upload with this Idempotency-Key already ended (" + existingState + "). Start a new upload.",
                        "IDEMPOTENCY_KEY_EXHAUSTED");
            }

            // Shared 3-active-upload cap (per actor for collaborative uploads, per owner otherwise).
            long activeCount = cmd.collaborativeUpload() && cmd.actorUserId() != null
                    ? countActiveCollaborativeSessions(cmd.actorUserId())
                    : countActiveSessions(cmd.ownerUserId());
            if (activeCount >= MultipartUploadProperties.MAX_CONCURRENT_UPLOADS) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "concurrent-upload-limit",
                        "Concurrent Upload Limit Reached",
                        "You already have 3 active uploads. Complete or cancel an active upload before starting another.",
                        "CONCURRENT_UPLOAD_LIMIT");
            }

            UUID fileId;
            UUID versionId;
            String objectKey;
            String displayName;
            UUID expectedActiveVerId = null;
            Long expectedLockVer = null;
            boolean isReplacement = false;

            if (policy == DuplicatePolicy.NEW_VERSION) {
                UUID targetId = cmd.targetFileId();
                if (targetId == null && !cmd.collaborativeUpload()) {
                    targetId = fileLifecycleService.findActiveFileIdByNameIgnoreCase(cmd.ownerUserId(), sanitizedFilename)
                            .orElse(null);
                }
                if (targetId != null) {
                    var pendingVer = fileLifecycleService.prepareNewVersion(
                            cmd.ownerUserId(), targetId, sanitizedFilename,
                            cmd.expectedSizeBytes(), normalizedContentType, expectedSha, cmd.ifMatchHeader());
                    fileId = pendingVer.fileId();
                    versionId = pendingVer.versionId();
                    objectKey = pendingVer.objectKey();
                    displayName = pendingVer.displayName();
                    expectedActiveVerId = pendingVer.expectedActiveVersionId();
                    expectedLockVer = pendingVer.expectedLockVersion();
                    isReplacement = true;
                } else {
                    displayName = fileLifecycleService.resolveDisplayName(
                            cmd.ownerUserId(), cmd.destinationFolderId(), sanitizedFilename, false);
                    var pendingFile = fileLifecycleService.createPendingFileAndVersion(
                            cmd.ownerUserId(), cmd.destinationFolderId(), displayName,
                            cmd.expectedSizeBytes(), normalizedContentType, expectedSha);
                    fileId = pendingFile.fileId();
                    versionId = pendingFile.versionId();
                    objectKey = pendingFile.objectKey();
                }
            } else {
                displayName = fileLifecycleService.resolveDisplayName(
                        cmd.ownerUserId(), cmd.destinationFolderId(), sanitizedFilename,
                        policy == DuplicatePolicy.KEEP_BOTH);
                var pendingFile = fileLifecycleService.createPendingFileAndVersion(
                        cmd.ownerUserId(), cmd.destinationFolderId(), displayName,
                        cmd.expectedSizeBytes(), normalizedContentType, expectedSha);
                fileId = pendingFile.fileId();
                versionId = pendingFile.versionId();
                objectKey = pendingFile.objectKey();
            }

            Instant now = nowMicros();
            Instant leaseUntil = now.plus(properties.leaseDuration());
            Instant expiresAt = now.plus(properties.inactivityExpiry());
            UUID uploadId = UUID.randomUUID();

            jdbcTemplate.update("""
                    INSERT INTO upload_sessions (
                        upload_id, owner_user_id, destination_folder_id, actor_user_id, collaborative_upload,
                        target_file_id, target_version_id,
                        provider_upload_id, object_key, upload_mode, expected_size_bytes,
                        part_size_bytes, total_parts, expected_sha256_hex, declared_content_type,
                        expected_active_version_id, expected_lock_version, duplicate_policy,
                        declared_filename, idempotency_key, request_fingerprint, session_state,
                        fencing_token, lease_expires_at, last_activity_at, expires_at,
                        network_bytes_transferred, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, 'MULTIPART', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                            'INITIATING', 1, ?, ?, ?, 0, ?, ?)
                    """,
                    uploadId, cmd.ownerUserId(), cmd.destinationFolderId(),
                    cmd.collaborativeUpload() ? cmd.actorUserId() : null, cmd.collaborativeUpload(),
                    fileId, versionId,
                    objectKey, cmd.expectedSizeBytes(), partSize, totalParts,
                    expectedSha, normalizedContentType, expectedActiveVerId, expectedLockVer,
                    policy.name(), displayName, effectiveIdemKey, fingerprint,
                    Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(expiresAt),
                    Timestamp.from(now), Timestamp.from(now));

            // Atomic quota reservation for FULL expectedSizeBytes (never per chunk!).
            try {
                quotaService.reserveForUpload(cmd.ownerUserId(), uploadId, cmd.expectedSizeBytes());
            } catch (ApiException ex) {
                if (cmd.collaborativeUpload() && "QUOTA_EXCEEDED".equals(ex.getErrorCode())) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "shared-storage-full",
                            "Shared Workspace Full",
                            "The shared workspace does not have enough available storage.",
                            "SHARED_STORAGE_FULL");
                }
                throw ex;
            }
            activityService.recordMultipartEvent(
                    cmd.ownerUserId(), fileId, versionId, uploadId, displayName,
                    ActivityEventType.MULTIPART_UPLOAD_INITIATED, cmd.expectedSizeBytes(), null, null);

            return new PreparedInit(false, uploadId, fileId, versionId, objectKey, 1L, isReplacement, displayName);
        });

        if (prepared == null) {
            throw new IllegalStateException("Multipart initiation transaction returned null");
        }
        if (prepared.replayed()) {
            return new InitiateResult(true, getSession(cmd.ownerUserId(), prepared.uploadId()));
        }

        // External provider CreateMultipartUpload strictly OUTSIDE any DB transaction.
        StorageResult<MultipartInitReceipt> initRes =
                mpStorage.createMultipart(prepared.objectKey(), normalizedContentType);

        if (!initRes.isSuccess()) {
            boolean safeAbsent = initRes.outcome() == StorageOutcome.ACCESS_DENIED
                    || initRes.outcome() == StorageOutcome.MISSING_BUCKET
                    || initRes.outcome() == StorageOutcome.PERMANENT_CONFIG_ERROR;
            if (safeAbsent) {
                failBeforeUploadIdTx(cmd.ownerUserId(), prepared.uploadId(), prepared.fileId(),
                        prepared.versionId(), prepared.isReplacement(), prepared.fencingToken(),
                        prepared.displayName(), "INIT_" + initRes.outcome().name(), true);
            } else {
                // Uncertain outcome: keep INITIATING with expiring lease for orphan reconciliation.
                recordInitErrorKeepInitiating(prepared.uploadId(), "INIT_" + initRes.outcome().name());
            }
            throw storageUnavailable();
        }

        String providerUploadId = initRes.value().providerUploadId();
        boolean activated = Boolean.TRUE.equals(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            int updated = jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET provider_upload_id = ?,
                        session_state = 'UPLOADING',
                        lease_expires_at = NULL,
                        last_activity_at = GREATEST(created_at, ?),
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ?
                      AND owner_user_id = ?
                      AND session_state = 'INITIATING'
                      AND fencing_token = ?
                    """, providerUploadId, ts, ts, prepared.uploadId(), cmd.ownerUserId(), prepared.fencingToken());
            return updated == 1;
        }));

        if (!activated) {
            // Cancelled/fenced while creating provider upload — abort orphan immediately!
            mpStorage.abortMultipart(prepared.objectKey(), providerUploadId);
            throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                    "Upload session changed state during initialization.", "UPLOAD_STATE_CONFLICT");
        }

        return new InitiateResult(false, getSession(cmd.ownerUserId(), prepared.uploadId()));
    }

    // --- 2. Read / List Sessions ---

    public List<ResumableSessionItemDto> listResumableSessions(UUID ownerUserId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Instant now = nowMicros();
        List<ResumableSessionItemDto> rows = jdbcTemplate.query("""
                SELECT
                    us.upload_id,
                    us.session_state,
                    us.declared_filename,
                    us.expected_size_bytes,
                    us.part_size_bytes,
                    us.total_parts,
                    us.expected_sha256_hex,
                    us.duplicate_policy,
                    us.target_file_id,
                    us.last_activity_at,
                    us.expires_at,
                    us.last_error_code,
                    COALESCE(SUM(up.size_bytes) FILTER (WHERE up.verification_state = 'VERIFIED'), 0) AS verified_bytes,
                    COUNT(up.part_number) FILTER (WHERE up.verification_state = 'VERIFIED') AS completed_parts
                FROM upload_sessions us
                LEFT JOIN upload_parts up ON up.upload_id = us.upload_id
                WHERE us.owner_user_id = ?
                  AND us.collaborative_upload = FALSE
                  AND us.upload_mode = 'MULTIPART'
                  AND us.session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                  AND (us.expires_at > ? OR us.session_state IN ('PENDING_VERIFICATION', 'PENDING_SCAN'))
                GROUP BY us.upload_id
                ORDER BY us.last_activity_at DESC, us.upload_id ASC
                LIMIT 20
                """,
                (rs, rowNum) -> new ResumableSessionItemDto(
                        rs.getObject("upload_id", UUID.class),
                        rs.getString("session_state"),
                        rs.getString("declared_filename"),
                        rs.getLong("expected_size_bytes"),
                        rs.getInt("part_size_bytes"),
                        rs.getInt("total_parts"),
                        rs.getLong("verified_bytes"),
                        rs.getInt("completed_parts"),
                        rs.getString("expected_sha256_hex"),
                        rs.getString("duplicate_policy"),
                        rs.getObject("target_file_id", UUID.class),
                        rs.getTimestamp("last_activity_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("last_error_code")),
                ownerUserId, Timestamp.from(now));
        return rows;
    }

    public List<ResumableSessionItemDto> listCollaborativeResumableSessions(UUID actorUserId) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Instant now = nowMicros();
        return jdbcTemplate.query("""
                SELECT
                    us.upload_id,
                    us.session_state,
                    us.declared_filename,
                    us.expected_size_bytes,
                    us.part_size_bytes,
                    us.total_parts,
                    us.expected_sha256_hex,
                    us.duplicate_policy,
                    us.target_file_id,
                    us.last_activity_at,
                    us.expires_at,
                    us.last_error_code,
                    COALESCE(SUM(up.size_bytes) FILTER (WHERE up.verification_state = 'VERIFIED'), 0) AS verified_bytes,
                    COUNT(up.part_number) FILTER (WHERE up.verification_state = 'VERIFIED') AS completed_parts
                FROM upload_sessions us
                LEFT JOIN upload_parts up ON up.upload_id = us.upload_id
                WHERE us.actor_user_id = ?
                  AND us.collaborative_upload = TRUE
                  AND us.upload_mode = 'MULTIPART'
                  AND us.session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                  AND (us.expires_at > ? OR us.session_state IN ('PENDING_VERIFICATION', 'PENDING_SCAN'))
                GROUP BY us.upload_id
                ORDER BY us.last_activity_at DESC, us.upload_id ASC
                LIMIT 20
                """,
                (rs, rowNum) -> new ResumableSessionItemDto(
                        rs.getObject("upload_id", UUID.class),
                        rs.getString("session_state"),
                        rs.getString("declared_filename"),
                        rs.getLong("expected_size_bytes"),
                        rs.getInt("part_size_bytes"),
                        rs.getInt("total_parts"),
                        rs.getLong("verified_bytes"),
                        rs.getInt("completed_parts"),
                        rs.getString("expected_sha256_hex"),
                        rs.getString("duplicate_policy"),
                        rs.getObject("target_file_id", UUID.class),
                        rs.getTimestamp("last_activity_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("last_error_code")),
                actorUserId, Timestamp.from(now));
    }

    public MultipartSessionDto getSession(UUID ownerUserId, UUID uploadId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT
                    upload_id, session_state, declared_filename, expected_size_bytes,
                    part_size_bytes, total_parts, network_bytes_transferred, duplicate_policy,
                    target_file_id, target_version_id, expected_sha256_hex,
                    last_activity_at, expires_at, created_at, last_error_code
                FROM upload_sessions
                WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                """, uploadId, ownerUserId);

        if (rows.isEmpty()) {
            throw uploadNotFound();
        }
        Map<String, Object> row = rows.get(0);
        int totalParts = ((Number) row.get("total_parts")).intValue();

        List<PartSummaryDto> parts = jdbcTemplate.query("""
                SELECT part_number, size_bytes, verification_state, updated_at
                FROM upload_parts
                WHERE upload_id = ?
                ORDER BY part_number ASC
                """,
                (rs, i) -> new PartSummaryDto(
                        rs.getInt("part_number"),
                        rs.getLong("size_bytes"),
                        rs.getString("verification_state"),
                        rs.getTimestamp("updated_at").toInstant()),
                uploadId);

        Set<Integer> completedSet = new HashSet<>();
        long verifiedBytes = 0L;
        for (PartSummaryDto p : parts) {
            if ("VERIFIED".equals(p.verificationState())) {
                completedSet.add(p.partNumber());
                verifiedBytes += p.sizeBytes();
            }
        }
        List<Integer> completed = completedSet.stream().sorted().toList();
        List<Integer> missing = new ArrayList<>();
        for (int p = 1; p <= totalParts; p++) {
            if (!completedSet.contains(p)) {
                missing.add(p);
            }
        }

        Integer resultVersionNumber = null;
        String state = (String) row.get("session_state");
        UUID targetVersionId = (UUID) row.get("target_version_id");
        if ("COMPLETED".equals(state) && targetVersionId != null) {
            resultVersionNumber = jdbcTemplate.queryForObject(
                    "SELECT version_number FROM file_versions WHERE version_id = ?",
                    Integer.class, targetVersionId);
        }

        return new MultipartSessionDto(
                (UUID) row.get("upload_id"),
                state,
                (String) row.get("declared_filename"),
                ((Number) row.get("expected_size_bytes")).longValue(),
                ((Number) row.get("part_size_bytes")).intValue(),
                totalParts,
                verifiedBytes,
                ((Number) row.get("network_bytes_transferred")).longValue(),
                (String) row.get("duplicate_policy"),
                (UUID) row.get("target_file_id"),
                targetVersionId,
                (String) row.get("expected_sha256_hex"),
                completed,
                missing,
                parts,
                ((Timestamp) row.get("last_activity_at")).toInstant(),
                ((Timestamp) row.get("expires_at")).toInstant(),
                ((Timestamp) row.get("created_at")).toInstant(),
                (String) row.get("last_error_code"),
                resultVersionNumber);
    }

    // --- 3. Upload Part ---

    public PartUploadResult uploadPart(UploadPartCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        MultipartStoragePort mpStorage = requireMultipartStorage();

        String expectedPartShaHex = parseOptionalSha256(cmd.expectedPartSha256Header());

        // Read-only authorization & state snapshot before streaming.
        record SessionAuth(
                String objectKey,
                String providerUploadId,
                long expectedFileSize,
                int partSize,
                int totalParts,
                long fencingToken,
                String filename,
                String declaredContentType,
                String existingState,
                Long existingSize,
                String existingShaHex,
                String existingEtag
        ) {
        }

        SessionAuth auth = tx.execute(status -> {
            if (!authService.isUserActive(cmd.ownerUserId())) {
                throw accountDisabled();
            }
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT object_key, provider_upload_id, expected_size_bytes, part_size_bytes,
                           total_parts, fencing_token, declared_filename, declared_content_type,
                           session_state, expires_at
                    FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                    """, cmd.uploadId(), cmd.ownerUserId());
            if (rows.isEmpty()) {
                throw uploadNotFound();
            }
            Map<String, Object> r = rows.get(0);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Cannot upload parts when session state is " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!nowMicros().isBefore(expiresAt)) {
                throw sessionExpired();
            }
            int totalParts = ((Number) r.get("total_parts")).intValue();
            if (cmd.partNumber() < 1 || cmd.partNumber() > totalParts) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-number", "Invalid Part Number",
                        "partNumber must be between 1 and " + totalParts + ".", "INVALID_PART_NUMBER");
            }

            List<Object[]> existingPart = jdbcTemplate.query("""
                    SELECT verification_state, size_bytes, sha256_hex, etag
                    FROM upload_parts
                    WHERE upload_id = ? AND part_number = ?
                    """,
                    (rs, i) -> new Object[]{
                            rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4)
                    },
                    cmd.uploadId(), cmd.partNumber());

            return new SessionAuth(
                    (String) r.get("object_key"),
                    (String) r.get("provider_upload_id"),
                    ((Number) r.get("expected_size_bytes")).longValue(),
                    ((Number) r.get("part_size_bytes")).intValue(),
                    totalParts,
                    ((Number) r.get("fencing_token")).longValue(),
                    (String) r.get("declared_filename"),
                    (String) r.get("declared_content_type"),
                    existingPart.isEmpty() ? null : (String) existingPart.get(0)[0],
                    existingPart.isEmpty() ? null : (Long) existingPart.get(0)[1],
                    existingPart.isEmpty() ? null : (String) existingPart.get(0)[2],
                    existingPart.isEmpty() ? null : (String) existingPart.get(0)[3]);
        });

        if (auth == null || auth.providerUploadId() == null) {
            throw uploadNotFound();
        }

        long expectedPartSize = expectedPartSize(auth.expectedFileSize(), auth.partSize(), auth.totalParts(), cmd.partNumber());
        long declaredPartSize = parseExpectedPartSize(cmd.expectedPartSizeHeader(), expectedPartSize);
        if (cmd.contentLength() >= 0L && cmd.contentLength() != declaredPartSize) {
            throw sizeMismatch("Content-Length does not match X-Expected-Part-Size.");
        }

        // Fast-path idempotent duplicate check vs conflicting duplicate check before streaming bytes.
        if ("VERIFIED".equals(auth.existingState()) && expectedPartShaHex != null
                && auth.existingShaHex() != null) {
            if (auth.existingShaHex().equals(expectedPartShaHex)
                    && Objects.equals(auth.existingSize(), expectedPartSize)) {
                return buildPartResult(true, cmd.uploadId(), cmd.partNumber(), expectedPartSize, auth.totalParts());
            }
            throw new ApiException(HttpStatus.CONFLICT, "part-conflict", "Conflicting Duplicate Part",
                    "Part " + cmd.partNumber() + " was already confirmed with different content.", "PART_CONFLICT");
        }

        // Stream directly to S3 outside any DB tx with bounded byte counting & inline SHA-256.
        BufferedInputStream buffered = new BufferedInputStream(cmd.bodyStream(), 16_384);
        if (cmd.partNumber() == 1) {
            byte[] peek = peekHeader(buffered, SNIFF_PEEK_BYTES);
            ContentTypeValidator.validate(auth.filename(), auth.declaredContentType(), peek, peek.length);
        }

        LimitedDigestInputStream counting = new LimitedDigestInputStream(buffered, expectedPartSize);
        String expectedBase64 = expectedPartShaHex != null
                ? Base64.getEncoder().encodeToString(HexFormat.of().parseHex(expectedPartShaHex))
                : null;

        StorageResult<PutReceipt> putRes = mpStorage.uploadPart(
                auth.objectKey(),
                auth.providerUploadId(),
                cmd.partNumber(),
                counting,
                expectedPartSize,
                expectedBase64);

        long bytesAttempted = counting.bytesRead();
        if (bytesAttempted > 0L) {
            incrementNetworkBytesBestEffort(cmd.uploadId(), bytesAttempted);
        }

        if (!putRes.isSuccess()) {
            if (putRes.outcome() == StorageOutcome.INTEGRITY_MISMATCH) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "checksum-mismatch",
                        "Part Checksum Mismatch",
                        "Uploaded part content did not match X-Part-SHA256.", "CHECKSUM_MISMATCH");
            }
            if (putRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload Session Gone",
                        "The multipart upload session is no longer active.", "UPLOAD_STATE_CONFLICT");
            }
            throw storageUnavailable();
        }

        if (counting.bytesRead() != expectedPartSize) {
            throw sizeMismatch("Uploaded part byte count did not match expected part size.");
        }
        try {
            if (buffered.read() != -1) {
                throw sizeMismatch("Uploaded part exceeded expected part size.");
            }
        } catch (IOException ex) {
            throw sizeMismatch("Failed while confirming end of uploaded part stream.");
        }

        String actualShaHex = counting.sha256Hex();
        if (expectedPartShaHex != null && !expectedPartShaHex.equals(actualShaHex)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "checksum-mismatch",
                    "Part Checksum Mismatch",
                    "Uploaded part SHA-256 digest does not match X-Part-SHA256.", "CHECKSUM_MISMATCH");
        }
        String returnedEtag = putRes.value().etag();

        // Persist confirmed part receipt conditionally (UPLOADING + matching fencing_token).
        boolean idempotent = Boolean.TRUE.equals(tx.execute(status -> {
            List<Object[]> sessionCheck = jdbcTemplate.query("""
                    SELECT session_state, fencing_token FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ?
                    """,
                    (rs, i) -> new Object[]{rs.getString(1), rs.getLong(2)},
                    cmd.uploadId(), cmd.ownerUserId());
            if (sessionCheck.isEmpty() || !"UPLOADING".equals(sessionCheck.get(0)[0])
                    || ((Number) sessionCheck.get(0)[1]).longValue() != auth.fencingToken()) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                        "Upload session changed state while part was uploading.", "UPLOAD_STATE_CONFLICT");
            }

            List<Object[]> existing = jdbcTemplate.query("""
                    SELECT verification_state, sha256_hex, etag FROM upload_parts
                    WHERE upload_id = ? AND part_number = ?
                    """,
                    (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)},
                    cmd.uploadId(), cmd.partNumber());

            if (!existing.isEmpty() && "VERIFIED".equals(existing.get(0)[0])) {
                String oldSha = (String) existing.get(0)[1];
                String oldEtag = (String) existing.get(0)[2];
                boolean shaConflict = oldSha != null && !oldSha.equals(actualShaHex);
                boolean etagConflict = oldSha == null && oldEtag != null && !normalizeEtag(oldEtag).equals(normalizeEtag(returnedEtag));
                if (shaConflict || etagConflict) {
                    throw new ApiException(HttpStatus.CONFLICT, "part-conflict", "Conflicting Duplicate Part",
                            "Part " + cmd.partNumber() + " conflicts with previously confirmed part.", "PART_CONFLICT");
                }
                return true;
            }

            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    INSERT INTO upload_parts (upload_id, part_number, size_bytes, etag, sha256_hex, verification_state, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'VERIFIED', ?)
                    ON CONFLICT (upload_id, part_number) DO UPDATE SET
                        size_bytes = EXCLUDED.size_bytes,
                        etag = EXCLUDED.etag,
                        sha256_hex = EXCLUDED.sha256_hex,
                        verification_state = 'VERIFIED',
                        updated_at = EXCLUDED.updated_at
                    """, cmd.uploadId(), cmd.partNumber(), expectedPartSize, returnedEtag, actualShaHex, ts);

            // Meaningful provider-acknowledged activity advances last_activity_at.
            jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET last_activity_at = GREATEST(last_activity_at, ?),
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND session_state = 'UPLOADING' AND fencing_token = ?
                    """, ts, ts, cmd.uploadId(), auth.fencingToken());
            return false;
        }));

        return buildPartResult(idempotent, cmd.uploadId(), cmd.partNumber(), expectedPartSize, auth.totalParts());
    }

    // --- 4. Pause (observable activity event only; state remains UPLOADING) ---

    public void recordPause(UUID ownerUserId, UUID uploadId) {
        tx.executeWithoutResult(status -> {
            List<Object[]> rows = jdbcTemplate.query("""
                    SELECT target_file_id, target_version_id, declared_filename, session_state
                    FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                    """,
                    (rs, i) -> new Object[]{
                            rs.getObject(1, UUID.class),
                            rs.getObject(2, UUID.class),
                            rs.getString(3),
                            rs.getString(4)
                    },
                    uploadId, ownerUserId);
            if (rows.isEmpty()) {
                throw uploadNotFound();
            }
            if (!"UPLOADING".equals(rows.get(0)[3])) {
                return;
            }
            // Note: PAUSE does NOT extend expires_at or last_activity_at!
            activityService.recordMultipartEvent(
                    ownerUserId, (UUID) rows.get(0)[0], (UUID) rows.get(0)[1], uploadId, (String) rows.get(0)[2],
                    ActivityEventType.MULTIPART_UPLOAD_PAUSED, null, null, null);
        });
    }

    // --- 5. Resume & Reconcile against provider ListParts ---

    public MultipartSessionDto resume(UUID ownerUserId, UUID uploadId) {
        MultipartStoragePort mpStorage = requireMultipartStorage();

        record ResumeContext(
                String objectKey,
                String providerUploadId,
                long expectedSize,
                int partSize,
                int totalParts,
                long fencingToken,
                UUID fileId,
                UUID versionId,
                String filename
        ) {
        }

        ResumeContext ctx = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT object_key, provider_upload_id, expected_size_bytes, part_size_bytes,
                           total_parts, fencing_token, target_file_id, target_version_id,
                           declared_filename, session_state, expires_at
                    FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                    """, uploadId, ownerUserId);
            if (rows.isEmpty()) {
                throw uploadNotFound();
            }
            Map<String, Object> r = rows.get(0);
            String state = (String) r.get("session_state");
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Cannot Resume Upload",
                        "Upload session is in state " + state + " and cannot be resumed.", "UPLOAD_STATE_CONFLICT");
            }
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!nowMicros().isBefore(expiresAt)) {
                throw sessionExpired();
            }
            return new ResumeContext(
                    (String) r.get("object_key"),
                    (String) r.get("provider_upload_id"),
                    ((Number) r.get("expected_size_bytes")).longValue(),
                    ((Number) r.get("part_size_bytes")).intValue(),
                    ((Number) r.get("total_parts")).intValue(),
                    ((Number) r.get("fencing_token")).longValue(),
                    (UUID) r.get("target_file_id"),
                    (UUID) r.get("target_version_id"),
                    (String) r.get("declared_filename"));
        });

        if (ctx == null || ctx.providerUploadId() == null) {
            throw uploadNotFound();
        }

        // Reconcile manifest against actual provider inventory (OUTSIDE DB tx).
        StorageResult<List<MultipartPartInfo>> listRes =
                mpStorage.listParts(ctx.objectKey(), ctx.providerUploadId());
        if (!listRes.isSuccess()) {
            if (listRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                throw sessionExpired();
            }
            throw storageUnavailable();
        }
        List<MultipartPartInfo> providerParts = listRes.value();

        tx.executeWithoutResult(status -> {
            List<Map<String, Object>> localRows = jdbcTemplate.queryForList("""
                    SELECT part_number, size_bytes, etag, verification_state
                    FROM upload_parts
                    WHERE upload_id = ?
                    """, uploadId);
            Map<Integer, Map<String, Object>> localByNo = new HashMap<>();
            for (Map<String, Object> lr : localRows) {
                localByNo.put(((Number) lr.get("part_number")).intValue(), lr);
            }

            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            Set<Integer> seenOnProvider = new HashSet<>();

            for (MultipartPartInfo pp : providerParts) {
                seenOnProvider.add(pp.partNumber());
                if (pp.partNumber() < 1 || pp.partNumber() > ctx.totalParts()) {
                    continue;
                }
                long expectedLen = expectedPartSize(ctx.expectedSize(), ctx.partSize(), ctx.totalParts(), pp.partNumber());
                if (pp.sizeBytes() != expectedLen || pp.eTag() == null || pp.eTag().isBlank()) {
                    // Mark invalid if size mismatch so client re-uploads cleanly.
                    jdbcTemplate.update("""
                            UPDATE upload_parts SET verification_state = 'INVALID', updated_at = ?
                            WHERE upload_id = ? AND part_number = ?
                            """, ts, uploadId, pp.partNumber());
                    continue;
                }
                Map<String, Object> local = localByNo.get(pp.partNumber());
                if (local == null) {
                    // Provider accepted part whose DB ack was lost — backfill verified ETag!
                    jdbcTemplate.update("""
                            INSERT INTO upload_parts (upload_id, part_number, size_bytes, etag, sha256_hex, verification_state, updated_at)
                            VALUES (?, ?, ?, ?, NULL, 'VERIFIED', ?)
                            ON CONFLICT (upload_id, part_number) DO NOTHING
                            """, uploadId, pp.partNumber(), pp.sizeBytes(), pp.eTag(), ts);
                } else if (!normalizeEtag((String) local.get("etag")).equals(normalizeEtag(pp.eTag()))) {
                    // Conflicting ETag between DB manifest and provider inventory — require re-upload!
                    jdbcTemplate.update("""
                            UPDATE upload_parts SET verification_state = 'INVALID', updated_at = ?
                            WHERE upload_id = ? AND part_number = ?
                            """, ts, uploadId, pp.partNumber());
                }
            }

            // Any local VERIFIED part missing on provider must be marked INVALID so client re-uploads it.
            for (Integer localPartNo : localByNo.keySet()) {
                if (!seenOnProvider.contains(localPartNo)) {
                    jdbcTemplate.update("""
                            UPDATE upload_parts SET verification_state = 'INVALID', updated_at = ?
                            WHERE upload_id = ? AND part_number = ?
                            """, ts, uploadId, localPartNo);
                }
            }

            activityService.recordMultipartEvent(
                    ownerUserId, ctx.fileId(), ctx.versionId(), uploadId, ctx.filename(),
                    ActivityEventType.MULTIPART_UPLOAD_RESUMED, null, null, null);
        });

        return getSession(ownerUserId, uploadId);
    }

    // --- 6. Complete (8-point manifest check -> parsed SDK completion -> PENDING_VERIFICATION) ---

    public CompleteResult complete(UUID ownerUserId, UUID uploadId) {
        MultipartStoragePort mpStorage = requireMultipartStorage();

        record AcquiredComplete(
                boolean alreadyCompleted,
                boolean alreadyVerifying,
                String objectKey,
                String providerUploadId,
                long expectedSize,
                int partSize,
                int totalParts,
                long newFencingToken,
                List<CompletedPartSpec> appManifest
        ) {
        }

        AcquiredComplete acq = tx.execute(status -> {
            if (!authService.isUserActive(ownerUserId)) {
                throw accountDisabled();
            }
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT object_key, provider_upload_id, expected_size_bytes, part_size_bytes,
                           total_parts, fencing_token, session_state, expires_at,
                           actor_user_id, collaborative_upload, destination_folder_id,
                           target_file_id, expected_active_version_id
                    FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                    FOR NO KEY UPDATE
                    """, uploadId, ownerUserId);
            if (rows.isEmpty()) {
                throw uploadNotFound();
            }
            Map<String, Object> r = rows.get(0);
            String state = (String) r.get("session_state");
            if ("COMPLETED".equals(state)) {
                return new AcquiredComplete(true, false, null, null, 0L, 0, 0, 0L, List.of());
            }
            if ("PENDING_VERIFICATION".equals(state)) {
                return new AcquiredComplete(false, true, null, null, 0L, 0, 0, 0L, List.of());
            }
            if (!"UPLOADING".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Cannot Complete Upload",
                        "Upload session is in state " + state + ".", "UPLOAD_STATE_CONFLICT");
            }
            if (Boolean.TRUE.equals(r.get("collaborative_upload"))) {
                CollaborativeFinalizationGuard guard = collaborativeGuardProvider != null
                        ? collaborativeGuardProvider.getIfAvailable()
                        : null;
                boolean allowed = guard != null && guard.isAuthorizedToFinalize(
                        (UUID) r.get("actor_user_id"),
                        ownerUserId,
                        (UUID) r.get("destination_folder_id"),
                        (UUID) r.get("target_file_id"),
                        r.get("expected_active_version_id") != null);
                if (!allowed) {
                    if (guard != null) {
                        guard.onFinalizationRejected((UUID) r.get("actor_user_id"), ownerUserId, uploadId, "MULTIPART_COMPLETE");
                    }
                    throw new ApiException(
                            HttpStatus.FORBIDDEN,
                            "shared-access-revoked",
                            "Shared Access Revoked",
                            "Your editor access to this shared resource is no longer active.",
                            "SHARED_ACCESS_REVOKED");
                }
            }
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();
            if (!nowMicros().isBefore(expiresAt)) {
                throw sessionExpired();
            }

            long expectedSize = ((Number) r.get("expected_size_bytes")).longValue();
            int partSize = ((Number) r.get("part_size_bytes")).intValue();
            int totalParts = ((Number) r.get("total_parts")).intValue();
            long oldToken = ((Number) r.get("fencing_token")).longValue();

            // Load persisted application-owned ordered manifest (never trust client manifest!).
            List<Map<String, Object>> manifestRows = jdbcTemplate.queryForList("""
                    SELECT part_number, size_bytes, etag
                    FROM upload_parts
                    WHERE upload_id = ? AND verification_state = 'VERIFIED'
                    ORDER BY part_number ASC
                    """, uploadId);

            // Points 3-6: verify exact ascending 1..totalParts, exact part sizes, total size, non-blank ETags.
            long sumSize = 0L;
            List<CompletedPartSpec> manifest = new ArrayList<>();
            for (int i = 0; i < manifestRows.size(); i++) {
                Map<String, Object> mr = manifestRows.get(i);
                int pn = ((Number) mr.get("part_number")).intValue();
                long sz = ((Number) mr.get("size_bytes")).longValue();
                String etag = (String) mr.get("etag");
                if (pn != i + 1) {
                    throw incompleteManifest("Missing part " + (i + 1) + " in upload manifest.");
                }
                long expectedLen = expectedPartSize(expectedSize, partSize, totalParts, pn);
                if (sz != expectedLen || etag == null || etag.isBlank()) {
                    throw incompleteManifest("Part " + pn + " size or ETag is invalid.");
                }
                sumSize += sz;
                manifest.add(new CompletedPartSpec(pn, etag));
            }
            if (manifest.size() != totalParts || sumSize != expectedSize) {
                throw incompleteManifest("Expected " + totalParts + " parts (" + expectedSize
                        + " bytes), found " + manifest.size() + " (" + sumSize + " bytes).");
            }

            // Atomic ownership acquisition: UPLOADING -> COMPLETING with incremented fencing token.
            long nextToken = oldToken + 1L;
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            Timestamp leaseTs = Timestamp.from(now.plus(properties.leaseDuration()));
            int updated = jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'COMPLETING',
                        fencing_token = ?,
                        lease_expires_at = ?,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND owner_user_id = ?
                      AND session_state = 'UPLOADING' AND fencing_token = ?
                    """, nextToken, leaseTs, ts, uploadId, ownerUserId, oldToken);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Completion Already Started",
                        "Another completion or cancellation request won the race.", "UPLOAD_STATE_CONFLICT");
            }

            return new AcquiredComplete(
                    false, false,
                    (String) r.get("object_key"),
                    (String) r.get("provider_upload_id"),
                    expectedSize, partSize, totalParts, nextToken, manifest);
        });

        if (acq == null) {
            throw new IllegalStateException("Complete acquisition returned null");
        }
        if (acq.alreadyCompleted()) {
            return new CompleteResult(201, getSession(ownerUserId, uploadId));
        }
        if (acq.alreadyVerifying()) {
            return new CompleteResult(202, getSession(ownerUserId, uploadId));
        }

        // Points 7-8: verify actual provider ListParts inventory matches app-owned manifest (NO DB tx held!).
        StorageResult<List<MultipartPartInfo>> listRes =
                mpStorage.listParts(acq.objectKey(), acq.providerUploadId());
        if (!listRes.isSuccess()) {
            revertCompletingToUploading(ownerUserId, uploadId, acq.newFencingToken(), "LIST_PARTS_" + listRes.outcome().name());
            throw storageUnavailable();
        }
        if (!inventoryMatchesManifest(listRes.value(), acq.appManifest(), acq.expectedSize(), acq.partSize(), acq.totalParts())) {
            revertCompletingToUploading(ownerUserId, uploadId, acq.newFencingToken(), "MANIFEST_MISMATCH");
            throw incompleteManifest("Storage part inventory does not match the recorded upload manifest. Resume to reconcile.");
        }

        // Parsed AWS SDK completion result (never checks raw HTTP 200 alone!).
        StorageResult<MultipartCompleteReceipt> completeRes =
                mpStorage.completeMultipart(acq.objectKey(), acq.providerUploadId(), acq.appManifest());

        if (!completeRes.isSuccess()) {
            if (completeRes.outcome() == StorageOutcome.UNKNOWN_OUTCOME
                    || completeRes.outcome() == StorageOutcome.TRANSIENT_FAILURE) {
                // Leave in COMPLETING so recovery worker checks GET on final object key (RD-05)!
                recordLastErrorKeepState(uploadId, acq.newFencingToken(), "COMPLETE_" + completeRes.outcome().name());
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "completion-uncertain",
                        "Upload Finalization Uncertain",
                        "Object assembly outcome is uncertain. Poll session status shortly; do not re-upload.",
                        "STORAGE_UNAVAILABLE");
            }
            revertCompletingToUploading(ownerUserId, uploadId, acq.newFencingToken(), "COMPLETE_" + completeRes.outcome().name());
            throw storageUnavailable();
        }

        // Transition COMPLETING -> PENDING_VERIFICATION and enqueue durable UPLOAD_VERIFICATION job atomically.
        String completedVersionId = completeRes.value() != null ? completeRes.value().versionId() : null;
        boolean queued = Boolean.TRUE.equals(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            int updated = jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'PENDING_VERIFICATION',
                        lease_expires_at = NULL,
                        last_error_code = NULL,
                        last_activity_at = GREATEST(last_activity_at, ?),
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND owner_user_id = ?
                      AND session_state = 'COMPLETING' AND fencing_token = ?
                    """, ts, ts, uploadId, ownerUserId, acq.newFencingToken());
            if (updated != 1) {
                return false;
            }
            if (completedVersionId != null && !completedVersionId.isBlank()) {
                jdbcTemplate.update("""
                        UPDATE file_versions
                        SET provider_version_id = ?
                        WHERE version_id = (
                            SELECT target_version_id FROM upload_sessions
                            WHERE upload_id = ? AND owner_user_id = ?
                        ) AND owner_user_id = ?
                        """, completedVersionId, uploadId, ownerUserId, ownerUserId);
            }
            enqueueJobIfAbsent("UPLOAD_VERIFICATION", "UPLOAD_SESSION", uploadId, "{\"reason\":\"MULTIPART_COMPLETE\"}", ts);
            return true;
        }));

        if (!queued) {
            throw new ApiException(HttpStatus.CONFLICT, "upload-state-conflict", "Upload State Conflict",
                    "Upload session changed state during completion.", "UPLOAD_STATE_CONFLICT");
        }
        return new CompleteResult(202, getSession(ownerUserId, uploadId));
    }

    // --- 7. Cancel (idempotent 204; schedules safe cleanup before quota release) ---

    public void cancel(UUID ownerUserId, UUID uploadId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");

        record CancelOutcome(boolean shouldCleanupNow) {
        }

        CancelOutcome outcome = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT session_state, target_file_id, target_version_id, declared_filename, fencing_token
                    FROM upload_sessions
                    WHERE upload_id = ? AND owner_user_id = ? AND upload_mode = 'MULTIPART'
                    FOR NO KEY UPDATE
                    """, uploadId, ownerUserId);
            if (rows.isEmpty()) {
                throw uploadNotFound();
            }
            Map<String, Object> r = rows.get(0);
            String state = (String) r.get("session_state");
            if ("CANCELLED".equals(state)) {
                return new CancelOutcome(false); // Idempotent 204.
            }
            if ("COMPLETED".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "upload-already-completed", "Upload Already Completed",
                        "A completed upload cannot be cancelled; delete the file instead.", "UPLOAD_STATE_CONFLICT");
            }
            if ("EXPIRED".equals(state) || "FAILED".equals(state)) {
                return new CancelOutcome(false);
            }

            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'CANCELLED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = NULL,
                        last_error_code = 'CANCELLED_BY_USER',
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND owner_user_id = ?
                    """, ts, uploadId, ownerUserId);

            enqueueJobIfAbsent("UPLOAD_EXPIRY", "UPLOAD_SESSION", uploadId, "{\"reason\":\"USER_CANCEL\"}", ts);
            activityService.recordMultipartEvent(
                    ownerUserId, (UUID) r.get("target_file_id"), (UUID) r.get("target_version_id"),
                    uploadId, (String) r.get("declared_filename"),
                    ActivityEventType.MULTIPART_UPLOAD_CANCELLED, null, null, "CANCELLED_BY_USER");
            return new CancelOutcome(true);
        });

        if (outcome != null && outcome.shouldCleanupNow()) {
            // Try immediate cleanup outside any DB tx; if SeaweedFS fails, durable UPLOAD_EXPIRY retries safely.
            try {
                cleanupTerminalSessionNow(uploadId);
            } catch (RuntimeException ex) {
                log.warn("Immediate cancel cleanup deferred to worker (uploadId={}, ex={})",
                        uploadId, ex.getClass().getSimpleName());
            }
        }
    }

    /**
     * Aborts incomplete multipart parts and/or checks & removes any assembled object safely (RD-05)
     * before releasing held quota EXACTLY ONCE. Never infers an assembled object is absent solely
     * because {@code abortMultipart} returned {@code NoSuchUpload}!
     */
    public boolean cleanupTerminalSessionNow(UUID uploadId) {
        MultipartStoragePort mpStorage = multipartStorageProvider.getIfAvailable();
        ObjectStoragePort objStorage = objectStorageProvider.getIfAvailable();
        if (mpStorage == null || objStorage == null) {
            return false;
        }

        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT owner_user_id, target_file_id, target_version_id, object_key, provider_upload_id,
                       duplicate_policy, session_state, last_error_code
                FROM upload_sessions
                WHERE upload_id = ? AND upload_mode = 'MULTIPART'
                """, uploadId);
        if (rows.isEmpty()) {
            return true;
        }
        Map<String, Object> r = rows.get(0);
        String state = (String) r.get("session_state");
        if (!"CANCELLED".equals(state) && !"EXPIRED".equals(state) && !"FAILED".equals(state)) {
            return false;
        }

        String objectKey = (String) r.get("object_key");
        String providerUploadId = (String) r.get("provider_upload_id");
        UUID ownerId = (UUID) r.get("owner_user_id");
        UUID fileId = (UUID) r.get("target_file_id");
        UUID versionId = (UUID) r.get("target_version_id");
        boolean isReplacement = "NEW_VERSION".equals(r.get("duplicate_policy")) && fileId != null;

        // Step 1: abort incomplete provider multipart session (if we have an ID).
        boolean abortConfirmed = true;
        if (providerUploadId != null && !providerUploadId.isBlank()) {
            StorageResult<Void> abortRes = mpStorage.abortMultipart(objectKey, providerUploadId);
            abortConfirmed = abortRes.isQuotaReleaseSafe();
        }
        if (!abortConfirmed) {
            return false;
        }

        // Step 2: NEVER assume assembled object is absent just because multipart ID is gone!
        // Always DELETE + confirm via GET if delete outcome is ambiguous (RD-05).
        StorageResult<Void> delRes = objStorage.deleteObject(objectKey);
        boolean objectClean = delRes.isQuotaReleaseSafe();
        if (!objectClean && delRes.outcome() == StorageOutcome.UNKNOWN_OUTCOME) {
            StorageResult<?> getCheck = objStorage.getObject(objectKey);
            if (getCheck.isSuccess()) {
                try (var ignored = (AutoCloseable) getCheck.value()) {
                } catch (Exception ignored) {
                }
                return false;
            }
            objectClean = getCheck.outcome() == StorageOutcome.CONFIRMED_ABSENT;
        }
        if (!objectClean) {
            return false;
        }

        // Step 3: atomically release HELD reservation (if still held) and mark pending file/version failed.
        tx.executeWithoutResult(status -> {
            quotaService.releaseUploadReservationIfHeld(ownerId, uploadId);
            if (fileId != null && versionId != null) {
                // Only mark failed if version is still PENDING (never touch an already ACTIVE version!).
                Long pendingCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM file_versions WHERE version_id = ? AND version_state = 'PENDING'",
                        Long.class, versionId);
                if (pendingCount != null && pendingCount == 1L) {
                    String err = Objects.toString(r.get("last_error_code"), state);
                    if (isReplacement) {
                        fileLifecycleService.markReplacementVersionFailed(ownerId, fileId, versionId, false, err);
                    } else {
                        Long filePending = jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM files WHERE file_id = ? AND file_state = 'PENDING_CREATION'",
                                Long.class, fileId);
                        if (filePending != null && filePending == 1L) {
                            fileLifecycleService.markUploadFailed(ownerId, fileId, versionId, false, err);
                        } else {
                            fileLifecycleService.markReplacementVersionFailed(ownerId, fileId, versionId, false, err);
                        }
                    }
                }
            }
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'SUCCEEDED', lease_expires_at = NULL, last_error = NULL, updated_at = ?
                    WHERE job_type = 'UPLOAD_EXPIRY' AND target_type = 'UPLOAD_SESSION'
                      AND target_id = ? AND job_state IN ('PENDING', 'CLAIMED')
                    """, ts, uploadId);
        });
        return true;
    }

    // --- Helper methods ---

    void enqueueJobIfAbsent(String jobType, String targetType, UUID targetId, String payloadJson, Timestamp ts) {
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?::jsonb, 'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                ON CONFLICT (job_type, target_type, target_id)
                WHERE job_state IN ('PENDING', 'CLAIMED')
                DO NOTHING
                """, UUID.randomUUID(), jobType, targetType, targetId, payloadJson, ts, ts, ts);
    }

    private void lockUserQuotaRow(UUID userId) {
        jdbcTemplate.query(
                "SELECT user_id FROM storage_quotas WHERE user_id = ? FOR NO KEY UPDATE",
                rs -> null, userId);
    }

    private long countActiveSessions(UUID ownerUserId) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM upload_sessions
                WHERE owner_user_id = ?
                  AND collaborative_upload = FALSE
                  AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                """, Long.class, ownerUserId);
        return count != null ? count : 0L;
    }

    private long countActiveCollaborativeSessions(UUID actorUserId) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM upload_sessions
                WHERE actor_user_id = ?
                  AND collaborative_upload = TRUE
                  AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                """, Long.class, actorUserId);
        return count != null ? count : 0L;
    }

    private void failBeforeUploadIdTx(UUID ownerId, UUID uploadId, UUID fileId, UUID versionId,
                                      boolean isReplacement, long fencingToken, String displayName,
                                      String reasonCode, boolean safeRelease) {
        try {
            tx.executeWithoutResult(status -> {
                Instant now = nowMicros();
                Timestamp ts = Timestamp.from(now);
                int updated = jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET session_state = 'FAILED', lease_expires_at = NULL,
                            last_error_code = ?, updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND owner_user_id = ? AND session_state = 'INITIATING' AND fencing_token = ?
                        """, reasonCode, ts, uploadId, ownerId, fencingToken);
                if (updated != 1) {
                    return;
                }
                if (isReplacement) {
                    fileLifecycleService.markReplacementVersionFailed(ownerId, fileId, versionId, !safeRelease, reasonCode);
                } else {
                    fileLifecycleService.markUploadFailed(ownerId, fileId, versionId, !safeRelease, reasonCode);
                }
                if (safeRelease) {
                    quotaService.releaseUploadReservationIfHeld(ownerId, uploadId);
                } else {
                    quotaService.holdReservationAsPendingCleanup(ownerId, uploadId);
                }
                activityService.recordMultipartEvent(
                        ownerId, fileId, versionId, uploadId, displayName,
                        ActivityEventType.MULTIPART_UPLOAD_FAILED, 0L, null, reasonCode);
            });
        } catch (RuntimeException ex) {
            log.warn("Failed to compensate multipart init failure (uploadId={})", uploadId);
        }
    }

    private void recordInitErrorKeepInitiating(UUID uploadId, String reasonCode) {
        try {
            jdbcTemplate.update("""
                    UPDATE upload_sessions SET last_error_code = ?, updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND session_state = 'INITIATING'
                    """, reasonCode, Timestamp.from(nowMicros()), uploadId);
        } catch (RuntimeException ignored) {
        }
    }

    private void revertCompletingToUploading(UUID ownerId, UUID uploadId, long fencingToken, String reasonCode) {
        try {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'UPLOADING', lease_expires_at = NULL,
                        last_error_code = ?, updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND owner_user_id = ?
                      AND session_state = 'COMPLETING' AND fencing_token = ?
                    """, reasonCode, ts, uploadId, ownerId, fencingToken);
        } catch (RuntimeException ignored) {
        }
    }

    private void recordLastErrorKeepState(UUID uploadId, long fencingToken, String reasonCode) {
        try {
            jdbcTemplate.update("""
                    UPDATE upload_sessions SET last_error_code = ?, updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ? AND fencing_token = ?
                    """, reasonCode, Timestamp.from(nowMicros()), uploadId, fencingToken);
        } catch (RuntimeException ignored) {
        }
    }

    private void incrementNetworkBytesBestEffort(UUID uploadId, long bytes) {
        try {
            jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET network_bytes_transferred = network_bytes_transferred + ?
                    WHERE upload_id = ?
                    """, bytes, uploadId);
        } catch (RuntimeException ignored) {
        }
    }

    private PartUploadResult buildPartResult(boolean idempotent, UUID uploadId, int partNumber,
                                             long sizeBytes, int totalParts) {
        Map<String, Object> stats = jdbcTemplate.queryForMap("""
                SELECT COALESCE(SUM(size_bytes), 0) AS vb, COUNT(*) AS cp
                FROM upload_parts
                WHERE upload_id = ? AND verification_state = 'VERIFIED'
                """, uploadId);
        return new PartUploadResult(
                idempotent,
                uploadId,
                partNumber,
                sizeBytes,
                "VERIFIED",
                ((Number) stats.get("vb")).longValue(),
                ((Number) stats.get("cp")).intValue(),
                totalParts);
    }

    private boolean inventoryMatchesManifest(List<MultipartPartInfo> providerParts,
                                             List<CompletedPartSpec> appManifest,
                                             long expectedSize,
                                             int partSize,
                                             int totalParts) {
        if (providerParts.size() != appManifest.size() || appManifest.size() != totalParts) {
            return false;
        }
        List<MultipartPartInfo> sorted = providerParts.stream()
                .sorted(Comparator.comparingInt(MultipartPartInfo::partNumber))
                .toList();
        for (int i = 0; i < totalParts; i++) {
            MultipartPartInfo pp = sorted.get(i);
            CompletedPartSpec mp = appManifest.get(i);
            long expectedLen = expectedPartSize(expectedSize, partSize, totalParts, i + 1);
            if (pp.partNumber() != mp.partNumber()
                    || pp.sizeBytes() != expectedLen
                    || !normalizeEtag(pp.eTag()).equals(normalizeEtag(mp.eTag()))) {
                return false;
            }
        }
        return true;
    }

    static long expectedPartSize(long totalBytes, int partSize, int totalParts, int partNumber) {
        if (partNumber < totalParts) {
            return partSize;
        }
        return totalBytes - (long) (totalParts - 1) * partSize;
    }

    static int computeTotalParts(long totalBytes, int partSize) {
        return (int) ((totalBytes + partSize - 1L) / partSize);
    }

    private int resolvePartSize(Integer requested) {
        if (requested == null) {
            return properties.defaultPartSizeBytes();
        }
        if (requested < MultipartUploadProperties.FIVE_MIB || requested > MultipartUploadProperties.MAX_PART_SIZE_BYTES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-size", "Invalid Part Size",
                    "partSizeBytes must be between 5 MiB and 32 MiB.", "INVALID_REQUEST");
        }
        return requested;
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

    private static DuplicatePolicy parsePolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            return DuplicatePolicy.KEEP_BOTH;
        }
        try {
            return DuplicatePolicy.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-duplicate-policy",
                    "Invalid Duplicate Policy",
                    "duplicatePolicy must be KEEP_BOTH, NEW_VERSION, or CANCEL.", "INVALID_REQUEST");
        }
    }

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank() || raw.trim().length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing-idempotency-key",
                    "Missing Idempotency Key",
                    "Idempotency-Key header (1-255 characters) is required.", "INVALID_REQUEST");
        }
        return raw.trim();
    }

    private static String validateRequiredSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing-checksum",
                    "Missing Expected SHA-256",
                    "expectedSha256 (64-character hex digest) is required for multipart uploads.", "VALIDATION_FAILED");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("^[0-9a-f]{64}$")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-checksum",
                    "Invalid SHA-256 Checksum",
                    "expectedSha256 must be a 64-character lowercase hexadecimal SHA-256 digest.", "VALIDATION_FAILED");
        }
        return normalized;
    }

    private static String parseOptionalSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("^[0-9a-f]{64}$")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-checksum",
                    "Invalid Part SHA-256 Checksum",
                    "X-Part-SHA256 must be a 64-character hexadecimal SHA-256 digest.", "VALIDATION_FAILED");
        }
        return normalized;
    }

    private static long parseExpectedPartSize(String raw, long expectedSize) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing-part-size",
                    "Missing Expected Part Size",
                    "X-Expected-Part-Size header is required.", "INVALID_REQUEST");
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-part-size",
                    "Invalid Expected Part Size",
                    "X-Expected-Part-Size must be a positive integer.", "INVALID_REQUEST");
        }
        if (parsed != expectedSize) {
            throw sizeMismatch("X-Expected-Part-Size (" + parsed + ") does not match expected part size (" + expectedSize + ").");
        }
        return parsed;
    }

    private static byte[] peekHeader(BufferedInputStream stream, int maxBytes) {
        stream.mark(maxBytes);
        byte[] buf = new byte[maxBytes];
        int total = 0;
        try {
            while (total < maxBytes) {
                int r = stream.read(buf, total, maxBytes - total);
                if (r == -1) {
                    break;
                }
                total += r;
            }
            stream.reset();
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "stream-read-error", "Stream Read Error",
                    "Failed to read uploaded part bytes.", "INVALID_REQUEST");
        }
        byte[] out = new byte[total];
        System.arraycopy(buf, 0, out, 0, total);
        return out;
    }

    private MultipartStoragePort requireMultipartStorage() {
        MultipartStoragePort port = multipartStorageProvider.getIfAvailable();
        if (port == null) {
            throw storageUnavailable();
        }
        return port;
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

    private static ApiException incompleteManifest(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "incomplete-manifest",
                "Incomplete Upload Manifest", detail, "INCOMPLETE_MANIFEST");
    }

    private static ApiException sizeMismatch(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch",
                "Size Mismatch", detail, "SIZE_MISMATCH");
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
