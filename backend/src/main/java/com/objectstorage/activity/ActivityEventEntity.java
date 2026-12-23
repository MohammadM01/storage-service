package com.objectstorage.activity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only record of genuine user transfer and file lifecycle activity.
 * Never stores secrets, tokens, internal object keys, signed URLs, or file bytes.
 */
@Entity
@Table(name = "activity_events")
class ActivityEventEntity implements Persistable<UUID> {

    @Id
    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "owner_user_id", nullable = false, updatable = false)
    private UUID ownerUserId;

    @Column(name = "file_id", updatable = false)
    private UUID fileId;

    @Column(name = "version_id", updatable = false)
    private UUID versionId;

    @Column(name = "upload_id", updatable = false)
    private UUID uploadId;

    @Column(name = "display_name", updatable = false)
    private String displayName;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, updatable = false)
    private ActivityEventType eventType;

    @Column(name = "bytes_transferred", updatable = false)
    private Long bytesTransferred;

    @Column(name = "duration_ms", updatable = false)
    private Long durationMs;

    @Column(name = "error_code", updatable = false)
    private String errorCode;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Transient
    private boolean isNew = true;

    protected ActivityEventEntity() {
        // Required by JPA.
    }

    ActivityEventEntity(UUID ownerUserId,
                        UUID fileId,
                        UUID versionId,
                        UUID uploadId,
                        String displayName,
                        ActivityEventType eventType,
                        Long bytesTransferred,
                        Long durationMs,
                        String errorCode,
                        Instant occurredAt) {
        this.eventId = UUID.randomUUID();
        this.ownerUserId = Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        this.fileId = fileId;
        this.versionId = versionId;
        this.uploadId = uploadId;
        this.displayName = truncate(displayName, 255);
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.bytesTransferred = bytesTransferred != null ? Math.max(0L, bytesTransferred) : null;
        this.durationMs = durationMs != null ? Math.max(0L, durationMs) : null;
        this.errorCode = truncate(errorCode, 64);
        this.occurredAt = Objects.requireNonNull(occurredAt, "occurredAt must not be null")
                .truncatedTo(ChronoUnit.MICROS);
        this.isNew = true;
    }

    private static String truncate(String val, int max) {
        if (val == null) {
            return null;
        }
        String trimmed = val.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return eventId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getEventId() {
        return eventId;
    }

    UUID getOwnerUserId() {
        return ownerUserId;
    }

    UUID getFileId() {
        return fileId;
    }

    UUID getVersionId() {
        return versionId;
    }

    UUID getUploadId() {
        return uploadId;
    }

    String getDisplayName() {
        return displayName;
    }

    ActivityEventType getEventType() {
        return eventType;
    }

    Long getBytesTransferred() {
        return bytesTransferred;
    }

    Long getDurationMs() {
        return durationMs;
    }

    String getErrorCode() {
        return errorCode;
    }

    Instant getOccurredAt() {
        return occurredAt;
    }
}
