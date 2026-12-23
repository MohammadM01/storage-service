package com.objectstorage.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Enqueues durable {@code OBJECT_CLEANUP} jobs idempotently inside the caller's existing DB tx.
 */
@Service
public class CleanupJobScheduler {

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    CleanupJobScheduler(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * Inserts a PENDING {@code OBJECT_CLEANUP} job for {@code versionId} unless an active
     * (PENDING or CLAIMED) job already exists for that version.
     *
     * @return {@code true} if a new job row was inserted; {@code false} if an active job already existed
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueueObjectCleanupIfAbsent(UUID versionId, String reasonCode) {
        Objects.requireNonNull(versionId, "versionId must not be null");
        String safeReason = (reasonCode == null || reasonCode.isBlank()) ? "UPLOAD_FAILED" : reasonCode;
        String payload = "{\"reason\":\"" + safeReason.replaceAll("[^A-Za-z0-9_\\-]", "") + "\"}";
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Timestamp ts = Timestamp.from(now);
        int inserted = jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, ?::jsonb,
                        'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                ON CONFLICT (job_type, target_type, target_id)
                WHERE job_state IN ('PENDING', 'CLAIMED')
                DO NOTHING
                """, UUID.randomUUID(), versionId, payload, ts, ts, ts);
        return inserted == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueueObjectCleanup(UUID versionId, String reasonCode) {
        enqueueObjectCleanupIfAbsent(versionId, reasonCode);
        return jdbcTemplate.queryForObject("""
                SELECT job_id FROM background_jobs
                WHERE job_type = 'OBJECT_CLEANUP'
                  AND target_type = 'FILE_VERSION'
                  AND target_id = ?
                  AND job_state IN ('PENDING', 'CLAIMED')
                """, UUID.class, versionId);
    }

    /**
     * Enqueues a durable {@code MALWARE_SCAN} job for a quarantined {@code PENDING} file version
     * inside the caller's existing database transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueueMalwareScanIfAbsent(UUID versionId, String payloadJson) {
        Objects.requireNonNull(versionId, "versionId must not be null");
        String safePayload = (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Timestamp ts = Timestamp.from(now);
        int inserted = jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, 'MALWARE_SCAN', 'FILE_VERSION', ?, ?::jsonb,
                        'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                ON CONFLICT (job_type, target_type, target_id)
                WHERE job_state IN ('PENDING', 'CLAIMED')
                DO NOTHING
                """, UUID.randomUUID(), versionId, safePayload, ts, ts, ts);
        return inserted == 1;
    }
}
