package com.objectstorage.upload;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.storage.ObjectStoragePort;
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

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable background worker handling:
 * 1. Expiring inactive multipart sessions past their 24h limit.
 * 2. Reconciling stale {@code COMPLETING} sessions via GET (never HEAD 404).
 * 3. Executing durable {@code UPLOAD_EXPIRY} cleanup jobs (abort + safe delete + single quota release).
 */
@Component
public class MultipartExpiryWorker {

    private static final Logger log = LoggerFactory.getLogger(MultipartExpiryWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final MultipartUploadService multipartService;
    private final ActivityService activityService;
    private final ObjectProvider<ObjectStoragePort> objectStorageProvider;
    private final MultipartUploadProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;

    MultipartExpiryWorker(JdbcTemplate jdbcTemplate,
                          MultipartUploadService multipartService,
                          ActivityService activityService,
                          ObjectProvider<ObjectStoragePort> objectStorageProvider,
                          MultipartUploadProperties properties,
                          PlatformTransactionManager transactionManager,
                          Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.multipartService = Objects.requireNonNull(multipartService);
        this.activityService = Objects.requireNonNull(activityService);
        this.objectStorageProvider = Objects.requireNonNull(objectStorageProvider);
        this.properties = Objects.requireNonNull(properties);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    public record ExpirySweepSummary(int expiredTransitioned, int completingReconciled, int cleanupCompleted) {
    }

    @Scheduled(fixedDelayString = "${app.multipart.expiry-poll-interval-ms:60000}", initialDelay = 20_000)
    public void scheduledExpirySweep() {
        if (!properties.workerEnabled()) {
            return;
        }
        runExpirySweep();
    }

    public ExpirySweepSummary runExpirySweep() {
        recoverExpiredCleanupLeases();
        int expired = expireInactiveSessions();
        int reconciled = reconcileStaleCompletingSessions();
        int cleaned = processCleanupJobs();
        return new ExpirySweepSummary(expired, reconciled, cleaned);
    }

    int recoverExpiredCleanupLeases() {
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
                    WHERE job_type = 'UPLOAD_EXPIRY'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts < max_attempts
                    """, ts, ts, ts);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'FAILED',
                        lease_expires_at = NULL,
                        fencing_token = fencing_token + 1,
                        last_error = 'LEASE_EXPIRED_EXHAUSTED',
                        updated_at = ?
                    WHERE job_type = 'UPLOAD_EXPIRY'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts >= max_attempts
                    """, ts, ts);
            return requeued;
        }), 0);
    }

    int expireInactiveSessions() {
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        List<Map<String, Object>> due = jdbcTemplate.queryForList("""
                SELECT upload_id, owner_user_id, target_file_id, target_version_id, declared_filename
                FROM upload_sessions
                WHERE upload_mode = 'MULTIPART'
                  AND session_state IN ('INITIATING', 'UPLOADING')
                  AND expires_at <= ?
                ORDER BY expires_at ASC
                LIMIT 20
                """, ts);

        int count = 0;
        for (Map<String, Object> r : due) {
            UUID uploadId = (UUID) r.get("upload_id");
            UUID ownerId = (UUID) r.get("owner_user_id");
            Boolean transitioned = tx.execute(status -> {
                int updated = jdbcTemplate.update("""
                        UPDATE upload_sessions
                        SET session_state = 'EXPIRED',
                            fencing_token = fencing_token + 1,
                            lease_expires_at = NULL,
                            last_error_code = 'SESSION_EXPIRED',
                            updated_at = GREATEST(updated_at, ?)
                        WHERE upload_id = ? AND owner_user_id = ?
                          AND session_state IN ('INITIATING', 'UPLOADING')
                          AND expires_at <= ?
                        """, ts, uploadId, ownerId, ts);
                if (updated != 1) {
                    return false;
                }
                multipartService.enqueueJobIfAbsent(
                        "UPLOAD_EXPIRY", "UPLOAD_SESSION", uploadId, "{\"reason\":\"INACTIVITY_EXPIRY\"}", ts);
                activityService.recordMultipartEvent(
                        ownerId,
                        (UUID) r.get("target_file_id"),
                        (UUID) r.get("target_version_id"),
                        uploadId,
                        (String) r.get("declared_filename"),
                        ActivityEventType.MULTIPART_UPLOAD_EXPIRED,
                        null, null, "SESSION_EXPIRED");
                return true;
            });
            if (Boolean.TRUE.equals(transitioned)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Reconciles COMPLETING sessions whose lease expired (unknown completion outcome) using GET
     * (never ambiguous HEAD 404!). If assembled object exists, advances to PENDING_VERIFICATION;
     * if CONFIRMED_ABSENT, safely returns to UPLOADING (or expires if past 24h).
     */
    int reconcileStaleCompletingSessions() {
        ObjectStoragePort objStorage = objectStorageProvider.getIfAvailable();
        if (objStorage == null) {
            return 0;
        }
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        List<Map<String, Object>> stale = jdbcTemplate.queryForList("""
                SELECT upload_id, owner_user_id, object_key, fencing_token, expires_at
                FROM upload_sessions
                WHERE upload_mode = 'MULTIPART'
                  AND session_state = 'COMPLETING'
                  AND lease_expires_at IS NOT NULL
                  AND lease_expires_at < ?
                ORDER BY lease_expires_at ASC
                LIMIT 10
                """, ts);

        int reconciled = 0;
        for (Map<String, Object> r : stale) {
            UUID uploadId = (UUID) r.get("upload_id");
            UUID ownerId = (UUID) r.get("owner_user_id");
            String objectKey = (String) r.get("object_key");
            long oldToken = ((Number) r.get("fencing_token")).longValue();
            Instant expiresAt = ((Timestamp) r.get("expires_at")).toInstant();

            StorageResult<?> getRes = objStorage.getObject(objectKey);
            if (getRes.isSuccess()) {
                try (var ignored = (AutoCloseable) getRes.value()) {
                } catch (Exception ignored) {
                }
                Boolean moved = tx.execute(status -> {
                    int updated = jdbcTemplate.update("""
                            UPDATE upload_sessions
                            SET session_state = 'PENDING_VERIFICATION',
                                fencing_token = fencing_token + 1,
                                lease_expires_at = NULL,
                                last_error_code = NULL,
                                updated_at = GREATEST(updated_at, ?)
                            WHERE upload_id = ? AND owner_user_id = ?
                              AND session_state = 'COMPLETING' AND fencing_token = ?
                            """, ts, uploadId, ownerId, oldToken);
                    if (updated == 1) {
                        multipartService.enqueueJobIfAbsent(
                                "UPLOAD_VERIFICATION", "UPLOAD_SESSION", uploadId,
                                "{\"reason\":\"RECONCILED_COMPLETING\"}", ts);
                        return true;
                    }
                    return false;
                });
                if (Boolean.TRUE.equals(moved)) {
                    reconciled++;
                }
            } else if (getRes.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                String nextState = now.isBefore(expiresAt) ? "UPLOADING" : "EXPIRED";
                Boolean moved = tx.execute(status -> {
                    int updated = jdbcTemplate.update("""
                            UPDATE upload_sessions
                            SET session_state = ?,
                                fencing_token = fencing_token + 1,
                                lease_expires_at = NULL,
                                last_error_code = ?,
                                updated_at = GREATEST(updated_at, ?)
                            WHERE upload_id = ? AND owner_user_id = ?
                              AND session_state = 'COMPLETING' AND fencing_token = ?
                            """, nextState,
                            "EXPIRED".equals(nextState) ? "SESSION_EXPIRED" : "COMPLETION_RECOVERED_ABSENT",
                            ts, uploadId, ownerId, oldToken);
                    if (updated == 1 && "EXPIRED".equals(nextState)) {
                        multipartService.enqueueJobIfAbsent(
                                "UPLOAD_EXPIRY", "UPLOAD_SESSION", uploadId,
                                "{\"reason\":\"EXPIRED_COMPLETING\"}", ts);
                    }
                    return updated == 1;
                });
                if (Boolean.TRUE.equals(moved)) {
                    reconciled++;
                }
            }
        }
        return reconciled;
    }

    int processCleanupJobs() {
        Instant now = nowMicros();
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseTs = Timestamp.from(now.plus(properties.leaseDuration()));
        int done = 0;

        for (int i = 0; i < properties.batchSize(); i++) {
            Map<String, Object> claimed = tx.execute(status -> {
                List<UUID> ids = jdbcTemplate.query("""
                        SELECT job_id FROM background_jobs
                        WHERE job_type = 'UPLOAD_EXPIRY'
                          AND job_state = 'PENDING'
                          AND next_run_at <= ?
                          AND attempts < max_attempts
                        ORDER BY next_run_at ASC, job_id ASC
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """, (rs, rowNum) -> rs.getObject(1, UUID.class), nowTs);
                if (ids.isEmpty()) {
                    return null;
                }
                UUID jobId = ids.get(0);
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'CLAIMED', fencing_token = fencing_token + 1,
                            lease_expires_at = ?, attempts = attempts + 1, updated_at = ?
                        WHERE job_id = ?
                        """, leaseTs, nowTs, jobId);
                return jdbcTemplate.queryForMap("""
                        SELECT job_id, target_id, fencing_token, attempts, max_attempts
                        FROM background_jobs WHERE job_id = ?
                        """, jobId);
            });
            if (claimed == null) {
                break;
            }
            UUID jobId = (UUID) claimed.get("job_id");
            UUID uploadId = (UUID) claimed.get("target_id");
            long token = ((Number) claimed.get("fencing_token")).longValue();
            int attempts = ((Number) claimed.get("attempts")).intValue();
            int maxAttempts = ((Number) claimed.get("max_attempts")).intValue();

            boolean ok = false;
            try {
                ok = multipartService.cleanupTerminalSessionNow(uploadId);
            } catch (RuntimeException ex) {
                log.warn("Multipart cleanup attempt failed (uploadId={}, ex={})",
                        uploadId, ex.getClass().getSimpleName());
            }
            if (ok) {
                done++;
            } else {
                Timestamp ts = Timestamp.from(nowMicros());
                if (attempts >= maxAttempts) {
                    jdbcTemplate.update("""
                            UPDATE background_jobs
                            SET job_state = 'FAILED', lease_expires_at = NULL,
                                last_error = 'CLEANUP_EXHAUSTED', updated_at = ?
                            WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                            """, ts, jobId, token);
                } else {
                    long backoff = Math.min(properties.maxBackoffSeconds(),
                            properties.baseBackoffSeconds() * (1L << Math.max(0, attempts - 1)));
                    jdbcTemplate.update("""
                            UPDATE background_jobs
                            SET job_state = 'PENDING', lease_expires_at = NULL,
                                next_run_at = ?, last_error = 'CLEANUP_RETRY', updated_at = ?
                            WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                            """, Timestamp.from(nowMicros().plus(Duration.ofSeconds(backoff))), ts, jobId, token);
                }
            }
        }
        return done;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
