package com.objectstorage.upload;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.ContentTypeValidator;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.identity.AuthService;
import com.objectstorage.job.CleanupJobScheduler;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanProperties;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Durable background worker executing bounded-memory full-file SHA-256 verification on
 * assembled multipart objects before exposing them for download or sharing.
 *
 * Multipart ETags are NEVER treated as SHA-256 digests.
 */
@Component
public class MultipartVerificationWorker {

    private static final Logger log = LoggerFactory.getLogger(MultipartVerificationWorker.class);
    private static final int READ_BUFFER_BYTES = 64 * 1024;
    private static final int SNIFF_BYTES = 8 * 1024;

    static final String STORAGE_CAP_EXCEEDED = "STORAGE_CAP_EXCEEDED";
    static final Duration STORAGE_CAP_MAX_RETENTION = Duration.ofHours(48);

    private final JdbcTemplate jdbcTemplate;
    private final AuthService authService;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final ActivityService activityService;
    private final CleanupJobScheduler cleanupJobScheduler;
    private final ScanProperties scanProperties;
    private final ObjectProvider<ObjectStoragePort> objectStorageProvider;
    private final MultipartUploadProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private ObjectProvider<CollaborativeFinalizationGuard> collaborativeGuardProvider;
    private ObjectProvider<VerifiedObjectSpool> verifiedObjectSpoolProvider;
    private ObjectProvider<MalwareScanWorker> malwareScanWorkerProvider;
    private ObjectProvider<MalwareScanner> malwareScannerProvider;

    @org.springframework.beans.factory.annotation.Autowired
    void setCollaborativeGuardProvider(ObjectProvider<CollaborativeFinalizationGuard> provider) {
        this.collaborativeGuardProvider = provider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setVerifiedObjectSpoolProvider(ObjectProvider<VerifiedObjectSpool> provider) {
        this.verifiedObjectSpoolProvider = provider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMalwareScanWorkerProvider(ObjectProvider<MalwareScanWorker> provider) {
        this.malwareScanWorkerProvider = provider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMalwareScannerProvider(ObjectProvider<MalwareScanner> provider) {
        this.malwareScannerProvider = provider;
    }

    MultipartVerificationWorker(JdbcTemplate jdbcTemplate,
                                AuthService authService,
                                QuotaService quotaService,
                                FileLifecycleService fileLifecycleService,
                                ActivityService activityService,
                                CleanupJobScheduler cleanupJobScheduler,
                                ScanProperties scanProperties,
                                ObjectProvider<ObjectStoragePort> objectStorageProvider,
                                MultipartUploadProperties properties,
                                PlatformTransactionManager transactionManager,
                                Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.authService = Objects.requireNonNull(authService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.activityService = Objects.requireNonNull(activityService);
        this.cleanupJobScheduler = Objects.requireNonNull(cleanupJobScheduler);
        this.scanProperties = Objects.requireNonNull(scanProperties);
        this.objectStorageProvider = Objects.requireNonNull(objectStorageProvider);
        this.properties = Objects.requireNonNull(properties);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    public record VerificationSummary(int claimed, int completed, int failed, int retried) {
    }

    record ClaimedVerification(
            UUID jobId,
            long jobToken,
            int attempts,
            int maxAttempts,
            UUID uploadId,
            UUID ownerUserId,
            UUID fileId,
            UUID versionId,
            String objectKey,
            String displayName,
            String declaredContentType,
            long expectedSizeBytes,
            String expectedSha256Hex,
            String duplicatePolicy,
            UUID expectedActiveVersionId,
            Long expectedLockVersion,
            long sessionCreatedAtEpochMs,
            long sessionFencingToken,
            UUID actorUserId,
            boolean collaborativeUpload,
            UUID destinationFolderId
    ) {
        ClaimedVerification(
                UUID jobId,
                long jobToken,
                int attempts,
                int maxAttempts,
                UUID uploadId,
                UUID ownerUserId,
                UUID fileId,
                UUID versionId,
                String objectKey,
                String displayName,
                String declaredContentType,
                long expectedSizeBytes,
                String expectedSha256Hex,
                String duplicatePolicy,
                UUID expectedActiveVersionId,
                Long expectedLockVersion,
                long sessionCreatedAtEpochMs,
                long sessionFencingToken) {
            this(jobId, jobToken, attempts, maxAttempts, uploadId, ownerUserId, fileId, versionId,
                    objectKey, displayName, declaredContentType, expectedSizeBytes, expectedSha256Hex,
                    duplicatePolicy, expectedActiveVersionId, expectedLockVersion,
                    sessionCreatedAtEpochMs, sessionFencingToken, null, false, null);
        }
    }

    /** Maximum file size verified synchronously inline right after CompleteMultipartUpload in scale-to-zero cloud mode. */
    static final long DEFAULT_INLINE_VERIFY_MAX_BYTES = 64L * 1024L * 1024L;

    /**
     * Best-effort hint for responsive verification after CompleteMultipartUpload; actual execution
     * always uses the durable {@code background_jobs} queue via the scheduled poll loop.
     */
    void triggerAsyncWake() {
        // Intentional lightweight no-op hook: scheduled polling claims jobs durably every 5s.
        // Avoids unmanaged threads that could outlive Spring context shutdown.
    }

    /**
     * Scale-to-zero-safe bounded inline verification for a single upload right after completion.
     * Reuses the exact same durable {@code background_jobs} row, {@code SKIP LOCKED} claim,
     * lease, and fencing token as {@link #runVerificationBatch()}. If the container stops
     * mid-stream, the expired lease recovers automatically on the next trigger or daily cron.
     */
    public boolean verifySingleUploadInlineIfEligible(UUID uploadId, long maxInlineBytes) {
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        return verifySingleUploadInternal(uploadId, maxInlineBytes);
    }

    /**
     * Claims and verifies a single pending upload verification job immediately (used both by
     * bounded inline verification and authenticated {@code POST .../verify} polling in
     * scale-to-zero cloud environments). Reuses the durable {@code background_jobs} queue,
     * {@code SKIP LOCKED}, lease expiration recovery, retry budget, and fencing tokens.
     */
    public boolean verifySingleUpload(UUID uploadId) {
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        return verifySingleUploadInternal(uploadId, null);
    }

    private boolean verifySingleUploadInternal(UUID uploadId, Long maxInlineBytes) {
        ObjectStoragePort storage = objectStorageProvider.getIfAvailable();
        if (storage == null) {
            return false;
        }
        recoverExpiredLeases();
        ClaimedVerification task = claimNextJob(uploadId, maxInlineBytes);
        if (task == null) {
            return false;
        }
        executeClaimedVerification(storage, task, true);
        return true;
    }

    private enum ExecOutcome {
        COMPLETED, FAILED, RETRIED
    }

    private ExecOutcome executeClaimedVerification(ObjectStoragePort storage, ClaimedVerification task) {
        return executeClaimedVerification(storage, task, false);
    }

    static Instant nextUtcMidnightPlus5Min(Instant now) {
        return now.atZone(ZoneOffset.UTC)
                .toLocalDate()
                .plusDays(1)
                .atStartOfDay(ZoneOffset.UTC)
                .plusMinutes(5)
                .toInstant();
    }

    private boolean canUseSingleRemoteDownload(ClaimedVerification task) {
        if (!scanProperties.enabled() || malwareScannerProvider == null) {
            return false;
        }
        MalwareScanner scanner = malwareScannerProvider.getIfAvailable();
        if (scanner == null || !scanner.usesRemoteObjectScan()) {
            return false;
        }
        if (task.expectedSizeBytes() <= 0L
                || task.expectedSha256Hex() == null
                || task.expectedSha256Hex().isBlank()) {
            return false;
        }
        // Retain full Java deep validation for OOXML archives, raster images, and text/CSV NUL-byte checks.
        return !ContentTypeValidator.requiresDeepStreamValidation(task.displayName())
                && !ContentTypeValidator.isTextFile(task.displayName());
    }

    private ExecOutcome executeClaimedVerification(ObjectStoragePort storage,
                                                   ClaimedVerification task,
                                                   boolean inlineScanHandoff) {
        boolean singleRemoteRead = canUseSingleRemoteDownload(task);
        boolean shouldSpool = !singleRemoteRead && ((inlineScanHandoff && scanProperties.enabled())
                || ContentTypeValidator.requiresDeepStreamValidation(task.displayName()));
        VerifiedObjectSpool spoolService = shouldSpool && verifiedObjectSpoolProvider != null
                ? verifiedObjectSpoolProvider.getIfAvailable()
                : null;
        try (VerifiedObjectSpool.SpoolHandle spool = spoolService != null
                ? spoolService.tryAllocate(task.expectedSizeBytes(), task.versionId(), task.objectKey())
                : null) {
            ReadVerificationResult check = singleRemoteRead
                    ? verifyHeaderOnlyForRemoteScan(storage, task)
                    : verifyObjectStream(storage, task, spool);
            return switch (check.status()) {
                case MATCH -> {
                    boolean finalized = finalizeVerified(task, check.actualSha256Hex());
                    if (finalized && inlineScanHandoff && scanProperties.enabled()) {
                        MalwareScanWorker scanWorker = malwareScanWorkerProvider != null
                                ? malwareScanWorkerProvider.getIfAvailable()
                                : null;
                        if (scanWorker != null) {
                            try {
                                scanWorker.scanSingleVersionWithSpool(task.versionId(), spool);
                            } catch (RuntimeException ex) {
                                log.warn("Inline malware scan handoff deferred to worker (versionId={}, ex={})",
                                        task.versionId(), ex.getClass().getSimpleName());
                            }
                        }
                    }
                    yield finalized ? ExecOutcome.COMPLETED : ExecOutcome.FAILED;
                }
                case MISMATCH, INVALID_CONTENT -> {
                    failVerification(task, check.errorCode());
                    yield ExecOutcome.FAILED;
                }
                case STORAGE_CAP -> deferForStorageCap(task) ? ExecOutcome.FAILED : ExecOutcome.RETRIED;
                case TRANSIENT -> retryOrExhaust(task, check.errorCode()) ? ExecOutcome.FAILED : ExecOutcome.RETRIED;
            };
        }
    }

    @Scheduled(fixedDelayString = "${app.multipart.verification-poll-interval-ms:5000}", initialDelay = 3_000)
    public void scheduledVerificationPoll() {
        if (!properties.workerEnabled()) {
            return;
        }
        runVerificationBatch();
    }

    public VerificationSummary runVerificationBatch() {
        ObjectStoragePort storage = objectStorageProvider.getIfAvailable();
        if (storage == null) {
            return new VerificationSummary(0, 0, 0, 0);
        }

        recoverExpiredLeases();
        int claimed = 0;
        int completed = 0;
        int failed = 0;
        int retried = 0;

        for (int i = 0; i < properties.batchSize(); i++) {
            ClaimedVerification task = claimNextJob(null);
            if (task == null) {
                break;
            }
            claimed++;

            // Stream assembled object from S3 and compute full SHA-256 strictly OUTSIDE any DB tx!
            switch (executeClaimedVerification(storage, task)) {
                case COMPLETED -> completed++;
                case FAILED -> failed++;
                case RETRIED -> retried++;
            }
        }
        return new VerificationSummary(claimed, completed, failed, retried);
    }

    private enum CheckStatus {
        MATCH, MISMATCH, INVALID_CONTENT, STORAGE_CAP, TRANSIENT
    }

    private record ReadVerificationResult(CheckStatus status, String actualSha256Hex, String errorCode) {
    }

    private ReadVerificationResult verifyHeaderOnlyForRemoteScan(ObjectStoragePort storage,
                                                                   ClaimedVerification task) {
        long maxHeader = Math.min(SNIFF_BYTES, task.expectedSizeBytes());
        long endInclusive = maxHeader - 1L;
        StorageResult<ObjectStreamHandle> rangeRes = storage.getObjectRange(task.objectKey(), 0L, endInclusive);
        if (!rangeRes.isSuccess()) {
            if (rangeRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                return new ReadVerificationResult(CheckStatus.MISMATCH, null, "ASSEMBLED_OBJECT_MISSING");
            }
            if (STORAGE_CAP_EXCEEDED.equals(rangeRes.providerErrorCode())) {
                return new ReadVerificationResult(CheckStatus.STORAGE_CAP, null, STORAGE_CAP_EXCEEDED);
            }
            return new ReadVerificationResult(CheckStatus.TRANSIENT, null, "VERIFY_GET_" + rangeRes.outcome().name());
        }

        byte[] sniffBuf = new byte[(int) maxHeader];
        int sniffLen = 0;
        try (ObjectStreamHandle handle = rangeRes.value();
             InputStream in = handle.inputStream()) {
            while (sniffLen < sniffBuf.length) {
                int read = in.read(sniffBuf, sniffLen, sniffBuf.length - sniffLen);
                if (read == -1) {
                    break;
                }
                sniffLen += read;
            }
        } catch (Exception ex) {
            log.warn("Transient range-read error verifying multipart object header (uploadId={}, ex={})",
                    task.uploadId(), ex.getClass().getSimpleName());
            return new ReadVerificationResult(CheckStatus.TRANSIENT, null, "VERIFY_STREAM_ERROR");
        }

        if (sniffLen == 0) {
            return new ReadVerificationResult(CheckStatus.MISMATCH, null, "SIZE_MISMATCH");
        }

        try {
            byte[] peek = sniffLen == sniffBuf.length ? sniffBuf : java.util.Arrays.copyOf(sniffBuf, sniffLen);
            ContentTypeValidator.validate(task.displayName(), task.declaredContentType(), peek, peek.length);
        } catch (ApiException ex) {
            return new ReadVerificationResult(CheckStatus.INVALID_CONTENT, null, ex.getErrorCode());
        }

        // Exact full-object byte count and SHA-256 verification are enforced inside the remote
        // ephemeral scanner during its single object download before transitioning to CLEAN/ACTIVE.
        return new ReadVerificationResult(CheckStatus.MATCH, task.expectedSha256Hex(), null);
    }

    private ReadVerificationResult verifyObjectStream(ObjectStoragePort storage,
                                                      ClaimedVerification task,
                                                      VerifiedObjectSpool.SpoolHandle spool) {
        StorageResult<ObjectStreamHandle> getRes = storage.getObject(task.objectKey());
        if (!getRes.isSuccess()) {
            if (getRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                return new ReadVerificationResult(CheckStatus.MISMATCH, null, "ASSEMBLED_OBJECT_MISSING");
            }
            if (STORAGE_CAP_EXCEEDED.equals(getRes.providerErrorCode())) {
                return new ReadVerificationResult(CheckStatus.STORAGE_CAP, null, STORAGE_CAP_EXCEEDED);
            }
            return new ReadVerificationResult(CheckStatus.TRANSIENT, null, "VERIFY_GET_" + getRes.outcome().name());
        }

        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JDK 21", ex);
        }

        byte[] buffer = new byte[READ_BUFFER_BYTES];
        byte[] sniffBuf = new byte[SNIFF_BYTES];
        int sniffLen = 0;
        long totalRead = 0L;
        boolean checkTextNulls = ContentTypeValidator.isTextFile(task.displayName());
        boolean foundTextNull = false;

        try (ObjectStreamHandle handle = getRes.value();
             InputStream in = handle.inputStream();
             java.io.OutputStream spoolOut = spool != null
                     ? java.nio.file.Files.newOutputStream(spool.path())
                     : null) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                totalRead += read;
                if (totalRead > task.expectedSizeBytes()) {
                    return new ReadVerificationResult(CheckStatus.MISMATCH, null, "SIZE_MISMATCH_OVERSIZED");
                }
                sha256.update(buffer, 0, read);
                if (spoolOut != null) {
                    spoolOut.write(buffer, 0, read);
                }
                if (checkTextNulls && !foundTextNull && ContentTypeValidator.containsNullByte(buffer, read)) {
                    foundTextNull = true;
                }
                if (sniffLen < SNIFF_BYTES) {
                    int copy = Math.min(read, SNIFF_BYTES - sniffLen);
                    System.arraycopy(buffer, 0, sniffBuf, sniffLen, copy);
                    sniffLen += copy;
                }
            }
        } catch (Exception ex) {
            log.warn("Transient stream error verifying multipart object (uploadId={}, ex={})",
                    task.uploadId(), ex.getClass().getSimpleName());
            return new ReadVerificationResult(CheckStatus.TRANSIENT, null, "VERIFY_STREAM_ERROR");
        }

        if (totalRead != task.expectedSizeBytes()) {
            return new ReadVerificationResult(CheckStatus.MISMATCH, null, "SIZE_MISMATCH");
        }

        String actualHex = HexFormat.of().formatHex(sha256.digest());
        if (!task.expectedSha256Hex().equals(actualHex)) {
            return new ReadVerificationResult(CheckStatus.MISMATCH, actualHex, "CHECKSUM_MISMATCH");
        }

        if (spool != null) {
            spool.markVerified(actualHex, totalRead);
        }

        if (foundTextNull) {
            return new ReadVerificationResult(CheckStatus.INVALID_CONTENT, actualHex, "UNSUPPORTED_MEDIA_TYPE");
        }

        try {
            byte[] peek = new byte[sniffLen];
            System.arraycopy(sniffBuf, 0, peek, 0, sniffLen);
            ContentTypeValidator.validate(task.displayName(), task.declaredContentType(), peek, peek.length);
        } catch (ApiException ex) {
            return new ReadVerificationResult(CheckStatus.INVALID_CONTENT, actualHex, ex.getErrorCode());
        }

        if (ContentTypeValidator.requiresDeepStreamValidation(task.displayName())) {
            if (spool != null && spool.matchesIdentity(task.versionId(), task.objectKey(), totalRead, actualHex)) {
                try (InputStream deepIn = spool.openInputStream()) {
                    ContentTypeValidator.validateStreamContent(task.displayName(), deepIn, true);
                } catch (ApiException ex) {
                    return new ReadVerificationResult(CheckStatus.INVALID_CONTENT, actualHex, ex.getErrorCode());
                } catch (Exception ex) {
                    log.warn("Transient spool error during deep validation (uploadId={}, ex={})",
                            task.uploadId(), ex.getClass().getSimpleName());
                    return new ReadVerificationResult(CheckStatus.TRANSIENT, actualHex, "VERIFY_DEEP_STREAM_ERROR");
                }
            } else {
                StorageResult<ObjectStreamHandle> deepGet = storage.getObject(task.objectKey());
                if (!deepGet.isSuccess()) {
                    if (deepGet.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                        return new ReadVerificationResult(CheckStatus.MISMATCH, actualHex, "ASSEMBLED_OBJECT_MISSING");
                    }
                    if (STORAGE_CAP_EXCEEDED.equals(deepGet.providerErrorCode())) {
                        return new ReadVerificationResult(CheckStatus.STORAGE_CAP, actualHex, STORAGE_CAP_EXCEEDED);
                    }
                    return new ReadVerificationResult(CheckStatus.TRANSIENT, actualHex, "VERIFY_DEEP_GET_" + deepGet.outcome().name());
                }
                try (ObjectStreamHandle deepHandle = deepGet.value();
                     InputStream deepIn = deepHandle.inputStream()) {
                    ContentTypeValidator.validateStreamContent(task.displayName(), deepIn, true);
                } catch (ApiException ex) {
                    return new ReadVerificationResult(CheckStatus.INVALID_CONTENT, actualHex, ex.getErrorCode());
                } catch (Exception ex) {
                    log.warn("Transient stream error during deep validation (uploadId={}, ex={})",
                            task.uploadId(), ex.getClass().getSimpleName());
                    return new ReadVerificationResult(CheckStatus.TRANSIENT, actualHex, "VERIFY_DEEP_STREAM_ERROR");
                }
            }
        }

        return new ReadVerificationResult(CheckStatus.MATCH, actualHex, null);
    }

    private boolean finalizeVerified(ClaimedVerification task, String verifiedShaHex) {
        try {
            return Boolean.TRUE.equals(tx.execute(status -> {
                Instant now = nowMicros();
                Timestamp ts = Timestamp.from(now);
                long durationMs = Math.max(0L, now.toEpochMilli() - task.sessionCreatedAtEpochMs());

                if (!authService.isUserActive(task.ownerUserId())) {
                    abortDueToCancelledOrDisabled(task, "ACCOUNT_DISABLED", ts);
                    return false;
                }

                // Re-check job fencing + session state + session fencing atomically.
                int jobDone = jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, last_error = NULL, updated_at = ?
                        WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                        """, ts, task.jobId(), task.jobToken());
                if (jobDone != 1) {
                    return false;
                }

                List<Map<String, Object>> sRows = jdbcTemplate.queryForList("""
                        SELECT session_state, fencing_token, actor_user_id, collaborative_upload, destination_folder_id
                        FROM upload_sessions
                        WHERE upload_id = ? AND owner_user_id = ?
                        FOR NO KEY UPDATE
                        """, task.uploadId(), task.ownerUserId());
                if (sRows.isEmpty() || !"PENDING_VERIFICATION".equals(sRows.get(0).get("session_state"))
                        || ((Number) sRows.get(0).get("fencing_token")).longValue() != task.sessionFencingToken()) {
                    // Session was cancelled or superseded during verification — keep hidden!
                    return false;
                }

                boolean isCollaborative = Boolean.TRUE.equals(sRows.get(0).get("collaborative_upload"));
                UUID actorUserId = (UUID) sRows.get(0).get("actor_user_id");
                UUID destFolderId = (UUID) sRows.get(0).get("destination_folder_id");
                boolean isReplacement = task.expectedActiveVersionId() != null && task.expectedLockVersion() != null;
                if (isCollaborative) {
                    CollaborativeFinalizationGuard guard = collaborativeGuardProvider != null
                            ? collaborativeGuardProvider.getIfAvailable()
                            : null;
                    boolean allowed = guard != null && guard.isAuthorizedToFinalize(
                            actorUserId, task.ownerUserId(), destFolderId, task.fileId(), isReplacement);
                    if (!allowed) {
                        markFailedAndScheduleCleanupInTx(task, "SHARED_ACCESS_REVOKED", ts);
                        if (guard != null) {
                            guard.onFinalizationRejected(actorUserId, task.ownerUserId(), task.uploadId(), "VERIFY_FINALIZE");
                        }
                        return false;
                    }
                }

                if (scanProperties.enabled()) {
                    fileLifecycleService.recordScanQueued(task.ownerUserId(), task.versionId(), verifiedShaHex, now);
                    jdbcTemplate.update("""
                            UPDATE upload_sessions
                            SET session_state = 'PENDING_SCAN', lease_expires_at = NULL, last_error_code = NULL,
                                last_activity_at = GREATEST(last_activity_at, ?),
                                updated_at = GREATEST(updated_at, ?)
                            WHERE upload_id = ? AND owner_user_id = ?
                            """, ts, ts, task.uploadId(), task.ownerUserId());
                    String payload = "{\"uploadId\":\"" + task.uploadId()
                            + "\",\"isReplacement\":" + isReplacement
                            + (task.expectedActiveVersionId() != null
                            ? ",\"expectedActiveVersionId\":\"" + task.expectedActiveVersionId() + "\"" : "")
                            + (task.expectedLockVersion() != null
                            ? ",\"expectedLockVersion\":" + task.expectedLockVersion() : "")
                            + ",\"verifiedSha256Hex\":\"" + verifiedShaHex + "\"}";
                    cleanupJobScheduler.enqueueMalwareScanIfAbsent(task.versionId(), payload);
                    activityService.recordEventBestEffort(
                            task.ownerUserId(), task.fileId(), task.versionId(), task.uploadId(),
                            task.displayName(), ActivityEventType.FILE_SCAN_QUEUED,
                            task.expectedSizeBytes(), durationMs, null);
                    return true;
                }

                try {
                    if (isReplacement) {
                        var activation = fileLifecycleService.activateReplacementVersion(
                                task.ownerUserId(), task.fileId(), task.versionId(), verifiedShaHex,
                                task.expectedActiveVersionId(), task.expectedLockVersion());
                        fileLifecycleService.markScanSkipped(task.ownerUserId(), task.versionId());
                        quotaService.convertUploadReservationAndReplaceActive(
                                task.ownerUserId(), task.uploadId(), activation.previousActiveBytes());
                        if (activation.prunedBytes() > 0L) {
                            quotaService.moveHistoricalToPendingCleanup(task.ownerUserId(), activation.prunedBytes());
                        }
                        activityService.recordVersionUploaded(
                                task.ownerUserId(), task.fileId(), task.versionId(), task.uploadId(),
                                activation.metadata().displayName(), task.expectedSizeBytes(), durationMs);
                    } else {
                        fileLifecycleService.finalizeSimpleUpload(
                                task.ownerUserId(), task.fileId(), task.versionId(), verifiedShaHex);
                        fileLifecycleService.markScanSkipped(task.ownerUserId(), task.versionId());
                        quotaService.convertUploadReservationToActive(task.ownerUserId(), task.uploadId());
                    }
                } catch (ApiException ex) {
                    // e.g., VERSION_CONFLICT (412) or DUPLICATE_FILENAME (409) during finalization!
                    markFailedAndScheduleCleanupInTx(task, ex.getErrorCode(), ts);
                    return false;
                }

                jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET session_state = 'COMPLETED', lease_expires_at = NULL, last_error_code = NULL,
                            last_activity_at = GREATEST(last_activity_at, ?),
                            updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND owner_user_id = ?
                        """, ts, ts, task.uploadId(), task.ownerUserId());

                if (isCollaborative && actorUserId != null) {
                    if (!isReplacement) {
                        jdbcTemplate.update(
                                "UPDATE files SET created_by_user_id = COALESCE(created_by_user_id, ?), last_modified_by_user_id = ? WHERE file_id = ? AND owner_user_id = ?",
                                actorUserId, actorUserId, task.fileId(), task.ownerUserId());
                    } else {
                        jdbcTemplate.update(
                                "UPDATE files SET last_modified_by_user_id = ? WHERE file_id = ? AND owner_user_id = ?",
                                actorUserId, task.fileId(), task.ownerUserId());
                    }
                    jdbcTemplate.update(
                            "UPDATE file_versions SET uploaded_by_user_id = COALESCE(uploaded_by_user_id, ?) WHERE version_id = ? AND owner_user_id = ?",
                            actorUserId, task.versionId(), task.ownerUserId());
                }

                // Count exactly ONE logical upload completion (partial unique index guards replays).
                activityService.recordUploadSucceeded(
                        task.ownerUserId(), task.fileId(), task.versionId(), task.uploadId(),
                        task.displayName(), task.expectedSizeBytes(), durationMs);
                activityService.recordMultipartEvent(
                        task.ownerUserId(), task.fileId(), task.versionId(), task.uploadId(),
                        task.displayName(), ActivityEventType.MULTIPART_UPLOAD_COMPLETED,
                        task.expectedSizeBytes(), durationMs, null);
                return true;
            }));
        } catch (RuntimeException ex) {
            log.warn("Failed finalizing verified multipart upload (uploadId={}, ex={})",
                    task.uploadId(), ex.getClass().getSimpleName());
            failVerification(task, "FINALIZE_ERROR");
            return false;
        }
    }

    private void failVerification(ClaimedVerification task, String errorCode) {
        tx.executeWithoutResult(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'SUCCEEDED', lease_expires_at = NULL, last_error = ?, updated_at = ?
                    WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                    """, errorCode, ts, task.jobId(), task.jobToken());
            markFailedAndScheduleCleanupInTx(task, errorCode, ts);
        });
    }

    private void abortDueToCancelledOrDisabled(ClaimedVerification task, String errorCode, Timestamp ts) {
        markFailedAndScheduleCleanupInTx(task, errorCode, ts);
    }

    private void markFailedAndScheduleCleanupInTx(ClaimedVerification task, String errorCode, Timestamp ts) {
        int updated = jdbcTemplate.update("""
                UPDATE upload_sessions
                SET session_state = 'FAILED', fencing_token = fencing_token + 1,
                    lease_expires_at = NULL, last_error_code = ?, updated_at = GREATEST(updated_at, ?)
                WHERE upload_id = ? AND owner_user_id = ? AND session_state = 'PENDING_VERIFICATION'
                """, errorCode, ts, task.uploadId(), task.ownerUserId());
        if (updated != 1) {
            return;
        }

        boolean isReplacement = task.expectedActiveVersionId() != null;
        if (isReplacement) {
            fileLifecycleService.markReplacementVersionFailed(
                    task.ownerUserId(), task.fileId(), task.versionId(), true, errorCode);
        } else {
            fileLifecycleService.markUploadFailed(
                    task.ownerUserId(), task.fileId(), task.versionId(), true, errorCode);
        }
        // Shift reserved bytes into pending_cleanup so quota stays held until ObjectCleanupWorker confirms removal!
        quotaService.holdReservationAsPendingCleanup(task.ownerUserId(), task.uploadId());

        activityService.recordMultipartEvent(
                task.ownerUserId(), task.fileId(), task.versionId(), task.uploadId(),
                task.displayName(), ActivityEventType.MULTIPART_UPLOAD_FAILED, 0L, null, errorCode);
    }

    private boolean deferForStorageCap(ClaimedVerification task) {
        Instant now = nowMicros();
        Instant maxRetain = Instant.ofEpochMilli(task.sessionCreatedAtEpochMs()).plus(STORAGE_CAP_MAX_RETENTION);
        if (now.isAfter(maxRetain)) {
            log.warn("Storage cap deferral exceeded max retention (uploadId={}); failing and scheduling cleanup",
                    task.uploadId());
            failVerification(task, STORAGE_CAP_EXCEEDED);
            return true;
        }
        return Boolean.TRUE.equals(tx.execute(status -> {
            Timestamp ts = Timestamp.from(now);
            Timestamp nextRun = Timestamp.from(nextUtcMidnightPlus5Min(now));
            // Preserve the ordinary short retry budget (restore attempts incremented on claim)
            // and keep the assembled object quarantined until the provider cap resets.
            int updated = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING', lease_expires_at = NULL,
                        attempts = GREATEST(0, attempts - 1),
                        next_run_at = ?, last_error = ?, updated_at = ?
                    WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                    """, nextRun, STORAGE_CAP_EXCEEDED, ts, task.jobId(), task.jobToken());
            if (updated == 1) {
                jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET last_error_code = ?, lease_expires_at = NULL, updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND owner_user_id = ? AND session_state = 'PENDING_VERIFICATION'
                        """, STORAGE_CAP_EXCEEDED, ts, task.uploadId(), task.ownerUserId());
            }
            return updated != 1;
        }));
    }

    private boolean retryOrExhaust(ClaimedVerification task, String errorCode) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            if (task.attempts() >= task.maxAttempts()) {
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'FAILED', lease_expires_at = NULL, last_error = ?, updated_at = ?
                        WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                        """, errorCode, ts, task.jobId(), task.jobToken());
                markFailedAndScheduleCleanupInTx(task, errorCode, ts);
                return true;
            }
            long exp = Math.min(properties.maxBackoffSeconds(),
                    properties.baseBackoffSeconds() * (1L << Math.max(0, Math.min(task.attempts() - 1, 8))));
            long delay = Math.max(1L, Math.round(exp * (0.75 + ThreadLocalRandom.current().nextDouble() * 0.5)));
            Timestamp nextRun = Timestamp.from(now.plus(Duration.ofSeconds(delay)));
            int updated = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING', lease_expires_at = NULL, next_run_at = ?, last_error = ?, updated_at = ?
                    WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ? AND attempts < max_attempts
                    """, nextRun, errorCode, ts, task.jobId(), task.jobToken());
            return updated != 1;
        }));
    }

    private void recoverExpiredLeases() {
        tx.executeWithoutResult(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING', lease_expires_at = NULL, fencing_token = fencing_token + 1,
                        next_run_at = ?, last_error = 'LEASE_EXPIRED_RECOVERED', updated_at = ?
                    WHERE job_type = 'UPLOAD_VERIFICATION' AND job_state = 'CLAIMED'
                      AND lease_expires_at < ? AND attempts < max_attempts
                    """, ts, ts, ts);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'FAILED', lease_expires_at = NULL, fencing_token = fencing_token + 1,
                        last_error = 'LEASE_EXPIRED_EXHAUSTED', updated_at = ?
                    WHERE job_type = 'UPLOAD_VERIFICATION' AND job_state = 'CLAIMED'
                      AND lease_expires_at < ? AND attempts >= max_attempts
                    """, ts, ts);
        });
    }

    private ClaimedVerification claimNextJob(UUID specificUploadId) {
        return claimNextJob(specificUploadId, null);
    }

    private ClaimedVerification claimNextJob(UUID specificUploadId, Long maxInlineBytes) {
        return tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseTs = Timestamp.from(now.plus(properties.leaseDuration()));

            List<Map<String, Object>> claimedRows;
            if (specificUploadId != null && maxInlineBytes != null) {
                claimedRows = jdbcTemplate.queryForList("""
                        WITH picked AS (
                            SELECT bj.job_id
                            FROM background_jobs bj
                            JOIN upload_sessions us ON us.upload_id = bj.target_id
                            WHERE bj.job_type = 'UPLOAD_VERIFICATION'
                              AND bj.target_type = 'UPLOAD_SESSION'
                              AND bj.target_id = ?
                              AND bj.job_state = 'PENDING'
                              AND bj.next_run_at <= ?
                              AND bj.attempts < bj.max_attempts
                              AND us.expected_size_bytes <= ?
                            ORDER BY bj.next_run_at ASC, bj.job_id ASC
                            LIMIT 1
                            FOR UPDATE OF bj SKIP LOCKED
                        )
                        UPDATE background_jobs bj
                        SET job_state = 'CLAIMED', fencing_token = bj.fencing_token + 1,
                            lease_expires_at = ?, attempts = bj.attempts + 1, updated_at = ?
                        FROM picked
                        WHERE bj.job_id = picked.job_id
                        RETURNING bj.job_id, bj.target_id, bj.fencing_token, bj.attempts, bj.max_attempts
                        """, specificUploadId, nowTs, maxInlineBytes, leaseTs, nowTs);
            } else if (specificUploadId != null) {
                claimedRows = jdbcTemplate.queryForList("""
                        WITH picked AS (
                            SELECT job_id FROM background_jobs
                            WHERE job_type = 'UPLOAD_VERIFICATION'
                              AND target_type = 'UPLOAD_SESSION'
                              AND target_id = ?
                              AND job_state = 'PENDING'
                              AND next_run_at <= ?
                              AND attempts < max_attempts
                            ORDER BY next_run_at ASC, job_id ASC
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE background_jobs bj
                        SET job_state = 'CLAIMED', fencing_token = bj.fencing_token + 1,
                            lease_expires_at = ?, attempts = bj.attempts + 1, updated_at = ?
                        FROM picked
                        WHERE bj.job_id = picked.job_id
                        RETURNING bj.job_id, bj.target_id, bj.fencing_token, bj.attempts, bj.max_attempts
                        """, specificUploadId, nowTs, leaseTs, nowTs);
            } else {
                claimedRows = jdbcTemplate.queryForList("""
                        WITH picked AS (
                            SELECT job_id FROM background_jobs
                            WHERE job_type = 'UPLOAD_VERIFICATION'
                              AND job_state = 'PENDING'
                              AND next_run_at <= ?
                              AND attempts < max_attempts
                            ORDER BY next_run_at ASC, job_id ASC
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE background_jobs bj
                        SET job_state = 'CLAIMED', fencing_token = bj.fencing_token + 1,
                            lease_expires_at = ?, attempts = bj.attempts + 1, updated_at = ?
                        FROM picked
                        WHERE bj.job_id = picked.job_id
                        RETURNING bj.job_id, bj.target_id, bj.fencing_token, bj.attempts, bj.max_attempts
                        """, nowTs, leaseTs, nowTs);
            }
            if (claimedRows.isEmpty()) {
                return null;
            }
            Map<String, Object> job = claimedRows.get(0);
            UUID jobId = (UUID) job.get("job_id");
            UUID uploadId = (UUID) job.get("target_id");
            long jobToken = ((Number) job.get("fencing_token")).longValue();
            int attempts = ((Number) job.get("attempts")).intValue();
            int maxAttempts = ((Number) job.get("max_attempts")).intValue();

            List<Map<String, Object>> sRows = jdbcTemplate.queryForList("""
                    SELECT owner_user_id, target_file_id, target_version_id, object_key,
                           declared_filename, declared_content_type, expected_size_bytes,
                           expected_sha256_hex, duplicate_policy, expected_active_version_id,
                           expected_lock_version, created_at, fencing_token, session_state,
                           actor_user_id, collaborative_upload, destination_folder_id
                    FROM upload_sessions
                    WHERE upload_id = ? AND upload_mode = 'MULTIPART'
                    """, uploadId);
            if (sRows.isEmpty() || !"PENDING_VERIFICATION".equals(sRows.get(0).get("session_state"))) {
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ?
                        WHERE job_id = ?
                        """, nowTs, jobId);
                return null;
            }
            Map<String, Object> s = sRows.get(0);
            return new ClaimedVerification(
                    jobId, jobToken, attempts, maxAttempts, uploadId,
                    (UUID) s.get("owner_user_id"),
                    (UUID) s.get("target_file_id"),
                    (UUID) s.get("target_version_id"),
                    (String) s.get("object_key"),
                    (String) s.get("declared_filename"),
                    (String) s.get("declared_content_type"),
                    ((Number) s.get("expected_size_bytes")).longValue(),
                    (String) s.get("expected_sha256_hex"),
                    (String) s.get("duplicate_policy"),
                    (UUID) s.get("expected_active_version_id"),
                    s.get("expected_lock_version") != null ? ((Number) s.get("expected_lock_version")).longValue() : null,
                    ((Timestamp) s.get("created_at")).toInstant().toEpochMilli(),
                    ((Number) s.get("fencing_token")).longValue(),
                    (UUID) s.get("actor_user_id"),
                    Boolean.TRUE.equals(s.get("collaborative_upload")),
                    (UUID) s.get("destination_folder_id"));
        });
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
