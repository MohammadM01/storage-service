package com.objectstorage.job;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Minimal durable job record mapped to {@code background_jobs} (V5__init_sharing_and_jobs.sql).
 * Production polling/worker execution is deferred; this entity ensures failed or uncertain
 * uploads persist durable recovery jobs inside PostgreSQL atomically.
 */
@Entity
@Table(name = "background_jobs")
class BackgroundJobEntity implements Persistable<UUID> {

    @Id
    @Column(name = "job_id", nullable = false, updatable = false)
    private UUID jobId;

    @Column(name = "job_type", nullable = false, updatable = false)
    private String jobType;

    @Column(name = "target_type", nullable = false, updatable = false)
    private String targetType;

    @Column(name = "target_id", nullable = false, updatable = false)
    private UUID targetId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    private String payload;

    @Column(name = "job_state", nullable = false)
    private String jobState;

    @Column(name = "fencing_token", nullable = false)
    private long fencingToken;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(name = "next_run_at", nullable = false)
    private Instant nextRunAt;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean isNew = true;

    protected BackgroundJobEntity() {
    }

    static BackgroundJobEntity pendingObjectCleanup(UUID targetVersionId, String payloadJson, Instant now) {
        BackgroundJobEntity job = new BackgroundJobEntity();
        Instant ts = Objects.requireNonNull(now).truncatedTo(ChronoUnit.MICROS);
        job.jobId = UUID.randomUUID();
        job.jobType = "OBJECT_CLEANUP";
        job.targetType = "FILE_VERSION";
        job.targetId = Objects.requireNonNull(targetVersionId);
        job.payload = payloadJson != null ? payloadJson : "{}";
        job.jobState = "PENDING";
        job.fencingToken = 0L;
        job.leaseExpiresAt = null;
        job.attempts = 0;
        job.maxAttempts = 3;
        job.nextRunAt = ts;
        job.lastError = null;
        job.createdAt = ts;
        job.updatedAt = ts;
        job.isNew = true;
        return job;
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return jobId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getJobId() {
        return jobId;
    }
}
