package com.objectstorage.file;

import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Durable background cleanup worker enforcing the approved six-point pre-delete safety gate
 * and RD-05 conservative storage semantics.
 *
 * Guarantees:
 * - Never holds a DB transaction or JDBC connection across external storage I/O.
 * - Uses PostgreSQL {@code FOR UPDATE SKIP LOCKED}, expiring leases, and monotonic fencing tokens.
 * - Releases {@code pending_cleanup_bytes} EXACTLY ONCE only after confirmed deletion or
 *   confirmed object absence via {@code GET} (never ambiguous {@code HEAD 404}, timeouts, or 403).
 */
@Component
@EnableConfigurationProperties(CleanupWorkerProperties.class)
public class ObjectCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(ObjectCleanupWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final CleanupWorkerProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;

    ObjectCleanupWorker(JdbcTemplate jdbcTemplate,
                        QuotaService quotaService,
                        FileLifecycleService fileLifecycleService,
                        ObjectProvider<ObjectStoragePort> storagePortProvider,
                        CleanupWorkerProperties properties,
                        PlatformTransactionManager transactionManager,
                        Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.properties = Objects.requireNonNull(properties);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    public record ClaimedCleanup(
            UUID jobId,
            long jobFencingToken,
            int attempts,
            int maxAttempts,
            UUID versionId,
            UUID fileId,
            UUID ownerUserId,
            long sizeBytes,
            String objectKey,
            long versionFencingToken
    ) {
    }

    public record CleanupRunSummary(
            int leasesRecovered,
            int leasesExhausted,
            int jobsClaimed,
            int jobsSucceeded,
            int jobsRetried,
            int jobsFailed,
            int quotaReleases
    ) {
    }

    @Scheduled(fixedDelayString = "${app.cleanup.poll-interval-ms:10000}", initialDelay = 5_000)
    public void scheduledCleanupPoll() {
        if (!properties.enabled()) {
            return;
        }
        runCleanupBatch();
    }

    @Scheduled(fixedDelayString = "${app.cleanup.trash-sweep-interval-ms:60000}", initialDelay = 15_000)
    public void scheduledTrashExpirySweep() {
        if (!properties.enabled()) {
            return;
        }
        sweepExpiredTrash();
    }

    /**
     * Sweeps up to 20 expired SOFT_DELETED files using the same atomic conditional transition
     * as manual permanent deletion (restore vs expiry has exactly one winner).
     */
    public int sweepExpiredTrash() {
        Instant now = nowMicros();
        List<Object[]> expired = jdbcTemplate.query("""
                SELECT f.file_id, f.owner_user_id
                FROM files f
                JOIN users u ON u.user_id = f.owner_user_id
                WHERE f.file_state = 'SOFT_DELETED'
                  AND f.purge_after <= ?
                  AND u.account_status = 'ACTIVE'
                ORDER BY f.purge_after ASC, f.file_id ASC
                LIMIT 20
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject("file_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class)
                },
                Timestamp.from(now));

        int transitioned = 0;
        for (Object[] row : expired) {
            try {
                if (fileLifecycleService.purgeExpiredTrashFileIfDue((UUID) row[0], (UUID) row[1])) {
                    transitioned++;
                }
            } catch (RuntimeException ex) {
                log.warn("Expired trash purge skipped (fileId={}, ex={})", row[0], ex.getClass().getSimpleName());
            }
        }
        return transitioned;
    }

    /**
     * Executes one bounded batch: recovers expired leases, claims due jobs with SKIP LOCKED,
     * validates the 6-point safety gate, performs storage I/O outside any DB tx, and completes
     * conditionally with exact-once quota release.
     */
    public CleanupRunSummary runCleanupBatch() {
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            return new CleanupRunSummary(0, 0, 0, 0, 0, 0, 0);
        }

        int[] recovered = recoverExpiredLeases();
        int claimedCount = 0;
        int succeeded = 0;
        int retried = 0;
        int failed = 0;
        int quotaReleased = 0;

        for (int i = 0; i < properties.batchSize(); i++) {
            ClaimedCleanup claimed = claimAndValidateNextJob();
            if (claimed == null) {
                break;
            }
            claimedCount++;

            // External storage I/O strictly OUTSIDE any database transaction.
            StorageOutcome outcome = deleteAndVerifySafety(storage, claimed.objectKey());
            if (outcome == StorageOutcome.SUCCESS || outcome == StorageOutcome.CONFIRMED_ABSENT) {
                CompletionResult completion = completeSucceeded(claimed);
                if (completion.completed()) {
                    succeeded++;
                    if (completion.quotaReleased()) {
                        quotaReleased++;
                    }
                }
            } else {
                boolean terminallyFailed = recordRetryOrFailure(claimed, "STORAGE_" + outcome.name());
                if (terminallyFailed) {
                    failed++;
                } else {
                    retried++;
                }
            }
        }
        return new CleanupRunSummary(
                recovered[0], recovered[1], claimedCount, succeeded, retried, failed, quotaReleased);
    }

    /**
     * Recovers CLAIMED jobs whose worker lease expired without allowing crashed workers to
     * bypass {@code max_attempts}.
     *
     * @return {@code [requeuedCount, exhaustedFailedCount]}
     */
    int[] recoverExpiredLeases() {
        return Objects.requireNonNullElse(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            int requeued = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING',
                        lease_expires_at = NULL,
                        fencing_token = fencing_token + 1,
                        next_run_at = ?,
                        last_error = 'LEASE_EXPIRED_RECOVERED',
                        updated_at = ?
                    WHERE job_type = 'OBJECT_CLEANUP'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts < max_attempts
                    """, ts, ts, ts);
            int exhausted = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'FAILED',
                        lease_expires_at = NULL,
                        fencing_token = fencing_token + 1,
                        last_error = 'LEASE_EXPIRED_EXHAUSTED',
                        updated_at = ?
                    WHERE job_type = 'OBJECT_CLEANUP'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts >= max_attempts
                    """, ts, ts);
            return new int[]{requeued, exhausted};
        }), new int[]{0, 0});
    }

    /**
     * Claims the next due OBJECT_CLEANUP job via {@code FOR UPDATE SKIP LOCKED} and enforces
     * the 6-point pre-delete safety gate inside the same short local transaction.
     */
    ClaimedCleanup claimAndValidateNextJob() {
        return tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseTs = Timestamp.from(now.plusSeconds(properties.leaseDurationSeconds()));

            List<UUID> jobIds = jdbcTemplate.query("""
                    SELECT job_id FROM background_jobs
                    WHERE job_type = 'OBJECT_CLEANUP'
                      AND job_state = 'PENDING'
                      AND next_run_at <= ?
                      AND attempts < max_attempts
                    ORDER BY next_run_at ASC, job_id ASC
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """,
                    (rs, rowNum) -> rs.getObject(1, UUID.class),
                    nowTs);

            if (jobIds.isEmpty()) {
                return null;
            }
            UUID jobId = jobIds.get(0);

            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'CLAIMED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = ?,
                        attempts = attempts + 1,
                        updated_at = ?
                    WHERE job_id = ?
                    """, leaseTs, nowTs, jobId);

            var jobRow = jdbcTemplate.queryForMap("""
                    SELECT job_id, target_id, fencing_token, attempts, max_attempts, lease_expires_at
                    FROM background_jobs
                    WHERE job_id = ?
                    """, jobId);

            UUID versionId = (UUID) jobRow.get("target_id");
            long jobFencingToken = ((Number) jobRow.get("fencing_token")).longValue();
            int attempts = ((Number) jobRow.get("attempts")).intValue();
            int maxAttempts = ((Number) jobRow.get("max_attempts")).intValue();
            Instant leaseExpiresAt = ((Timestamp) jobRow.get("lease_expires_at")).toInstant();

            // Safety Gate 2: valid unexpired lease ownership.
            if (!leaseExpiresAt.isAfter(now)) {
                markJobFailed(jobId, jobFencingToken, "INVALID_CLAIM_LEASE", nowTs);
                return null;
            }

            // Look up target version and enforce remaining gates.
            List<Object[]> versions = jdbcTemplate.query("""
                    SELECT version_id, file_id, owner_user_id, object_key, size_bytes, version_state, fencing_token
                    FROM file_versions
                    WHERE version_id = ?
                    """,
                    (rs, rowNum) -> new Object[]{
                            rs.getObject("version_id", UUID.class),
                            rs.getObject("file_id", UUID.class),
                            rs.getObject("owner_user_id", UUID.class),
                            rs.getString("object_key"),
                            rs.getLong("size_bytes"),
                            rs.getString("version_state"),
                            rs.getLong("fencing_token")
                    },
                    versionId);

            if (versions.isEmpty()) {
                markJobFailed(jobId, jobFencingToken, "TARGET_VERSION_MISSING", nowTs);
                return null;
            }

            Object[] v = versions.get(0);
            String versionState = (String) v[5];
            // Already PURGED -> idempotent completion without re-releasing quota.
            if ("PURGED".equals(versionState)) {
                markJobSucceeded(jobId, jobFencingToken, nowTs);
                return null;
            }
            // Safety Gate 1 & 6: version MUST be in irreversible PENDING_CLEANUP state.
            if (!"PENDING_CLEANUP".equals(versionState)) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_STATE_" + versionState, nowTs);
                return null;
            }

            UUID fileId = (UUID) v[1];
            UUID ownerUserId = (UUID) v[2];
            String objectKey = (String) v[3];
            long sizeBytes = (Long) v[4];
            long versionFencingToken = (Long) v[6];

            // Safety Gate 3: non-blank immutable object key.
            if (objectKey == null || objectKey.isBlank()) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_MISSING_OBJECT_KEY", nowTs);
                return null;
            }

            // Safety Gate 5: protect all live references to the exact immutable object key,
            // including retained historical (SUPERSEDED) versions, active upload sessions, and
            // HELD restore reservations. When parent file is ACTIVE/SOFT_DELETED, verify a
            // DIFFERENT ACTIVE version exists so current content is never orphaned.
            Long activeKeyRefs = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM file_versions
                    WHERE object_key = ?
                      AND version_state IN ('PENDING', 'ACTIVE', 'SUPERSEDED')
                    """, Long.class, objectKey);
            if (activeKeyRefs != null && activeKeyRefs > 0L) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_ACTIVE_KEY_REFERENCE", nowTs);
                return null;
            }
            Long heldRestoreRefs = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM quota_reservations
                    WHERE reservation_state = 'HELD'
                      AND (source_version_id = ? OR destination_version_id = ?)
                    """, Long.class, versionId, versionId);
            if (heldRestoreRefs != null && heldRestoreRefs > 0L) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_HELD_RESTORE_REFERENCE", nowTs);
                return null;
            }
            Long activeUploadRefs = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM upload_sessions
                    WHERE object_key = ?
                      AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                    """, Long.class, objectKey);
            if (activeUploadRefs != null && activeUploadRefs > 0L) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_ACTIVE_UPLOAD_REFERENCE", nowTs);
                return null;
            }
            Long liveFileWithoutReplacement = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM files f
                    WHERE f.file_id = ?
                      AND f.file_state IN ('ACTIVE', 'SOFT_DELETED')
                      AND NOT EXISTS (
                          SELECT 1 FROM file_versions fv
                          WHERE fv.file_id = f.file_id
                            AND fv.version_id <> ?
                            AND fv.version_state = 'ACTIVE'
                      )
                    """, Long.class, fileId, versionId);
            if (liveFileWithoutReplacement != null && liveFileWithoutReplacement > 0L) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_NO_REPLACEMENT_ACTIVE_VERSION", nowTs);
                return null;
            }

            // Safety Gate 4: bump version fencing_token to bind this execution generation.
            long nextVersionToken = versionFencingToken + 1L;
            int fenced = jdbcTemplate.update("""
                    UPDATE file_versions
                    SET fencing_token = ?
                    WHERE version_id = ?
                      AND version_state = 'PENDING_CLEANUP'
                      AND fencing_token = ?
                      AND object_key = ?
                    """, nextVersionToken, versionId, versionFencingToken, objectKey);
            if (fenced != 1) {
                markJobFailed(jobId, jobFencingToken, "SAFETY_ABORT_VERSION_FENCE_CONFLICT", nowTs);
                return null;
            }

            return new ClaimedCleanup(
                    jobId, jobFencingToken, attempts, maxAttempts,
                    versionId, fileId, ownerUserId, sizeBytes, objectKey, nextVersionToken);
        });
    }

    /**
     * Performs delete + RD-05 safe confirmation outside any DB transaction.
     * On ambiguous outcomes, uses GET (never HEAD 404!) to distinguish NoSuchKey vs NoSuchBucket.
     */
    private StorageOutcome deleteAndVerifySafety(ObjectStoragePort storage, String objectKey) {
        try {
            StorageResult<Void> del = storage.deleteObject(objectKey);
            if (del.isQuotaReleaseSafe()) {
                return del.outcome();
            }
            if (del.outcome() == StorageOutcome.UNKNOWN_OUTCOME) {
                if (storage.requiresVersionAwareDeletion()) {
                    // On version-retaining providers (e.g., Backblaze B2), a normal GET 404 is insufficient:
                    // only confirmed absence of ALL versions and delete markers authorizes quota release.
                    return storage.confirmObjectAbsent(objectKey).outcome();
                }
                StorageResult<?> getCheck = storage.getObject(objectKey);
                if (getCheck.isSuccess()) {
                    try (var ignored = (AutoCloseable) getCheck.value()) {
                        // Object still exists -> not safe to release quota.
                    } catch (Exception ignored) {
                    }
                    return StorageOutcome.TRANSIENT_FAILURE;
                }
                if (getCheck.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                    return StorageOutcome.CONFIRMED_ABSENT;
                }
                return getCheck.outcome();
            }
            return del.outcome();
        } catch (RuntimeException ex) {
            log.warn("Cleanup storage call threw unexpected exception (type={})", ex.getClass().getSimpleName());
            return StorageOutcome.UNKNOWN_OUTCOME;
        }
    }

    record CompletionResult(boolean completed, boolean quotaReleased) {
    }

    /**
     * Atomically marks the job SUCCEEDED (guarded by fencing_token), transitions the version
     * PENDING_CLEANUP -> PURGED (guarded by state + fencing_token + object_key), releases
     * {@code pending_cleanup_bytes} EXACTLY ONCE, and transitions parent file to PURGED when done.
     */
    CompletionResult completeSucceeded(ClaimedCleanup claimed) {
        return Objects.requireNonNullElse(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            int jobUpdated = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'SUCCEEDED',
                        lease_expires_at = NULL,
                        last_error = NULL,
                        updated_at = ?
                    WHERE job_id = ?
                      AND job_state = 'CLAIMED'
                      AND fencing_token = ?
                    """, ts, claimed.jobId(), claimed.jobFencingToken());
            if (jobUpdated != 1) {
                // Stale worker lost ownership — abort cleanly without touching version or quota.
                return new CompletionResult(false, false);
            }

            int versionUpdated = jdbcTemplate.update("""
                    UPDATE file_versions
                    SET version_state = 'PURGED',
                        purged_at = GREATEST(created_at, ?)
                    WHERE version_id = ?
                      AND version_state = 'PENDING_CLEANUP'
                      AND fencing_token = ?
                      AND object_key = ?
                    """, ts, claimed.versionId(), claimed.versionFencingToken(), claimed.objectKey());

            boolean released = false;
            if (versionUpdated == 1) {
                quotaService.releasePendingCleanup(claimed.ownerUserId(), claimed.sizeBytes());
                released = true;
            }

            // If parent logical file is PENDING_PURGE and has zero remaining non-terminal versions, mark PURGED.
            Long remaining = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM file_versions
                    WHERE file_id = ?
                      AND version_state NOT IN ('PURGED', 'FAILED')
                    """, Long.class, claimed.fileId());
            if (remaining != null && remaining == 0L) {
                jdbcTemplate.update("""
                        UPDATE files
                        SET file_state = 'PURGED',
                            updated_at = GREATEST(updated_at, ?)
                        WHERE file_id = ?
                          AND file_state = 'PENDING_PURGE'
                        """, ts, claimed.fileId());
            }

            return new CompletionResult(true, released);
        }), new CompletionResult(false, false));
    }

    /**
     * Retries with exponential backoff + jitter while {@code attempts < maxAttempts}, or marks
     * FAILED terminally once exhausted. NEVER releases quota!
     */
    boolean recordRetryOrFailure(ClaimedCleanup claimed, String errorCode) {
        String safeError = errorCode != null && errorCode.length() > 200 ? errorCode.substring(0, 200) : errorCode;
        return Boolean.TRUE.equals(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp nowTs = Timestamp.from(now);
            if (claimed.attempts() >= claimed.maxAttempts()) {
                markJobFailed(claimed.jobId(), claimed.jobFencingToken(), safeError, nowTs);
                return true;
            }
            long backoffSec = computeBackoffSeconds(claimed.attempts());
            Timestamp nextRunTs = Timestamp.from(now.plus(Duration.ofSeconds(backoffSec)));
            int updated = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING',
                        lease_expires_at = NULL,
                        next_run_at = ?,
                        last_error = ?,
                        updated_at = ?
                    WHERE job_id = ?
                      AND job_state = 'CLAIMED'
                      AND fencing_token = ?
                      AND attempts < max_attempts
                    """, nextRunTs, safeError, nowTs, claimed.jobId(), claimed.jobFencingToken());
            return updated != 1;
        }));
    }

    private void markJobSucceeded(UUID jobId, long token, Timestamp ts) {
        jdbcTemplate.update("""
                UPDATE background_jobs
                SET job_state = 'SUCCEEDED', lease_expires_at = NULL, last_error = NULL, updated_at = ?
                WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                """, ts, jobId, token);
    }

    private void markJobFailed(UUID jobId, long token, String errorCode, Timestamp ts) {
        jdbcTemplate.update("""
                UPDATE background_jobs
                SET job_state = 'FAILED', lease_expires_at = NULL, last_error = ?, updated_at = ?
                WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                """, errorCode, ts, jobId, token);
    }

    private long computeBackoffSeconds(int attempt) {
        long exp = Math.min(properties.maxBackoffSeconds(),
                properties.baseBackoffSeconds() * (1L << Math.max(0, Math.min(attempt - 1, 10))));
        double jitter = 0.75 + ThreadLocalRandom.current().nextDouble() * 0.5;
        return Math.max(1L, Math.min(properties.maxBackoffSeconds(), Math.round(exp * jitter)));
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
