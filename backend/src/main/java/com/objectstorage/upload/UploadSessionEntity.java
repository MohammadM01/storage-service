package com.objectstorage.upload;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * JPA entity mapped to {@code upload_sessions} (source of truth: V4__init_uploads_and_reservations.sql).
 *
 * Uses {@link Persistable} because {@code fencing_token} is an explicit monotonic ownership guard
 * enforced via conditional state transitions, NOT a JPA {@code @Version} field.
 *
 * {@link #toString()} intentionally excludes {@code objectKey} and {@code idempotencyKey}.
 */
@Entity
@Table(name = "upload_sessions")
class UploadSessionEntity implements Persistable<UUID> {

    @Id
    @Column(name = "upload_id", nullable = false, updatable = false)
    private UUID uploadId;

    @Column(name = "owner_user_id", nullable = false, updatable = false)
    private UUID ownerUserId;

    @Column(name = "actor_user_id")
    private UUID actorUserId;

    @Column(name = "collaborative_upload", nullable = false)
    private boolean collaborativeUpload;

    @Column(name = "destination_folder_id")
    private UUID destinationFolderId;

    @Column(name = "target_file_id")
    private UUID targetFileId;

    @Column(name = "target_version_id")
    private UUID targetVersionId;

    @Column(name = "provider_upload_id")
    private String providerUploadId;

    @Column(name = "object_key", nullable = false, updatable = false)
    private String objectKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "upload_mode", nullable = false, updatable = false)
    private UploadMode uploadMode;

    @Column(name = "expected_size_bytes", nullable = false, updatable = false)
    private long expectedSizeBytes;

    @Column(name = "part_size_bytes", updatable = false)
    private Integer partSizeBytes;

    @Column(name = "expected_sha256_hex", updatable = false)
    private String expectedSha256Hex;

    @Column(name = "declared_content_type")
    private String declaredContentType;

    @Column(name = "expected_active_version_id")
    private UUID expectedActiveVersionId;

    @Column(name = "expected_lock_version")
    private Long expectedLockVersion;

    @Column(name = "total_parts")
    private Integer totalParts;

    @Column(name = "network_bytes_transferred", nullable = false)
    private long networkBytesTransferred;

    @Column(name = "last_error_code")
    private String lastErrorCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "duplicate_policy", nullable = false, updatable = false)
    private DuplicatePolicy duplicatePolicy;

    @Column(name = "declared_filename", nullable = false, updatable = false)
    private String declaredFilename;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, updatable = false)
    private String requestFingerprint;

    @Enumerated(EnumType.STRING)
    @Column(name = "session_state", nullable = false)
    private UploadSessionState sessionState;

    @Column(name = "fencing_token", nullable = false)
    private long fencingToken;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "last_activity_at", nullable = false)
    private Instant lastActivityAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean isNew = true;

    protected UploadSessionEntity() {
        // Required by JPA specification.
    }

    private UploadSessionEntity(UUID uploadId,
                                UUID ownerUserId,
                                UUID targetFileId,
                                UUID targetVersionId,
                                String objectKey,
                                long expectedSizeBytes,
                                String expectedSha256Hex,
                                DuplicatePolicy duplicatePolicy,
                                String declaredFilename,
                                String idempotencyKey,
                                String requestFingerprint,
                                Instant createdAt,
                                Instant leaseExpiresAt,
                                Instant expiresAt) {
        this.uploadId = Objects.requireNonNull(uploadId, "uploadId must not be null");
        this.ownerUserId = Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (targetVersionId != null && targetFileId == null) {
            throw new IllegalArgumentException("targetVersionId requires targetFileId");
        }
        this.targetFileId = targetFileId;
        this.targetVersionId = targetVersionId;
        this.providerUploadId = null; // SIMPLE uploads must never carry a provider multipart ID.
        this.objectKey = Objects.requireNonNull(objectKey, "objectKey must not be null");
        this.uploadMode = UploadMode.SIMPLE;
        if (expectedSizeBytes <= 0L) {
            throw new IllegalArgumentException("expectedSizeBytes must be positive");
        }
        this.expectedSizeBytes = expectedSizeBytes;
        this.partSizeBytes = null;
        this.expectedSha256Hex = expectedSha256Hex;
        this.duplicatePolicy = Objects.requireNonNull(duplicatePolicy, "duplicatePolicy must not be null");
        this.declaredFilename = Objects.requireNonNull(declaredFilename, "declaredFilename must not be null");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        this.requestFingerprint = Objects.requireNonNull(requestFingerprint, "requestFingerprint must not be null");
        this.sessionState = UploadSessionState.UPLOADING;
        this.fencingToken = 1L;
        this.createdAt = truncate(createdAt, "createdAt");
        this.updatedAt = this.createdAt;
        this.lastActivityAt = this.createdAt;
        this.leaseExpiresAt = leaseExpiresAt != null ? truncate(leaseExpiresAt, "leaseExpiresAt") : null;
        this.expiresAt = truncate(expiresAt, "expiresAt");
        if (!this.expiresAt.isAfter(this.createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        if (this.leaseExpiresAt != null && this.leaseExpiresAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("leaseExpiresAt must not precede createdAt");
        }
        this.isNew = true;
    }

    static UploadSessionEntity startSimpleUpload(UUID ownerUserId,
                                                 UUID targetFileId,
                                                 UUID targetVersionId,
                                                 String objectKey,
                                                 long expectedSizeBytes,
                                                 String expectedSha256Hex,
                                                 DuplicatePolicy duplicatePolicy,
                                                 String declaredFilename,
                                                 String idempotencyKey,
                                                 String requestFingerprint,
                                                 Instant now,
                                                 Instant leaseExpiresAt,
                                                 Instant expiresAt) {
        return new UploadSessionEntity(
                UUID.randomUUID(),
                ownerUserId,
                targetFileId,
                targetVersionId,
                objectKey,
                expectedSizeBytes,
                expectedSha256Hex,
                duplicatePolicy,
                declaredFilename,
                idempotencyKey,
                requestFingerprint,
                now,
                leaseExpiresAt,
                expiresAt);
    }

    static UploadSessionEntity startMultipartUpload(UUID ownerUserId,
                                                    UUID targetFileId,
                                                    UUID targetVersionId,
                                                    String objectKey,
                                                    long expectedSizeBytes,
                                                    int partSizeBytes,
                                                    int totalParts,
                                                    String expectedSha256Hex,
                                                    String declaredContentType,
                                                    UUID expectedActiveVersionId,
                                                    Long expectedLockVersion,
                                                    DuplicatePolicy duplicatePolicy,
                                                    String declaredFilename,
                                                    String idempotencyKey,
                                                    String requestFingerprint,
                                                    Instant now,
                                                    Instant leaseExpiresAt,
                                                    Instant expiresAt) {
        UploadSessionEntity entity = new UploadSessionEntity(
                UUID.randomUUID(),
                ownerUserId,
                targetFileId,
                targetVersionId,
                objectKey,
                expectedSizeBytes,
                expectedSha256Hex,
                duplicatePolicy,
                declaredFilename,
                idempotencyKey,
                requestFingerprint,
                now,
                leaseExpiresAt,
                expiresAt);
        entity.uploadMode = UploadMode.MULTIPART;
        entity.partSizeBytes = partSizeBytes;
        entity.totalParts = totalParts;
        entity.declaredContentType = declaredContentType;
        entity.expectedActiveVersionId = expectedActiveVersionId;
        entity.expectedLockVersion = expectedLockVersion;
        entity.sessionState = UploadSessionState.INITIATING;
        entity.networkBytesTransferred = 0L;
        return entity;
    }

    void markPendingScan(long expectedFencingToken, Instant now) {
        requireOwnedUploading(expectedFencingToken);
        if (this.targetFileId == null || this.targetVersionId == null) {
            throw new IllegalStateException("PENDING_SCAN upload session requires target file and version IDs");
        }
        Instant ts = monotonicNow(now);
        this.sessionState = UploadSessionState.PENDING_SCAN;
        this.leaseExpiresAt = null;
        this.lastActivityAt = ts;
        this.updatedAt = ts;
    }

    void complete(long expectedFencingToken, Instant now) {
        requireOwnedUploading(expectedFencingToken);
        if (this.targetFileId == null || this.targetVersionId == null) {
            throw new IllegalStateException("COMPLETED upload session requires target file and version IDs");
        }
        Instant ts = monotonicNow(now);
        this.sessionState = UploadSessionState.COMPLETED;
        this.leaseExpiresAt = null;
        this.lastActivityAt = ts;
        this.updatedAt = ts;
    }

    void markFailed(long expectedFencingToken, Instant now) {
        requireOwnedUploading(expectedFencingToken);
        Instant ts = monotonicNow(now);
        this.sessionState = UploadSessionState.FAILED;
        this.leaseExpiresAt = null;
        this.lastActivityAt = ts;
        this.updatedAt = ts;
    }

    private void requireOwnedUploading(long expectedFencingToken) {
        if (this.sessionState != UploadSessionState.UPLOADING) {
            throw new IllegalStateException(
                    "Upload session is not in UPLOADING state; current=" + this.sessionState);
        }
        if (this.fencingToken != expectedFencingToken) {
            throw new IllegalStateException("Stale fencing token cannot finalize upload session");
        }
    }

    private Instant monotonicNow(Instant value) {
        Instant ts = truncate(value, "updatedAt");
        return ts.isBefore(this.updatedAt) ? this.updatedAt : ts;
    }

    private static Instant truncate(Instant value, String name) {
        return Objects.requireNonNull(value, name + " must not be null").truncatedTo(ChronoUnit.MICROS);
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return uploadId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getUploadId() {
        return uploadId;
    }

    void markCollaborative(UUID actorUserId, UUID destinationFolderId) {
        this.actorUserId = Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        this.collaborativeUpload = true;
        this.destinationFolderId = destinationFolderId;
    }

    void setDestinationFolderId(UUID destinationFolderId) {
        this.destinationFolderId = destinationFolderId;
    }

    UUID getOwnerUserId() {
        return ownerUserId;
    }

    UUID getActorUserId() {
        return actorUserId;
    }

    boolean isCollaborativeUpload() {
        return collaborativeUpload;
    }

    UUID getDestinationFolderId() {
        return destinationFolderId;
    }

    UUID getExpectedActiveVersionId() {
        return expectedActiveVersionId;
    }

    Long getExpectedLockVersion() {
        return expectedLockVersion;
    }

    String getDeclaredContentType() {
        return declaredContentType;
    }

    Integer getTotalParts() {
        return totalParts;
    }

    long getNetworkBytesTransferred() {
        return networkBytesTransferred;
    }

    String getLastErrorCode() {
        return lastErrorCode;
    }

    UUID getTargetFileId() {
        return targetFileId;
    }

    UUID getTargetVersionId() {
        return targetVersionId;
    }

    String getObjectKey() {
        return objectKey;
    }

    UploadMode getUploadMode() {
        return uploadMode;
    }

    long getExpectedSizeBytes() {
        return expectedSizeBytes;
    }

    String getExpectedSha256Hex() {
        return expectedSha256Hex;
    }

    DuplicatePolicy getDuplicatePolicy() {
        return duplicatePolicy;
    }

    String getDeclaredFilename() {
        return declaredFilename;
    }

    String getIdempotencyKey() {
        return idempotencyKey;
    }

    String getRequestFingerprint() {
        return requestFingerprint;
    }

    UploadSessionState getSessionState() {
        return sessionState;
    }

    long getFencingToken() {
        return fencingToken;
    }

    Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    Instant getLastActivityAt() {
        return lastActivityAt;
    }

    Instant getExpiresAt() {
        return expiresAt;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getUpdatedAt() {
        return updatedAt;
    }

    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || Hibernate.getClassLazy(this) != Hibernate.getClassLazy(other)) {
            return false;
        }
        UUID thisId = extractId(this);
        return thisId != null && thisId.equals(extractId(other));
    }

    @Override
    public final int hashCode() {
        return Objects.hashCode(extractId(this));
    }

    private static UUID extractId(Object entity) {
        if (entity instanceof HibernateProxy proxy) {
            return (UUID) proxy.getHibernateLazyInitializer().getIdentifier();
        }
        return ((UploadSessionEntity) entity).uploadId;
    }

    @Override
    public String toString() {
        return "UploadSessionEntity{uploadId=" + uploadId
                + ", uploadMode=" + uploadMode
                + ", sessionState=" + sessionState
                + ", fencingToken=" + fencingToken + "}";
    }
}
