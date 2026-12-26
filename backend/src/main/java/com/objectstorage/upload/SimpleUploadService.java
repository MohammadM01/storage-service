package com.objectstorage.upload;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.ContentTypeValidator;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FileLifecycleService.FileUploadResponse;
import com.objectstorage.file.FileLifecycleService.PendingFileHandle;
import com.objectstorage.identity.AuthService;
import com.objectstorage.job.CleanupJobScheduler;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.scanning.ScanProperties;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Orchestrates bounded-memory streaming simple uploads ({@code 1 .. 100 MiB}) using two short
 * local database transactions separated by external object storage streaming I/O.
 *
 * No database transaction or JDBC connection is ever held during network bytes transfer.
 */
@Service
public class SimpleUploadService {

    private static final Logger log = LoggerFactory.getLogger(SimpleUploadService.class);

    static final long MAX_SIMPLE_UPLOAD_BYTES = 100L * 1024L * 1024L; // 100 MiB
    static final int HEADER_PEEK_BYTES = 8_192;
    static final long MAX_CONCURRENT_ACTIVE_UPLOADS = 3L;
    static final Duration SESSION_EXPIRY = Duration.ofHours(24);
    static final Duration LEASE_DURATION = Duration.ofMinutes(15);

    private static final Pattern HEX_SHA256 = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final String PG_UNIQUE_VIOLATION = "23505";
    private static final String UQ_ACTIVE_FILENAME_ROOT = "uq_files_active_owner_root_name";
    private static final String UQ_ACTIVE_FILENAME_FOLDER = "uq_files_active_owner_folder_name";
    private static final String UQ_IDEMPOTENCY = "uq_upload_sessions_owner_idempotency_key";

    private final UploadSessionRepository uploadSessionRepository;
    private final FileLifecycleService fileLifecycleService;
    private final QuotaService quotaService;
    private final AuthService authService;
    private final ActivityService activityService;
    private final CleanupJobScheduler cleanupJobScheduler;
    private final ScanProperties scanProperties;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final TransactionTemplate tx;
    private final Clock clock;
    private ObjectProvider<CollaborativeFinalizationGuard> collaborativeGuardProvider;
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    void setCollaborativeGuardProvider(ObjectProvider<CollaborativeFinalizationGuard> provider) {
        this.collaborativeGuardProvider = provider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJdbcTemplate(org.springframework.jdbc.core.JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    SimpleUploadService(UploadSessionRepository uploadSessionRepository,
                        FileLifecycleService fileLifecycleService,
                        QuotaService quotaService,
                        AuthService authService,
                        ActivityService activityService,
                        CleanupJobScheduler cleanupJobScheduler,
                        ScanProperties scanProperties,
                        ObjectProvider<ObjectStoragePort> storagePortProvider,
                        PlatformTransactionManager transactionManager,
                        Clock clock) {
        this.uploadSessionRepository = Objects.requireNonNull(uploadSessionRepository);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.authService = Objects.requireNonNull(authService);
        this.activityService = Objects.requireNonNull(activityService);
        this.cleanupJobScheduler = Objects.requireNonNull(cleanupJobScheduler);
        this.scanProperties = Objects.requireNonNull(scanProperties);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    public record UploadCommand(
            UUID ownerUserId,
            String rawFilenameHeader,
            String rawExpectedFileSize,
            long contentLengthHeader,
            String rawDuplicatePolicy,
            String rawIdempotencyKey,
            String rawExpectedSha256,
            String declaredContentType,
            InputStream bodyStream,
            UUID destinationFolderId,
            UUID actorUserId,
            boolean collaborativeUpload
    ) {
        public UploadCommand(
                UUID ownerUserId,
                String rawFilenameHeader,
                String rawExpectedFileSize,
                long contentLengthHeader,
                String rawDuplicatePolicy,
                String rawIdempotencyKey,
                String rawExpectedSha256,
                String declaredContentType,
                InputStream bodyStream,
                UUID destinationFolderId) {
            this(ownerUserId, rawFilenameHeader, rawExpectedFileSize, contentLengthHeader,
                    rawDuplicatePolicy, rawIdempotencyKey, rawExpectedSha256, declaredContentType,
                    bodyStream, destinationFolderId, null, false);
        }

        public UploadCommand(
                UUID ownerUserId,
                String rawFilenameHeader,
                String rawExpectedFileSize,
                long contentLengthHeader,
                String rawDuplicatePolicy,
                String rawIdempotencyKey,
                String rawExpectedSha256,
                String declaredContentType,
                InputStream bodyStream) {
            this(ownerUserId, rawFilenameHeader, rawExpectedFileSize, contentLengthHeader,
                    rawDuplicatePolicy, rawIdempotencyKey, rawExpectedSha256, declaredContentType,
                    bodyStream, null, null, false);
        }
    }

    public record UploadResult(boolean replayed, FileUploadResponse response, boolean quarantined) {
        public UploadResult(boolean replayed, FileUploadResponse response) {
            this(replayed, response, false);
        }
    }

    private record PreparedUpload(
            boolean replayed,
            FileUploadResponse replayResponse,
            UUID uploadId,
            UUID fileId,
            UUID versionId,
            String objectKey,
            long fencingToken,
            boolean isReplacement,
            UUID expectedActiveVersionId,
            long expectedLockVersion,
            UUID actorUserId,
            boolean collaborativeUpload,
            UUID destinationFolderId
    ) {
    }

    public UploadResult uploadNewVersion(UploadCommand cmd, UUID targetFileId, String ifMatchHeader) {
        Objects.requireNonNull(cmd, "cmd must not be null");
        Objects.requireNonNull(targetFileId, "targetFileId must not be null");
        return executeUpload(cmd, targetFileId, ifMatchHeader);
    }

    public UploadResult upload(UploadCommand cmd) {
        return executeUpload(cmd, null, null);
    }

    private UploadResult executeUpload(UploadCommand cmd, UUID explicitTargetFileId, String ifMatchHeader) {
        Objects.requireNonNull(cmd, "cmd must not be null");
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }

        // 1. Validate headers upfront before touching DB or reserving quota.
        long expectedSize = parseExpectedSize(cmd.rawExpectedFileSize());
        if (cmd.contentLengthHeader() >= 0L && cmd.contentLengthHeader() != expectedSize) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "content-length-mismatch",
                    "Content-Length Mismatch",
                    "Content-Length must match X-Expected-File-Size when provided.",
                    "CONTENT_LENGTH_MISMATCH");
        }
        String sanitizedFilename = FilenameSanitizer.decodeAndValidate(cmd.rawFilenameHeader());
        DuplicatePolicy requestedPolicy = explicitTargetFileId != null
                ? DuplicatePolicy.NEW_VERSION
                : parseDuplicatePolicy(cmd.rawDuplicatePolicy());
        String idempotencyKey = validateIdempotencyKey(cmd.rawIdempotencyKey());
        String expectedSha256Hex = parseOptionalSha256(cmd.rawExpectedSha256());

        String fingerprint = RequestFingerprint.compute(
                UploadMode.SIMPLE,
                explicitTargetFileId,
                sanitizedFilename,
                expectedSize,
                requestedPolicy,
                expectedSha256Hex);

        // 2. Peek bounded header (<= 8 KiB) for magic-byte & header-dimension validation without buffering the file.
        BufferedInputStream buffered = new BufferedInputStream(cmd.bodyStream(), HEADER_PEEK_BYTES);
        PeekValidation peekValidation = peekAndValidateContentType(
                buffered, sanitizedFilename, cmd.declaredContentType(), expectedSize);
        String validatedContentType = peekValidation.contentType();

        // 3. Tx #1: Auth check, idempotency check/replay, concurrency cap, pending records, quota reserve.
        PreparedUpload prepared;
        try {
            prepared = tx.execute(status -> prepareUploadTx(
                    cmd.ownerUserId(),
                    sanitizedFilename,
                    expectedSize,
                    validatedContentType,
                    expectedSha256Hex,
                    requestedPolicy,
                    explicitTargetFileId,
                    ifMatchHeader,
                    idempotencyKey,
                    fingerprint,
                    cmd.destinationFolderId(),
                    cmd.actorUserId(),
                    cmd.collaborativeUpload()));
        } catch (DataIntegrityViolationException ex) {
            if (isConstraint(ex, PG_UNIQUE_VIOLATION, UQ_IDEMPOTENCY)) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "upload-in-progress",
                        "Upload In Progress",
                        "An upload with this Idempotency-Key is already in progress.",
                        "UPLOAD_IN_PROGRESS");
            }
            if (isConstraint(ex, PG_UNIQUE_VIOLATION, UQ_ACTIVE_FILENAME_ROOT)
                    || isConstraint(ex, PG_UNIQUE_VIOLATION, UQ_ACTIVE_FILENAME_FOLDER)) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "duplicate-filename",
                        "Duplicate Filename",
                        "An active file with this name already exists.",
                        "DUPLICATE_FILENAME");
            }
            throw ex;
        }
        if (prepared == null) {
            throw new IllegalStateException("Upload preparation transaction returned null");
        }
        if (prepared.replayed()) {
            return new UploadResult(true, prepared.replayResponse());
        }

        // Record genuine upload attempt once (never on idempotent replay).
        long startNanos = System.nanoTime();
        activityService.recordEventBestEffort(
                cmd.ownerUserId(), prepared.fileId(), prepared.versionId(), prepared.uploadId(),
                sanitizedFilename, ActivityEventType.UPLOAD_ATTEMPT, expectedSize, null, null);

        // 4. External streaming I/O — STRICTLY outside any database transaction.
        boolean checkTextNulls = ContentTypeValidator.isTextFile(sanitizedFilename);
        NullByteDetectingInputStream textGuard = checkTextNulls
                ? new NullByteDetectingInputStream(new NonClosingInputStream(buffered))
                : null;
        LimitedDigestInputStream countingStream = new LimitedDigestInputStream(
                textGuard != null ? textGuard : new NonClosingInputStream(buffered), expectedSize);
        String expectedSha256Base64 = expectedSha256Hex != null
                ? Base64.getEncoder().encodeToString(HexFormat.of().parseHex(expectedSha256Hex))
                : null;

        StorageResult<PutReceipt> putResult;
        try {
            putResult = storage.putObject(
                    prepared.objectKey(),
                    countingStream,
                    expectedSize,
                    validatedContentType,
                    expectedSha256Base64);
        } catch (RuntimeException ex) {
            log.warn("Unexpected runtime error during object upload (uploadId={}, type={})",
                    prepared.uploadId(), ex.getClass().getSimpleName());
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "STORAGE_RUNTIME_ERROR");
            throw storageUnavailable();
        }

        if (!putResult.isSuccess()) {
            boolean requiresCleanup = requiresCleanupOnFailure(putResult.outcome());
            String code = "PUT_" + putResult.outcome().name();
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), requiresCleanup, code);
            throw mapPutFailure(putResult.outcome());
        }

        // Check actual streamed byte count and guard against trailing extra bytes (chunked encoding).
        if (countingStream.bytesRead() != expectedSize) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "SIZE_MISMATCH");
            throw sizeMismatch("Uploaded byte count did not match X-Expected-File-Size.");
        }
        try {
            if (buffered.read() != -1) {
                compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                        elapsedMs(startNanos), true, "OVERSIZED_BODY");
                if (expectedSize >= MAX_SIMPLE_UPLOAD_BYTES) {
                    throw new ApiException(
                            HttpStatus.PAYLOAD_TOO_LARGE,
                            "payload-too-large",
                            "File Too Large",
                            "Uploaded content exceeds the maximum simple upload size of 100 MiB.",
                            "PAYLOAD_TOO_LARGE");
                }
                throw sizeMismatch("Uploaded content exceeded X-Expected-File-Size.");
            }
        } catch (IOException ex) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "STREAM_READ_ERROR");
            throw sizeMismatch("Failed while confirming end of uploaded stream.");
        }

        String actualSha256Hex = countingStream.sha256Hex();
        if (expectedSha256Hex != null && !expectedSha256Hex.equals(actualSha256Hex)) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "CHECKSUM_MISMATCH");
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "checksum-mismatch",
                    "Checksum Mismatch",
                    "Uploaded content SHA-256 digest does not match X-Content-SHA256.",
                    "CHECKSUM_MISMATCH");
        }

        // 4b. Inline text binary check (zero extra S3 read-back) & bounded deep stream validation
        //     (OOXML archives / JPEGs whose SOF marker lies past the 8 KiB peek buffer) before activation.
        if (textGuard != null && textGuard.foundNullByte()) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "UNSUPPORTED_MEDIA_TYPE");
            throw new ApiException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "unsupported-media-type",
                    "Unsupported File Type",
                    "Binary content is not allowed inside text or CSV files.",
                    "UNSUPPORTED_MEDIA_TYPE");
        }
        if (peekValidation.requiresDeepStreamValidation()) {
            validateUploadedObjectDeep(storage, cmd.ownerUserId(), prepared, sanitizedFilename,
                    countingStream.bytesRead(), startNanos);
        }

        // 5. Tx #2: Activate file + version, convert reservation HELD -> CONVERTED, complete session,
        //           and record UPLOAD_SUCCEEDED atomically (unique partial index prevents duplicates).
        long durationMs = elapsedMs(startNanos);
        try {
        FileUploadResponse response = tx.execute(status -> finalizeUploadTx(
                cmd.ownerUserId(),
                prepared,
                actualSha256Hex,
                putResult.value() != null ? putResult.value().versionId() : null,
                countingStream.bytesRead(),
                durationMs));
            return new UploadResult(false, response, scanProperties.enabled());
        } catch (DataIntegrityViolationException ex) {
            if (isConstraint(ex, PG_UNIQUE_VIOLATION, UQ_ACTIVE_FILENAME_ROOT)
                    || isConstraint(ex, PG_UNIQUE_VIOLATION, UQ_ACTIVE_FILENAME_FOLDER)) {
                compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                        elapsedMs(startNanos), true, "FILENAME_RACE_CONFLICT");
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "duplicate-filename",
                        "Duplicate Filename",
                        "An active file with this name already exists.",
                        "DUPLICATE_FILENAME");
            }
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "FINALIZE_DB_INTEGRITY");
            throw ex;
        } catch (ApiException ex) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, ex.getErrorCode());
            throw ex;
        } catch (RuntimeException ex) {
            compensateFailure(cmd.ownerUserId(), prepared, sanitizedFilename, countingStream.bytesRead(),
                    elapsedMs(startNanos), true, "FINALIZE_UNEXPECTED_ERROR");
            throw ex;
        }
    }

    private PreparedUpload prepareUploadTx(UUID ownerUserId,
                                           String sanitizedFilename,
                                           long expectedSize,
                                           String validatedContentType,
                                           String expectedSha256Hex,
                                           DuplicatePolicy requestedPolicy,
                                           UUID explicitTargetFileId,
                                           String ifMatchHeader,
                                           String idempotencyKey,
                                           String fingerprint,
                                           UUID destinationFolderId,
                                           UUID actorUserId,
                                           boolean collaborativeUpload) {
        if (!authService.isUserActive(ownerUserId)) {
            throw accountDisabled();
        }
        if (collaborativeUpload && (actorUserId == null || !authService.isUserActive(actorUserId))) {
            throw accountDisabled();
        }

        // Scope collaborative idempotency keys by actor so two editors never collide on the same key.
        String effectiveIdemKey = collaborativeUpload && actorUserId != null
                ? "collab:" + actorUserId + ":" + idempotencyKey
                : idempotencyKey;

        var existingOpt = uploadSessionRepository.findByOwnerUserIdAndIdempotencyKey(ownerUserId, effectiveIdemKey);
        if (existingOpt.isPresent()) {
            UploadSessionEntity existing = existingOpt.get();
            if (!existing.getRequestFingerprint().equals(fingerprint)) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "idempotency-conflict",
                        "Idempotency Key Conflict",
                        "This Idempotency-Key was already used with different request metadata.",
                        "IDEMPOTENCY_CONFLICT");
            }
            if (existing.getSessionState() == UploadSessionState.COMPLETED) {
                FileUploadResponse replay = fileLifecycleService.getCompletedUploadResult(
                        ownerUserId, existing.getTargetFileId(), existing.getTargetVersionId());
                return new PreparedUpload(true, replay, existing.getUploadId(),
                        existing.getTargetFileId(), existing.getTargetVersionId(), null,
                        existing.getFencingToken(), false, null, 0L, actorUserId, collaborativeUpload, destinationFolderId);
            }
            if (isInProgress(existing.getSessionState())) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "upload-in-progress",
                        "Upload In Progress",
                        "An upload with this Idempotency-Key is already in progress.",
                        "UPLOAD_IN_PROGRESS");
            }
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "idempotency-key-exhausted",
                    "Idempotency Key Already Terminated",
                    "The previous upload for this Idempotency-Key has ended. Use a new Idempotency-Key.",
                    "IDEMPOTENCY_KEY_EXHAUSTED");
        }

        if (collaborativeUpload && actorUserId != null && jdbcTemplate != null) {
            Long actorActive = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM upload_sessions
                    WHERE actor_user_id = ? AND collaborative_upload = TRUE
                      AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                    """, Long.class, actorUserId);
            if (actorActive != null && actorActive >= MAX_CONCURRENT_ACTIVE_UPLOADS) {
                throw new ApiException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "concurrent-upload-limit",
                        "Too Many Active Uploads",
                        "Maximum concurrent active uploads reached. Please wait for an upload to finish.",
                        "CONCURRENT_UPLOAD_LIMIT");
            }
        } else if (uploadSessionRepository.countActiveByOwnerUserId(ownerUserId) >= MAX_CONCURRENT_ACTIVE_UPLOADS) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "concurrent-upload-limit",
                    "Too Many Active Uploads",
                    "Maximum concurrent active uploads reached. Please wait for an upload to finish.",
                    "CONCURRENT_UPLOAD_LIMIT");
        }

        UUID resolvedTargetFileId = explicitTargetFileId;
        if (resolvedTargetFileId == null && requestedPolicy == DuplicatePolicy.NEW_VERSION) {
            resolvedTargetFileId = fileLifecycleService
                    .findActiveFileIdByNameIgnoreCase(ownerUserId, sanitizedFilename)
                    .orElse(null);
        }

        Instant now = nowMicros();
        if (resolvedTargetFileId != null) {
            var handle = fileLifecycleService.prepareNewVersion(
                    ownerUserId, resolvedTargetFileId, sanitizedFilename,
                    expectedSize, validatedContentType, expectedSha256Hex, ifMatchHeader);
            UploadSessionEntity session = UploadSessionEntity.startSimpleUpload(
                    ownerUserId,
                    handle.fileId(),
                    handle.versionId(),
                    handle.objectKey(),
                    expectedSize,
                    expectedSha256Hex,
                    DuplicatePolicy.NEW_VERSION,
                    sanitizedFilename,
                    effectiveIdemKey,
                    fingerprint,
                    now,
                    now.plus(LEASE_DURATION),
                    now.plus(SESSION_EXPIRY));
            if (collaborativeUpload && actorUserId != null) {
                session.markCollaborative(actorUserId, destinationFolderId);
            } else if (destinationFolderId != null) {
                session.setDestinationFolderId(destinationFolderId);
            }
            session = uploadSessionRepository.saveAndFlush(session);
            reserveQuotaWithPrivacy(ownerUserId, session.getUploadId(), expectedSize, collaborativeUpload);
            return new PreparedUpload(
                    false, null, session.getUploadId(), handle.fileId(), handle.versionId(),
                    handle.objectKey(), session.getFencingToken(), true,
                    handle.expectedActiveVersionId(), handle.expectedLockVersion(),
                    actorUserId, collaborativeUpload, destinationFolderId);
        }

        // Creating a brand-new logical file (KEEP_BOTH, CANCEL, or NEW_VERSION when no active match exists).
        DuplicatePolicy effectiveCreatePolicy =
                requestedPolicy == DuplicatePolicy.NEW_VERSION ? DuplicatePolicy.KEEP_BOTH : requestedPolicy;
        String resolvedName = fileLifecycleService.resolveDisplayName(
                ownerUserId, destinationFolderId, sanitizedFilename, effectiveCreatePolicy == DuplicatePolicy.KEEP_BOTH);
        PendingFileHandle pending = fileLifecycleService.createPendingFileAndVersion(
                ownerUserId, destinationFolderId, resolvedName, expectedSize, validatedContentType, expectedSha256Hex);

        UploadSessionEntity session = UploadSessionEntity.startSimpleUpload(
                ownerUserId,
                pending.fileId(),
                pending.versionId(),
                pending.objectKey(),
                expectedSize,
                expectedSha256Hex,
                effectiveCreatePolicy,
                sanitizedFilename,
                effectiveIdemKey,
                fingerprint,
                now,
                now.plus(LEASE_DURATION),
                now.plus(SESSION_EXPIRY));
        if (collaborativeUpload && actorUserId != null) {
            session.markCollaborative(actorUserId, destinationFolderId);
        } else if (destinationFolderId != null) {
            session.setDestinationFolderId(destinationFolderId);
        }
        // Flush parent upload_sessions row BEFORE quota_reservations child FK insert.
        session = uploadSessionRepository.saveAndFlush(session);
        reserveQuotaWithPrivacy(ownerUserId, session.getUploadId(), expectedSize, collaborativeUpload);

        return new PreparedUpload(
                false, null, session.getUploadId(), pending.fileId(), pending.versionId(),
                pending.objectKey(), session.getFencingToken(), false, null, 0L,
                actorUserId, collaborativeUpload, destinationFolderId);
    }

    private void reserveQuotaWithPrivacy(UUID ownerUserId, UUID uploadId, long expectedSize, boolean collaborative) {
        try {
            quotaService.reserveForUpload(ownerUserId, uploadId, expectedSize);
        } catch (ApiException ex) {
            if (collaborative && "QUOTA_EXCEEDED".equals(ex.getErrorCode())) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "shared-storage-full",
                        "Shared Workspace Full",
                        "The shared workspace does not have enough available storage.",
                        "SHARED_STORAGE_FULL");
            }
            throw ex;
        }
    }

    private FileUploadResponse finalizeUploadTx(UUID ownerUserId,
                                                PreparedUpload prepared,
                                                String actualSha256Hex,
                                                String providerVersionId,
                                                long bytesTransferred,
                                                long durationMs) {
        if (!authService.isUserActive(ownerUserId)) {
            throw accountDisabled();
        }
        UploadSessionEntity session = uploadSessionRepository
                .findByUploadIdAndOwnerUserId(prepared.uploadId(), ownerUserId)
                .orElseThrow(() -> new IllegalStateException("Upload session missing during finalization"));
        if (session.getSessionState() != UploadSessionState.UPLOADING
                || session.getFencingToken() != prepared.fencingToken()) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "upload-state-conflict",
                    "Upload State Conflict",
                    "Upload ownership expired before finalization completed.",
                    "UPLOAD_STATE_CONFLICT");
        }

        if (prepared.collaborativeUpload()) {
            CollaborativeFinalizationGuard guard = collaborativeGuardProvider != null
                    ? collaborativeGuardProvider.getIfAvailable()
                    : null;
            boolean allowed = guard != null && guard.isAuthorizedToFinalize(
                    prepared.actorUserId(), ownerUserId, prepared.destinationFolderId(),
                    prepared.fileId(), prepared.isReplacement());
            if (!allowed) {
                if (guard != null) {
                    guard.onFinalizationRejected(prepared.actorUserId(), ownerUserId,
                            prepared.uploadId(), "SIMPLE_FINALIZE");
                }
                throw new ApiException(
                        HttpStatus.FORBIDDEN,
                        "shared-access-revoked",
                        "Shared Access Revoked",
                        "Your editor access to this shared resource is no longer active.",
                        "SHARED_ACCESS_REVOKED");
            }
        }

        if (scanProperties.enabled()) {
            Instant now = nowMicros();
            fileLifecycleService.recordProviderVersionId(ownerUserId, prepared.versionId(), providerVersionId);
            fileLifecycleService.recordScanQueued(ownerUserId, prepared.versionId(), actualSha256Hex, now);
            session.markPendingScan(prepared.fencingToken(), now);
            uploadSessionRepository.saveAndFlush(session);

            String payload = "{\"uploadId\":\"" + prepared.uploadId()
                    + "\",\"isReplacement\":" + prepared.isReplacement()
                    + (prepared.expectedActiveVersionId() != null
                    ? ",\"expectedActiveVersionId\":\"" + prepared.expectedActiveVersionId() + "\"" : "")
                    + (prepared.isReplacement()
                    ? ",\"expectedLockVersion\":" + prepared.expectedLockVersion() : "")
                    + ",\"verifiedSha256Hex\":\"" + actualSha256Hex + "\"}";
            cleanupJobScheduler.enqueueMalwareScanIfAbsent(prepared.versionId(), payload);

            var pendingResp = fileLifecycleService.getCompletedUploadResult(
                    ownerUserId, prepared.fileId(), prepared.versionId());
            activityService.recordEventBestEffort(
                    ownerUserId, pendingResp.fileId(), pendingResp.versionId(), prepared.uploadId(),
                    pendingResp.displayName(), ActivityEventType.FILE_SCAN_QUEUED, bytesTransferred, durationMs, null);
            return new FileUploadResponse(
                    pendingResp.fileId(), pendingResp.displayName(), pendingResp.versionId(),
                    pendingResp.versionNumber(), pendingResp.sizeBytes(), pendingResp.contentType(),
                    actualSha256Hex, pendingResp.lockVersion(), pendingResp.createdAt(), pendingResp.updatedAt());
        }

        if (prepared.isReplacement()) {
            var activation = fileLifecycleService.activateReplacementVersion(
                    ownerUserId,
                    prepared.fileId(),
                    prepared.versionId(),
                    actualSha256Hex,
                    prepared.expectedActiveVersionId(),
                    prepared.expectedLockVersion());
            fileLifecycleService.recordProviderVersionId(ownerUserId, prepared.versionId(), providerVersionId);
            fileLifecycleService.markScanSkipped(ownerUserId, prepared.versionId());
            quotaService.convertUploadReservationAndReplaceActive(
                    ownerUserId, prepared.uploadId(), activation.previousActiveBytes());
            if (activation.prunedBytes() > 0L) {
                quotaService.moveHistoricalToPendingCleanup(ownerUserId, activation.prunedBytes());
            }
            session.complete(prepared.fencingToken(), nowMicros());
            uploadSessionRepository.saveAndFlush(session);
            stampContributorAttribution(ownerUserId, prepared, true);
            var m = activation.metadata();
            activityService.recordUploadSucceeded(
                    ownerUserId, m.fileId(), m.versionId(), prepared.uploadId(),
                    m.displayName(), bytesTransferred, durationMs);
            activityService.recordVersionUploaded(
                    ownerUserId, m.fileId(), m.versionId(), prepared.uploadId(),
                    m.displayName(), bytesTransferred, durationMs);
            return new FileUploadResponse(
                    m.fileId(), m.displayName(), m.versionId(), m.versionNumber(),
                    m.sizeBytes(), m.contentType(), m.sha256(), m.lockVersion(),
                    m.createdAt(), m.updatedAt());
        }

        FileUploadResponse response = fileLifecycleService.finalizeSimpleUpload(
                ownerUserId, prepared.fileId(), prepared.versionId(), actualSha256Hex);
        fileLifecycleService.recordProviderVersionId(ownerUserId, prepared.versionId(), providerVersionId);
        fileLifecycleService.markScanSkipped(ownerUserId, prepared.versionId());
        quotaService.convertUploadReservationToActive(ownerUserId, prepared.uploadId());
        session.complete(prepared.fencingToken(), nowMicros());
        uploadSessionRepository.saveAndFlush(session);
        stampContributorAttribution(ownerUserId, prepared, false);
        activityService.recordUploadSucceeded(
                ownerUserId, response.fileId(), response.versionId(), prepared.uploadId(),
                response.displayName(), bytesTransferred, durationMs);
        return response;
    }

    private void stampContributorAttribution(UUID ownerUserId, PreparedUpload prepared, boolean isReplacement) {
        if (!prepared.collaborativeUpload() || prepared.actorUserId() == null || jdbcTemplate == null) {
            return;
        }
        if (isReplacement) {
            jdbcTemplate.update(
                    "UPDATE files SET last_modified_by_user_id = ? WHERE file_id = ? AND owner_user_id = ?",
                    prepared.actorUserId(), prepared.fileId(), ownerUserId);
        } else {
            jdbcTemplate.update(
                    "UPDATE files SET created_by_user_id = COALESCE(created_by_user_id, ?), last_modified_by_user_id = ? WHERE file_id = ? AND owner_user_id = ?",
                    prepared.actorUserId(), prepared.actorUserId(), prepared.fileId(), ownerUserId);
        }
        jdbcTemplate.update(
                "UPDATE file_versions SET uploaded_by_user_id = COALESCE(uploaded_by_user_id, ?) WHERE version_id = ? AND owner_user_id = ?",
                prepared.actorUserId(), prepared.versionId(), ownerUserId);
    }

    private void compensateFailure(UUID ownerUserId,
                                   PreparedUpload prepared,
                                   String displayName,
                                   long bytesRead,
                                   long durationMs,
                                   boolean requiresPhysicalCleanup,
                                   String reasonCode) {
        try {
            tx.executeWithoutResult(status -> {
                var opt = uploadSessionRepository.findByUploadIdAndOwnerUserId(prepared.uploadId(), ownerUserId);
                if (opt.isEmpty() || opt.get().getSessionState() != UploadSessionState.UPLOADING) {
                    return;
                }
                UploadSessionEntity session = opt.get();
                session.markFailed(prepared.fencingToken(), nowMicros());
                uploadSessionRepository.saveAndFlush(session);

                if (prepared.isReplacement()) {
                    fileLifecycleService.markReplacementVersionFailed(
                            ownerUserId, prepared.fileId(), prepared.versionId(), requiresPhysicalCleanup, reasonCode);
                } else {
                    fileLifecycleService.markUploadFailed(
                            ownerUserId, prepared.fileId(), prepared.versionId(), requiresPhysicalCleanup, reasonCode);
                }
                if (requiresPhysicalCleanup) {
                    quotaService.holdReservationAsPendingCleanup(ownerUserId, prepared.uploadId());
                } else {
                    quotaService.releaseUploadReservationIfHeld(ownerUserId, prepared.uploadId());
                }
            });
        } catch (RuntimeException ex) {
            log.error("Failed to compensate upload failure (uploadId={}, requiresCleanup={}, type={})",
                    prepared.uploadId(), requiresPhysicalCleanup, ex.getClass().getSimpleName());
        } finally {
            activityService.recordEventBestEffort(
                    ownerUserId, prepared.fileId(), prepared.versionId(), prepared.uploadId(),
                    displayName, ActivityEventType.UPLOAD_FAILED, bytesRead, durationMs, reasonCode);
        }
    }

    private void validateUploadedObjectDeep(ObjectStoragePort storage,
                                            UUID ownerUserId,
                                            PreparedUpload prepared,
                                            String sanitizedFilename,
                                            long bytesRead,
                                            long startNanos) {
        var getRes = storage.getObject(prepared.objectKey());
        if (!getRes.isSuccess()) {
            compensateFailure(ownerUserId, prepared, sanitizedFilename, bytesRead,
                    elapsedMs(startNanos), true, "VALIDATION_READ_FAILED");
            throw storageUnavailable();
        }
        try (var handle = getRes.value();
             var in = handle.inputStream()) {
            ContentTypeValidator.validateStreamContent(sanitizedFilename, in, false);
        } catch (ApiException ex) {
            compensateFailure(ownerUserId, prepared, sanitizedFilename, bytesRead,
                    elapsedMs(startNanos), true, ex.getErrorCode());
            throw ex;
        } catch (Exception ex) {
            log.warn("Deep content validation read error (uploadId={}, type={})",
                    prepared.uploadId(), ex.getClass().getSimpleName());
            compensateFailure(ownerUserId, prepared, sanitizedFilename, bytesRead,
                    elapsedMs(startNanos), true, "VALIDATION_READ_ERROR");
            throw storageUnavailable();
        }
    }

    private record PeekValidation(String contentType, boolean requiresDeepStreamValidation) {
    }

    private static final class NullByteDetectingInputStream extends FilterInputStream {
        private boolean foundNull;

        NullByteDetectingInputStream(InputStream in) {
            super(in);
        }

        boolean foundNullByte() {
            return foundNull;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b == 0) {
                foundNull = true;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0 && !foundNull) {
                for (int i = off; i < off + n; i++) {
                    if (b[i] == 0) {
                        foundNull = true;
                        break;
                    }
                }
            }
            return n;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static PeekValidation peekAndValidateContentType(BufferedInputStream buffered,
                                                             String sanitizedFilename,
                                                             String declaredContentType,
                                                             long expectedSize) {
        int toRead = (int) Math.min(HEADER_PEEK_BYTES, expectedSize);
        byte[] header = new byte[toRead];
        int total = 0;
        buffered.mark(HEADER_PEEK_BYTES);
        try {
            while (total < toRead) {
                int n = buffered.read(header, total, toRead - total);
                if (n == -1) {
                    break;
                }
                total += n;
            }
            buffered.reset();
        } catch (IOException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "stream-read-error",
                    "Upload Stream Error",
                    "Could not read upload content stream.",
                    "STREAM_READ_ERROR");
        }
        if (total <= 0) {
            throw sizeMismatch("Uploaded content is smaller than X-Expected-File-Size.");
        }
        String validatedMime = ContentTypeValidator.validate(sanitizedFilename, declaredContentType, header, total);
        String ext = FilenameSanitizer.extensionOf(sanitizedFilename);
        boolean deepNeeded = "docx".equals(ext) || "xlsx".equals(ext) || "pptx".equals(ext)
                || (("jpg".equals(ext) || "jpeg".equals(ext))
                && !com.objectstorage.common.validation.ImageDimensionValidator.validateHeaderIfPresent(ext, header, total));
        return new PeekValidation(validatedMime, deepNeeded);
    }

    private static boolean requiresCleanupOnFailure(StorageOutcome outcome) {
        return switch (outcome) {
            case ACCESS_DENIED, MISSING_BUCKET, PERMANENT_CONFIG_ERROR, CONFIRMED_ABSENT -> false;
            default -> true; // TRANSIENT_FAILURE, UNKNOWN_OUTCOME, INTEGRITY_MISMATCH stay held conservatively.
        };
    }

    private static ApiException mapPutFailure(StorageOutcome outcome) {
        return switch (outcome) {
            case INTEGRITY_MISMATCH -> new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "checksum-mismatch",
                    "Checksum Mismatch",
                    "Object storage rejected the uploaded content checksum.",
                    "CHECKSUM_MISMATCH");
            default -> storageUnavailable();
        };
    }

    private static boolean isInProgress(UploadSessionState state) {
        return state == UploadSessionState.INITIATING
                || state == UploadSessionState.UPLOADING
                || state == UploadSessionState.COMPLETING
                || state == UploadSessionState.PENDING_VERIFICATION
                || state == UploadSessionState.PENDING_SCAN;
    }

    private static long parseExpectedSize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "missing-expected-file-size",
                    "Missing Expected File Size",
                    "X-Expected-File-Size header is required.",
                    "INVALID_FILE_SIZE");
        }
        long size;
        try {
            size = Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-file-size",
                    "Invalid Expected File Size",
                    "X-Expected-File-Size must be a positive integer.",
                    "INVALID_FILE_SIZE");
        }
        if (size <= 0L) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-file-size",
                    "Invalid Expected File Size",
                    "X-Expected-File-Size must be greater than zero.",
                    "INVALID_FILE_SIZE");
        }
        if (size > MAX_SIMPLE_UPLOAD_BYTES) {
            throw new ApiException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "payload-too-large",
                    "File Too Large",
                    "Simple uploads cannot exceed 100 MiB (104857600 bytes).",
                    "PAYLOAD_TOO_LARGE");
        }
        return size;
    }

    private static DuplicatePolicy parseDuplicatePolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-duplicate-policy",
                    "Invalid Duplicate Policy",
                    "X-Duplicate-Policy must be KEEP_BOTH, NEW_VERSION, or CANCEL.",
                    "INVALID_DUPLICATE_POLICY");
        }
        try {
            return DuplicatePolicy.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-duplicate-policy",
                    "Invalid Duplicate Policy",
                    "X-Duplicate-Policy must be KEEP_BOTH, NEW_VERSION, or CANCEL.",
                    "INVALID_DUPLICATE_POLICY");
        }
    }

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-idempotency-key",
                    "Invalid Idempotency Key",
                    "Idempotency-Key header is required.",
                    "INVALID_IDEMPOTENCY_KEY");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 255) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-idempotency-key",
                    "Invalid Idempotency Key",
                    "Idempotency-Key must not exceed 255 characters.",
                    "INVALID_IDEMPOTENCY_KEY");
        }
        return trimmed;
    }

    private static String parseOptionalSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!HEX_SHA256.matcher(trimmed).matches()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-checksum-format",
                    "Invalid Checksum Format",
                    "X-Content-SHA256 must be a 64-character hexadecimal SHA-256 digest.",
                    "INVALID_CHECKSUM_FORMAT");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static boolean isConstraint(Throwable ex, String sqlState, String constraintName) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof ConstraintViolationException cve
                    && sqlState.equals(cve.getSQLState())
                    && constraintName.equals(cve.getConstraintName())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException sizeMismatch(String detail) {
        return new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "size-mismatch", "File Size Mismatch", detail, "SIZE_MISMATCH");
    }

    private static ApiException accountDisabled() {
        return new ApiException(
                HttpStatus.FORBIDDEN, "account-disabled", "Account Disabled",
                "This account is not active.", "ACCOUNT_DISABLED");
    }

    private static ApiException storageUnavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again later.", "STORAGE_UNAVAILABLE");
    }

    /** Prevents AWS SDK from closing the underlying BufferedInputStream before trailing-byte check. */
    private static final class NonClosingInputStream extends FilterInputStream {
        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
            // Intentionally no-op; caller/Servlet owns request stream lifecycle.
        }
    }
}
