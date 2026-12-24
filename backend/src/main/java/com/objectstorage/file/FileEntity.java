package com.objectstorage.file;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * JPA entity mapped to {@code files} (source of truth: V3__init_files_and_versions.sql).
 *
 * Uses nullable {@code @Version Long lockVersion} so Spring Data JPA automatically identifies
 * newly created entities with application-generated UUIDv4 IDs as new ({@code lockVersion == null}),
 * executing {@code persist()} directly without needing {@code Persistable}.
 *
 * Scalar {@code ownerUserId} prevents cross-module JPA associations to {@code identity}.
 * Package-private to keep persistence internals encapsulated inside the {@code file} module.
 */
@Entity
@Table(name = "files")
class FileEntity {

    static final int MAX_DISPLAY_NAME_LENGTH = 255;

    @Id
    @Column(name = "file_id", nullable = false, updatable = false)
    private UUID fileId;

    @Column(name = "owner_user_id", nullable = false, updatable = false)
    private UUID ownerUserId;

    @Column(name = "folder_id")
    private UUID folderId;

    @Column(name = "deleted_by_folder_id")
    private UUID deletedByFolderId;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Enumerated(EnumType.STRING)
    @Column(name = "file_state", nullable = false)
    private FileState fileState;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "purge_after")
    private Instant purgeAfter;

    // Nullable before first persist so Spring Data treats new entities with assigned UUIDs as new.
    @Version
    @Column(name = "lock_version", nullable = false)
    private Long lockVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected FileEntity() {
        // Required by JPA specification.
    }

    private FileEntity(UUID fileId, UUID ownerUserId, UUID folderId, String displayName, Instant createdAt) {
        this.fileId = Objects.requireNonNull(fileId, "fileId must not be null");
        this.ownerUserId = Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        this.folderId = folderId;
        this.deletedByFolderId = null;
        this.displayName = validateDisplayName(displayName);
        this.fileState = FileState.PENDING_CREATION;
        this.deletedAt = null;
        this.purgeAfter = null;
        this.lockVersion = null;
        this.createdAt = truncateToMicros(createdAt, "createdAt");
        this.updatedAt = this.createdAt;
    }

    static FileEntity createPending(UUID ownerUserId, String displayName, Instant createdAt) {
        return new FileEntity(UUID.randomUUID(), ownerUserId, null, displayName, createdAt);
    }

    static FileEntity createPending(UUID ownerUserId, UUID folderId, String displayName, Instant createdAt) {
        return new FileEntity(UUID.randomUUID(), ownerUserId, folderId, displayName, createdAt);
    }

    // --- Guarded Lifecycle Transitions ---

    void activate(Instant at) {
        if (this.fileState != FileState.PENDING_CREATION) {
            throw new IllegalStateException("Only PENDING_CREATION files can be activated; current=" + this.fileState);
        }
        Instant ts = validateTimestamp(at);
        this.fileState = FileState.ACTIVE;
        this.updatedAt = ts;
    }

    void markFailed(Instant at) {
        if (this.fileState != FileState.PENDING_CREATION) {
            throw new IllegalStateException("Only PENDING_CREATION files can be marked FAILED; current=" + this.fileState);
        }
        Instant ts = validateTimestamp(at);
        this.fileState = FileState.FAILED;
        this.updatedAt = ts;
    }

    void rename(String newDisplayName, Instant at) {
        if (this.fileState != FileState.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE files can be renamed; current=" + this.fileState);
        }
        String validated = validateDisplayName(newDisplayName);
        Instant ts = validateTimestamp(at);
        this.displayName = validated;
        this.updatedAt = ts;
    }

    void touchUpdatedAt(Instant at) {
        if (this.fileState != FileState.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE files can update modification time; current=" + this.fileState);
        }
        this.updatedAt = validateTimestamp(at);
    }

    void softDelete(Instant deletedAt, Instant purgeAfter) {
        if (this.fileState != FileState.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE files can be soft-deleted; current=" + this.fileState);
        }
        Instant deletedTs = validateTimestamp(deletedAt);
        Instant purgeTs = truncateToMicros(purgeAfter, "purgeAfter");
        if (purgeTs.isBefore(deletedTs)) {
            throw new IllegalArgumentException("purgeAfter must not precede deletedAt");
        }
        this.fileState = FileState.SOFT_DELETED;
        this.deletedAt = deletedTs;
        this.purgeAfter = purgeTs;
        this.updatedAt = deletedTs;
    }

    void restoreFromTrash(String resolvedDisplayName, Instant restoredAt) {
        if (this.fileState != FileState.SOFT_DELETED) {
            throw new IllegalStateException("Only SOFT_DELETED files can be restored; current=" + this.fileState);
        }
        String validated = validateDisplayName(resolvedDisplayName);
        Instant ts = validateTimestamp(restoredAt);
        this.displayName = validated;
        this.fileState = FileState.ACTIVE;
        this.deletedAt = null;
        this.purgeAfter = null;
        this.deletedByFolderId = null;
        this.updatedAt = ts;
    }

    void moveToRoot() {
        this.folderId = null;
    }

    void beginPurge(Instant startedAt) {
        if (this.fileState != FileState.ACTIVE && this.fileState != FileState.SOFT_DELETED) {
            throw new IllegalStateException(
                    "Only ACTIVE or SOFT_DELETED files can begin purge; current=" + this.fileState);
        }
        Instant ts = validateTimestamp(startedAt);
        this.fileState = FileState.PENDING_PURGE;
        this.updatedAt = ts;
    }

    void markPurged(Instant completedAt) {
        if (this.fileState != FileState.PENDING_PURGE) {
            throw new IllegalStateException("Only PENDING_PURGE files can be marked PURGED; current=" + this.fileState);
        }
        Instant ts = validateTimestamp(completedAt);
        this.fileState = FileState.PURGED;
        this.updatedAt = ts;
    }

    // --- Validation Helpers ---

    private static String validateDisplayName(String displayName) {
        if (displayName == null) {
            throw new IllegalArgumentException("displayName must not be null");
        }
        if (displayName.isEmpty() || !displayName.trim().equals(displayName)) {
            throw new IllegalArgumentException("displayName must not be blank or have leading/trailing whitespace");
        }
        if (displayName.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new IllegalArgumentException("displayName length must not exceed " + MAX_DISPLAY_NAME_LENGTH);
        }
        return displayName;
    }

    private Instant validateTimestamp(Instant value) {
        Instant ts = truncateToMicros(value, "updatedAt");
        if (ts.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException("updatedAt must not precede previous updatedAt");
        }
        return ts;
    }

    private static Instant truncateToMicros(Instant value, String name) {
        return Objects.requireNonNull(value, name + " must not be null")
                .truncatedTo(ChronoUnit.MICROS);
    }

    // --- Read-Only Accessors ---

    UUID getFileId() {
        return fileId;
    }

    UUID getOwnerUserId() {
        return ownerUserId;
    }

    UUID getFolderId() {
        return folderId;
    }

    UUID getDeletedByFolderId() {
        return deletedByFolderId;
    }

    String getDisplayName() {
        return displayName;
    }

    FileState getFileState() {
        return fileState;
    }

    Instant getDeletedAt() {
        return deletedAt;
    }

    Instant getPurgeAfter() {
        return purgeAfter;
    }

    Long getLockVersion() {
        return lockVersion;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getUpdatedAt() {
        return updatedAt;
    }

    // --- Proxy-Safe Identity Equality ---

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
        return ((FileEntity) entity).fileId;
    }

    @Override
    public String toString() {
        return "FileEntity{fileId=" + fileId + ", fileState=" + fileState + ", lockVersion=" + lockVersion + "}";
    }
}
