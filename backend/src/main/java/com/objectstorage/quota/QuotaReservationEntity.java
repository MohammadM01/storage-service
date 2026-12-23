package com.objectstorage.quota;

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
 * JPA entity mapped to {@code quota_reservations} (source of truth: V4__init_uploads_and_reservations.sql).
 * Tracks exclusive upload/restore holds so reservation conversion and release are strictly once-only.
 */
@Entity
@Table(name = "quota_reservations")
class QuotaReservationEntity implements Persistable<UUID> {

    @Id
    @Column(name = "reservation_id", nullable = false, updatable = false)
    private UUID reservationId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "upload_id", updatable = false)
    private UUID uploadId;

    @Column(name = "source_version_id", updatable = false)
    private UUID sourceVersionId;

    @Column(name = "destination_version_id")
    private UUID destinationVersionId;

    @Column(name = "reserved_bytes", nullable = false, updatable = false)
    private long reservedBytes;

    @Enumerated(EnumType.STRING)
    @Column(name = "reservation_state", nullable = false)
    private QuotaReservationState reservationState;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean isNew = true;

    protected QuotaReservationEntity() {
        // Required by JPA specification.
    }

    private QuotaReservationEntity(UUID reservationId,
                                   UUID userId,
                                   UUID uploadId,
                                   UUID sourceVersionId,
                                   long reservedBytes,
                                   Instant createdAt) {
        this.reservationId = Objects.requireNonNull(reservationId, "reservationId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        if ((uploadId == null) == (sourceVersionId == null)) {
            throw new IllegalArgumentException("Exactly one of uploadId or sourceVersionId must be set");
        }
        if (reservedBytes <= 0L) {
            throw new IllegalArgumentException("reservedBytes must be positive");
        }
        this.uploadId = uploadId;
        this.sourceVersionId = sourceVersionId;
        this.reservedBytes = reservedBytes;
        this.reservationState = QuotaReservationState.HELD;
        this.resolvedAt = null;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null")
                .truncatedTo(ChronoUnit.MICROS);
        this.isNew = true;
    }

    static QuotaReservationEntity holdForUpload(UUID userId, UUID uploadId, long reservedBytes, Instant createdAt) {
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        return new QuotaReservationEntity(UUID.randomUUID(), userId, uploadId, null, reservedBytes, createdAt);
    }

    static QuotaReservationEntity holdForRestore(UUID userId, UUID sourceVersionId, long reservedBytes, Instant createdAt) {
        Objects.requireNonNull(sourceVersionId, "sourceVersionId must not be null");
        return new QuotaReservationEntity(UUID.randomUUID(), userId, null, sourceVersionId, reservedBytes, createdAt);
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return reservationId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getReservationId() {
        return reservationId;
    }

    UUID getUserId() {
        return userId;
    }

    UUID getUploadId() {
        return uploadId;
    }

    UUID getSourceVersionId() {
        return sourceVersionId;
    }

    UUID getDestinationVersionId() {
        return destinationVersionId;
    }

    long getReservedBytes() {
        return reservedBytes;
    }

    QuotaReservationState getReservationState() {
        return reservationState;
    }

    Instant getResolvedAt() {
        return resolvedAt;
    }

    Instant getCreatedAt() {
        return createdAt;
    }
}
