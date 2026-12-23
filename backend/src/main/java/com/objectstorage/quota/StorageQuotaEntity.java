package com.objectstorage.quota;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
 * JPA entity mapped to {@code storage_quotas} (source of truth: V1__init_identity_and_quota.sql).
 *
 * Represents the 1:1 lockable quota ledger for a user using a scalar {@code UUID} primary/foreign
 * key (no cross-module {@code UserEntity} association). Concurrency is controlled via pessimistic
 * row locking ({@code PESSIMISTIC_WRITE}), so no {@code @Version} column is used.
 *
 * Uses primitive {@code long} byte counters because all database columns are {@code BIGINT NOT NULL},
 * preventing null-unboxing bugs and enforcing overflow-safe exact arithmetic in domain methods.
 *
 * Package-private to keep persistence internals encapsulated inside the {@code quota} module.
 * Entity-local accounting methods validate balance and overflow invariants, but they cannot
 * independently guarantee exactly-once business execution (e.g., preventing duplicate release
 * of the same reservation) — that responsibility belongs to future transactional services using
 * {@code quota_reservations} and conditional state transitions.
 */
@Entity
@Table(name = "storage_quotas")
class StorageQuotaEntity implements Persistable<UUID> {

    /** Approved default per-user storage limit: 2 GiB = 2,147,483,648 bytes (exact binary unit). */
    static final long DEFAULT_MAX_QUOTA_BYTES = 2L * 1024L * 1024L * 1024L;

    /** Sanity ceiling for admin-configured per-user quota: 1 TiB. */
    static final long MAX_CONFIGURABLE_QUOTA_BYTES = 1024L * 1024L * 1024L * 1024L;

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "max_quota_bytes", nullable = false)
    private long maxQuotaBytes;

    @Column(name = "active_bytes", nullable = false)
    private long activeBytes;

    @Column(name = "historical_bytes", nullable = false)
    private long historicalBytes;

    @Column(name = "recycle_bin_bytes", nullable = false)
    private long recycleBinBytes;

    @Column(name = "pending_cleanup_bytes", nullable = false)
    private long pendingCleanupBytes;

    @Column(name = "reserved_bytes", nullable = false)
    private long reservedBytes;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    // Not persisted; directs Spring Data save() to call persist() on newly initialized rows
    // whose user_id is already assigned, avoiding a wasted SELECT-before-INSERT round trip.
    @Transient
    private boolean isNew = true;

    protected StorageQuotaEntity() {
        // Required by JPA specification for reflective instantiation and proxies.
    }

    private StorageQuotaEntity(UUID userId, long maxQuotaBytes, Instant createdAt) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        if (maxQuotaBytes <= 0L) {
            throw new IllegalArgumentException("maxQuotaBytes must be positive");
        }
        this.maxQuotaBytes = maxQuotaBytes;
        this.activeBytes = 0L;
        this.historicalBytes = 0L;
        this.recycleBinBytes = 0L;
        this.pendingCleanupBytes = 0L;
        this.reservedBytes = 0L;
        this.updatedAt = truncateToMicros(createdAt, "createdAt");
        this.isNew = true;
    }

    /**
     * Initializes a new quota record with the approved 2 GiB default limit and zero usage.
     */
    static StorageQuotaEntity initializeDefault(UUID userId, Instant createdAt) {
        return initialize(userId, DEFAULT_MAX_QUOTA_BYTES, createdAt);
    }

    /**
     * Initializes a new quota record with a caller-specified positive limit and zero usage.
     */
    static StorageQuotaEntity initialize(UUID userId, long maxQuotaBytes, Instant createdAt) {
        return new StorageQuotaEntity(userId, maxQuotaBytes, createdAt);
    }

    // --- Derived Queries ---

    long getTotalAccountedBytes() {
        return sumChecked(
                activeBytes,
                historicalBytes,
                recycleBinBytes,
                pendingCleanupBytes,
                reservedBytes
        );
    }

    long getAvailableBytes() {
        return Math.subtractExact(maxQuotaBytes, getTotalAccountedBytes());
    }

    boolean canReserve(long bytes) {
        requirePositive(bytes, "bytes");
        return bytes <= getAvailableBytes();
    }

    // --- Reservation Lifecycle ---

    void reserve(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > getAvailableBytes()) {
            throw new IllegalStateException(
                    "Insufficient available quota: requested=" + bytes + ", available=" + getAvailableBytes());
        }
        long nextReserved = Math.addExact(reservedBytes, bytes);
        applyBuckets(activeBytes, historicalBytes, recycleBinBytes, pendingCleanupBytes, nextReserved, ts);
    }

    void releaseReservation(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > reservedBytes) {
            throw new IllegalStateException(
                    "Cannot release more than reserved: requested=" + bytes + ", reserved=" + reservedBytes);
        }
        long nextReserved = Math.subtractExact(reservedBytes, bytes);
        applyBuckets(activeBytes, historicalBytes, recycleBinBytes, pendingCleanupBytes, nextReserved, ts);
    }

    /**
     * Moves reserved bytes into active usage without double charging the user.
     */
    void convertReservationToActive(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > reservedBytes) {
            throw new IllegalStateException(
                    "Cannot convert more than reserved: requested=" + bytes + ", reserved=" + reservedBytes);
        }
        long nextReserved = Math.subtractExact(reservedBytes, bytes);
        long nextActive = Math.addExact(activeBytes, bytes);
        applyBuckets(nextActive, historicalBytes, recycleBinBytes, pendingCleanupBytes, nextReserved, ts);
    }

    // --- Versioning Accounting ---

    /**
     * Moves current active version bytes into historical usage.
     */
    void moveActiveToHistorical(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > activeBytes) {
            throw new IllegalStateException(
                    "Cannot move more than active bytes to historical: requested=" + bytes + ", active=" + activeBytes);
        }
        long nextActive = Math.subtractExact(activeBytes, bytes);
        long nextHistorical = Math.addExact(historicalBytes, bytes);
        applyBuckets(nextActive, nextHistorical, recycleBinBytes, pendingCleanupBytes, reservedBytes, ts);
    }

    /**
     * Atomically replaces the active version during finalization of a new version or restore:
     * moves {@code previousActiveBytes} from active to historical and converts
     * {@code reservedIncomingBytes} from reserved to active. Total accounted bytes are unchanged.
     */
    void replaceActiveVersion(long previousActiveBytes, long reservedIncomingBytes, Instant at) {
        requirePositive(previousActiveBytes, "previousActiveBytes");
        requirePositive(reservedIncomingBytes, "reservedIncomingBytes");
        Instant ts = validateTimestamp(at);
        if (previousActiveBytes > activeBytes) {
            throw new IllegalStateException(
                    "Cannot demote more than active bytes: requested=" + previousActiveBytes
                            + ", active=" + activeBytes);
        }
        if (reservedIncomingBytes > reservedBytes) {
            throw new IllegalStateException(
                    "Cannot convert more than reserved bytes: requested=" + reservedIncomingBytes
                            + ", reserved=" + reservedBytes);
        }
        long activeAfterDemote = Math.subtractExact(activeBytes, previousActiveBytes);
        long nextActive = Math.addExact(activeAfterDemote, reservedIncomingBytes);
        long nextHistorical = Math.addExact(historicalBytes, previousActiveBytes);
        long nextReserved = Math.subtractExact(reservedBytes, reservedIncomingBytes);
        applyBuckets(nextActive, nextHistorical, recycleBinBytes, pendingCleanupBytes, nextReserved, ts);
    }

    // --- Recycle Bin Accounting ---

    /**
     * Moves a soft-deleted file's active and historical bytes into recycle bin accounting.
     * Available storage remains unchanged.
     */
    void moveToRecycleBin(long activeToTrashBytes, long historicalToTrashBytes, Instant at) {
        requireNonNegative(activeToTrashBytes, "activeToTrashBytes");
        requireNonNegative(historicalToTrashBytes, "historicalToTrashBytes");
        long totalToTrash = Math.addExact(activeToTrashBytes, historicalToTrashBytes);
        requirePositive(totalToTrash, "totalToTrash");
        Instant ts = validateTimestamp(at);
        if (activeToTrashBytes > activeBytes) {
            throw new IllegalStateException(
                    "Cannot trash more than active bytes: requested=" + activeToTrashBytes
                            + ", active=" + activeBytes);
        }
        if (historicalToTrashBytes > historicalBytes) {
            throw new IllegalStateException(
                    "Cannot trash more than historical bytes: requested=" + historicalToTrashBytes
                            + ", historical=" + historicalBytes);
        }
        long nextActive = Math.subtractExact(activeBytes, activeToTrashBytes);
        long nextHistorical = Math.subtractExact(historicalBytes, historicalToTrashBytes);
        long nextRecycleBin = Math.addExact(recycleBinBytes, totalToTrash);
        applyBuckets(nextActive, nextHistorical, nextRecycleBin, pendingCleanupBytes, reservedBytes, ts);
    }

    /**
     * Restores a file's active and historical bytes from recycle bin accounting.
     * Available storage remains unchanged.
     */
    void restoreFromRecycleBin(long activeToRestoreBytes, long historicalToRestoreBytes, Instant at) {
        requireNonNegative(activeToRestoreBytes, "activeToRestoreBytes");
        requireNonNegative(historicalToRestoreBytes, "historicalToRestoreBytes");
        long totalToRestore = Math.addExact(activeToRestoreBytes, historicalToRestoreBytes);
        requirePositive(totalToRestore, "totalToRestore");
        Instant ts = validateTimestamp(at);
        if (totalToRestore > recycleBinBytes) {
            throw new IllegalStateException(
                    "Cannot restore more than recycle bin bytes: requested=" + totalToRestore
                            + ", recycleBin=" + recycleBinBytes);
        }
        long nextRecycleBin = Math.subtractExact(recycleBinBytes, totalToRestore);
        long nextActive = Math.addExact(activeBytes, activeToRestoreBytes);
        long nextHistorical = Math.addExact(historicalBytes, historicalToRestoreBytes);
        applyBuckets(nextActive, nextHistorical, nextRecycleBin, pendingCleanupBytes, reservedBytes, ts);
    }

    // --- Physical Cleanup Accounting ---

    /**
     * Transfers pruned historical version bytes into pending cleanup.
     * Available storage remains unchanged until physical deletion or absence is confirmed.
     */
    void moveHistoricalToPendingCleanup(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > historicalBytes) {
            throw new IllegalStateException(
                    "Cannot move more than historical bytes to cleanup: requested=" + bytes
                            + ", historical=" + historicalBytes);
        }
        long nextHistorical = Math.subtractExact(historicalBytes, bytes);
        long nextPendingCleanup = Math.addExact(pendingCleanupBytes, bytes);
        applyBuckets(activeBytes, nextHistorical, recycleBinBytes, nextPendingCleanup, reservedBytes, ts);
    }

    /**
     * Transfers an active file's active and historical bytes directly into pending cleanup
     * upon manual permanent deletion. Available storage remains unchanged until confirmed cleanup.
     */
    void moveFileToPendingCleanup(long activeToCleanupBytes, long historicalToCleanupBytes, Instant at) {
        requireNonNegative(activeToCleanupBytes, "activeToCleanupBytes");
        requireNonNegative(historicalToCleanupBytes, "historicalToCleanupBytes");
        long totalToCleanup = Math.addExact(activeToCleanupBytes, historicalToCleanupBytes);
        requirePositive(totalToCleanup, "totalToCleanup");
        Instant ts = validateTimestamp(at);
        if (activeToCleanupBytes > activeBytes) {
            throw new IllegalStateException(
                    "Cannot move more than active bytes to cleanup: requested=" + activeToCleanupBytes
                            + ", active=" + activeBytes);
        }
        if (historicalToCleanupBytes > historicalBytes) {
            throw new IllegalStateException(
                    "Cannot move more than historical bytes to cleanup: requested=" + historicalToCleanupBytes
                            + ", historical=" + historicalBytes);
        }
        long nextActive = Math.subtractExact(activeBytes, activeToCleanupBytes);
        long nextHistorical = Math.subtractExact(historicalBytes, historicalToCleanupBytes);
        long nextPendingCleanup = Math.addExact(pendingCleanupBytes, totalToCleanup);
        applyBuckets(nextActive, nextHistorical, recycleBinBytes, nextPendingCleanup, reservedBytes, ts);
    }

    /**
     * Transfers soft-deleted bytes from the recycle bin into pending cleanup upon permanent
     * deletion or 7-day retention expiry. Available storage remains unchanged until confirmed cleanup.
     */
    void moveRecycleBinToPendingCleanup(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > recycleBinBytes) {
            throw new IllegalStateException(
                    "Cannot move more than recycle bin bytes to cleanup: requested=" + bytes
                            + ", recycleBin=" + recycleBinBytes);
        }
        long nextRecycleBin = Math.subtractExact(recycleBinBytes, bytes);
        long nextPendingCleanup = Math.addExact(pendingCleanupBytes, bytes);
        applyBuckets(activeBytes, historicalBytes, nextRecycleBin, nextPendingCleanup, reservedBytes, ts);
    }

    /**
     * Releases bytes from pending cleanup after confirmed object deletion or confirmed absence.
     * Caller (future authorized cleanup workflow) must enforce single-release via conditional state transition.
     */
    void releasePendingCleanup(long bytes, Instant at) {
        requirePositive(bytes, "bytes");
        Instant ts = validateTimestamp(at);
        if (bytes > pendingCleanupBytes) {
            throw new IllegalStateException(
                    "Cannot release more than pending cleanup bytes: requested=" + bytes
                            + ", pendingCleanup=" + pendingCleanupBytes);
        }
        long nextPendingCleanup = Math.subtractExact(pendingCleanupBytes, bytes);
        applyBuckets(activeBytes, historicalBytes, recycleBinBytes, nextPendingCleanup, reservedBytes, ts);
    }

    /**
     * Updates the user's storage quota limit. Refuses values below currently accounted bytes
     * (active + historical + recycle bin + pending cleanup + reserved).
     */
    void updateMaxQuotaBytes(long newMaxQuotaBytes, Instant at) {
        requirePositive(newMaxQuotaBytes, "newMaxQuotaBytes");
        if (newMaxQuotaBytes > MAX_CONFIGURABLE_QUOTA_BYTES) {
            throw new IllegalArgumentException(
                    "newMaxQuotaBytes must not exceed " + MAX_CONFIGURABLE_QUOTA_BYTES);
        }
        Instant ts = validateTimestamp(at);
        long totalAccounted = getTotalAccountedBytes();
        if (newMaxQuotaBytes < totalAccounted) {
            throw new IllegalStateException(
                    "Cannot reduce quota below accounted usage: requested=" + newMaxQuotaBytes
                            + ", accounted=" + totalAccounted);
        }
        this.maxQuotaBytes = newMaxQuotaBytes;
        this.updatedAt = ts;
    }

    // --- Validation & Atomic State Commit ---

    private void applyBuckets(long nextActive,
                              long nextHistorical,
                              long nextRecycleBin,
                              long nextPendingCleanup,
                              long nextReserved,
                              Instant timestamp) {
        if (nextActive < 0L || nextHistorical < 0L || nextRecycleBin < 0L
                || nextPendingCleanup < 0L || nextReserved < 0L) {
            throw new IllegalStateException("Storage quota buckets must not be negative");
        }
        long total = sumChecked(nextActive, nextHistorical, nextRecycleBin, nextPendingCleanup, nextReserved);
        if (total > this.maxQuotaBytes) {
            throw new IllegalStateException(
                    "Quota limit exceeded: total=" + total + ", maxQuotaBytes=" + this.maxQuotaBytes);
        }
        this.activeBytes = nextActive;
        this.historicalBytes = nextHistorical;
        this.recycleBinBytes = nextRecycleBin;
        this.pendingCleanupBytes = nextPendingCleanup;
        this.reservedBytes = nextReserved;
        this.updatedAt = timestamp;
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

    private static void requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private static void requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
    }

    private static long sumChecked(long active,
                                   long historical,
                                   long recycleBin,
                                   long pendingCleanup,
                                   long reserved) {
        long s = Math.addExact(active, historical);
        s = Math.addExact(s, recycleBin);
        s = Math.addExact(s, pendingCleanup);
        return Math.addExact(s, reserved);
    }

    // --- Persistable & Lifecycle ---

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return userId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    // --- Read-Only Accessors ---

    UUID getUserId() {
        return userId;
    }

    long getMaxQuotaBytes() {
        return maxQuotaBytes;
    }

    long getActiveBytes() {
        return activeBytes;
    }

    long getHistoricalBytes() {
        return historicalBytes;
    }

    long getRecycleBinBytes() {
        return recycleBinBytes;
    }

    long getPendingCleanupBytes() {
        return pendingCleanupBytes;
    }

    long getReservedBytes() {
        return reservedBytes;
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
        return ((StorageQuotaEntity) entity).userId;
    }

    @Override
    public String toString() {
        return "StorageQuotaEntity{userId=" + userId
                + ", maxQuotaBytes=" + maxQuotaBytes
                + ", activeBytes=" + activeBytes
                + ", historicalBytes=" + historicalBytes
                + ", recycleBinBytes=" + recycleBinBytes
                + ", pendingCleanupBytes=" + pendingCleanupBytes
                + ", reservedBytes=" + reservedBytes + "}";
    }
}
