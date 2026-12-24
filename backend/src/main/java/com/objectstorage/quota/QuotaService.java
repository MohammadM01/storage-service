package com.objectstorage.quota;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.security.SecurityEventService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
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
 * Quota application service managing default quota init, read-only usage summaries,
 * admin quota updates, and atomic pessimistic-locked reservations/conversions/releases/bucket moves.
 *
 * Fixed global lock order (deadlock-free across all callers):
 * 1. User row in {@code storage_quotas} ({@code FOR UPDATE}).
 * 2. Singleton {@code platform_storage_config} row ({@code config_id = 1 FOR UPDATE})
 *    whenever total platform accounted bytes change.
 * 3. Mutations on {@code quota_reservations}.
 */
@Service
public class QuotaService {

    /** Conservative default platform budget: 7 GiB within a 10 GB cloud allowance. */
    public static final long DEFAULT_PLATFORM_BUDGET_BYTES = 7L * 1024L * 1024L * 1024L;
    public static final long MAX_CONFIGURABLE_QUOTA_BYTES = StorageQuotaEntity.MAX_CONFIGURABLE_QUOTA_BYTES;

    private final StorageQuotaRepository quotaRepository;
    private final QuotaReservationRepository reservationRepository;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private SecurityEventService securityEventService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }
    private final long defaultQuotaBytes;
    private final long configuredPlatformBudgetBytes;

    QuotaService(StorageQuotaRepository quotaRepository,
                 QuotaReservationRepository reservationRepository,
                 Clock clock) {
        this(quotaRepository, reservationRepository, null, clock,
                StorageQuotaEntity.DEFAULT_MAX_QUOTA_BYTES, DEFAULT_PLATFORM_BUDGET_BYTES);
    }

    @Autowired
    QuotaService(StorageQuotaRepository quotaRepository,
                 QuotaReservationRepository reservationRepository,
                 JdbcTemplate jdbcTemplate,
                 Clock clock,
                 @Value("${app.quota.default-bytes:2147483648}") long defaultQuotaBytes,
                 @Value("${app.quota.platform-budget-bytes:7516192768}") long configuredPlatformBudgetBytes) {
        this.quotaRepository = Objects.requireNonNull(quotaRepository, "quotaRepository must not be null");
        this.reservationRepository = Objects.requireNonNull(
                reservationRepository, "reservationRepository must not be null");
        this.jdbcTemplate = jdbcTemplate;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (defaultQuotaBytes <= 0L) {
            throw new IllegalArgumentException("app.quota.default-bytes must be positive");
        }
        if (configuredPlatformBudgetBytes <= 0L) {
            throw new IllegalArgumentException("app.quota.platform-budget-bytes must be positive");
        }
        this.defaultQuotaBytes = defaultQuotaBytes;
        this.configuredPlatformBudgetBytes = configuredPlatformBudgetBytes;
    }

    public record ReservationRef(UUID reservationId, long reservedBytes) {
    }

    public record QuotaUpdateResult(
            UUID userId,
            long previousQuotaBytes,
            long newQuotaBytes,
            long usedBytes,
            long reservedBytes,
            long availableBytes
    ) {
    }

    public record PlatformBudgetSnapshot(
            long maxPlatformBytes,
            long accountedBytes,
            long allocatedQuotaBytes,
            int warningThresholdPercent
    ) {
    }

    /**
     * Queues a default quota record (2 GiB unless overridden by {@code app.quota.default-bytes}).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long initializeDefaultQuota(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(userId, defaultQuotaBytes, clock.instant());
        StorageQuotaEntity saved = quotaRepository.save(quota);
        return saved.getMaxQuotaBytes();
    }

    /**
     * Reads the authenticated user's quota summary inside a read-only transaction
     * without acquiring any pessimistic write lock. Never silently creates missing rows.
     */
    @Transactional(readOnly = true)
    public QuotaSummary getQuotaSummary(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        StorageQuotaEntity quota = quotaRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException(
                        "Mandatory storage quota record is missing for authenticated user"));
        long totalAccounted = quota.getTotalAccountedBytes();
        long reserved = quota.getReservedBytes();
        long committed = Math.subtractExact(totalAccounted, reserved);
        return new QuotaSummary(
                quota.getMaxQuotaBytes(),
                committed,
                reserved,
                quota.getAvailableBytes(),
                quota.getUpdatedAt());
    }

    /**
     * Reads the current platform storage budget snapshot without write locks.
     */
    @Transactional(readOnly = true)
    public PlatformBudgetSnapshot getPlatformBudgetSnapshot() {
        if (jdbcTemplate == null) {
            return new PlatformBudgetSnapshot(configuredPlatformBudgetBytes, 0L, 0L, 80);
        }
        PlatformBudgetSnapshot snap = jdbcTemplate.queryForObject("""
                SELECT
                    p.max_platform_bytes,
                    p.accounted_bytes,
                    COALESCE((SELECT SUM(sq.max_quota_bytes) FROM storage_quotas sq), 0) AS allocated_quota_bytes
                FROM platform_storage_config p
                WHERE p.config_id = 1
                """,
                (rs, rowNum) -> new PlatformBudgetSnapshot(
                        rs.getLong("max_platform_bytes"),
                        rs.getLong("accounted_bytes"),
                        rs.getLong("allocated_quota_bytes"),
                        80));
        return snap != null ? snap : new PlatformBudgetSnapshot(configuredPlatformBudgetBytes, 0L, 0L, 80);
    }

    /**
     * Updates a user's individual storage quota atomically while refusing values below
     * currently accounted bytes (active + historical + recycle bin + pending cleanup + reserved).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public QuotaUpdateResult updateUserQuota(UUID userId, long newMaxQuotaBytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (newMaxQuotaBytes <= 0L || newMaxQuotaBytes > MAX_CONFIGURABLE_QUOTA_BYTES) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-quota",
                    "Invalid Storage Quota",
                    "Storage quota must be between 1 byte and 1 TiB.",
                    "INVALID_QUOTA");
        }
        StorageQuotaEntity quota = lockQuota(userId);
        long previousMax = quota.getMaxQuotaBytes();
        long totalAccounted = quota.getTotalAccountedBytes();
        if (newMaxQuotaBytes < totalAccounted) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "quota-below-usage",
                    "Quota Below Current Usage",
                    "Storage quota cannot be reduced below currently used and reserved bytes ("
                            + totalAccounted + " bytes).",
                    "QUOTA_BELOW_USAGE");
        }
        quota.updateMaxQuotaBytes(newMaxQuotaBytes, monotonicNow(quota));
        long reserved = quota.getReservedBytes();
        long committed = Math.subtractExact(totalAccounted, reserved);
        return new QuotaUpdateResult(
                userId, previousMax, quota.getMaxQuotaBytes(), committed, reserved, quota.getAvailableBytes());
    }

    /**
     * Atomically updates the configured platform budget ceiling on startup (preserving accounted bytes).
     */
    @Transactional
    public void syncConfiguredPlatformBudget() {
        if (jdbcTemplate == null) {
            return;
        }
        jdbcTemplate.update("""
                UPDATE platform_storage_config
                SET max_platform_bytes = ?, updated_at = ?
                WHERE config_id = 1 AND max_platform_bytes <> ?
                """,
                configuredPlatformBudgetBytes,
                Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)),
                configuredPlatformBudgetBytes);
    }

    /**
     * Atomically locks the user's quota row, validates per-user and platform-wide capacity,
     * reserves bytes on both ledgers, and inserts a HELD {@code quota_reservations} record.
     * Caller must already have persisted the parent {@code upload_sessions} row in this tx.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReservationRef reserveForUpload(UUID userId, UUID uploadId, long bytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        if (bytes <= 0L) {
            throw new IllegalArgumentException("bytes must be positive");
        }
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        if (!quota.canReserve(bytes)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "quota-exceeded",
                    "Storage Quota Exceeded",
                    "Available storage quota is insufficient for this upload.",
                    "QUOTA_EXCEEDED");
        }
        reservePlatformBudgetOrThrow(bytes, now);
        quota.reserve(bytes, now);
        QuotaReservationEntity reservation =
                QuotaReservationEntity.holdForUpload(userId, uploadId, bytes, now);
        reservationRepository.saveAndFlush(reservation);
        if (securityEventService != null) {
            long accounted = Math.max(0L, quota.getMaxQuotaBytes() - quota.getAvailableBytes());
            securityEventService.checkQuotaThresholds(userId, accounted, quota.getMaxQuotaBytes());
        }
        return new ReservationRef(reservation.getReservationId(), bytes);
    }

    /**
     * Conditionally converts a HELD upload reservation into active usage exactly once.
     * Prevents double conversion using affected-row check on {@code WHERE reservation_state = 'HELD'}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void convertUploadReservationToActive(UUID userId, UUID uploadId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        QuotaReservationEntity reservation = reservationRepository.findByUploadIdAndUserId(uploadId, userId)
                .orElseThrow(() -> new IllegalStateException("Upload quota reservation not found"));
        int updated = reservationRepository.markConvertedIfHeld(reservation.getReservationId(), userId, now);
        if (updated != 1) {
            throw new IllegalStateException("Upload quota reservation is no longer HELD");
        }
        quota.convertReservationToActive(reservation.getReservedBytes(), now);
    }

    /**
     * Conditionally releases a HELD upload reservation exactly once (only when no object was
     * committed or object cleanup is confirmed).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean releaseUploadReservationIfHeld(UUID userId, UUID uploadId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        var opt = reservationRepository.findByUploadIdAndUserId(uploadId, userId);
        if (opt.isEmpty() || opt.get().getReservationState() != QuotaReservationState.HELD) {
            return false;
        }
        QuotaReservationEntity reservation = opt.get();
        int updated = reservationRepository.markReleasedIfHeld(reservation.getReservationId(), userId, now);
        if (updated != 1) {
            return false;
        }
        quota.releaseReservation(reservation.getReservedBytes(), now);
        releasePlatformBudget(reservation.getReservedBytes(), now);
        return true;
    }

    /**
     * Atomically shifts a failed upload's reserved bytes to pending cleanup accounting so
     * charged quota stays held until confirmed physical removal or confirmed absence.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdReservationAsPendingCleanup(UUID userId, UUID uploadId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        QuotaReservationEntity reservation = reservationRepository.findByUploadIdAndUserId(uploadId, userId)
                .orElseThrow(() -> new IllegalStateException("Upload quota reservation not found"));
        int updated = reservationRepository.markConvertedIfHeld(reservation.getReservationId(), userId, now);
        if (updated != 1) {
            return;
        }
        quota.convertReservationToActive(reservation.getReservedBytes(), now);
        quota.moveFileToPendingCleanup(reservation.getReservedBytes(), 0L, now);
    }

    /**
     * Atomically shifts a soft-deleted file's active and historical bytes into recycle bin accounting.
     * Available storage remains unchanged.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void moveToRecycleBin(UUID userId, long activeBytes, long historicalBytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (activeBytes == 0L && historicalBytes == 0L) {
            return;
        }
        StorageQuotaEntity quota = lockQuota(userId);
        quota.moveToRecycleBin(activeBytes, historicalBytes, monotonicNow(quota));
    }

    /**
     * Atomically restores a file's active and historical bytes from recycle bin accounting.
     * Available storage remains unchanged.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void restoreFromRecycleBin(UUID userId, long activeBytes, long historicalBytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (activeBytes == 0L && historicalBytes == 0L) {
            return;
        }
        StorageQuotaEntity quota = lockQuota(userId);
        quota.restoreFromRecycleBin(activeBytes, historicalBytes, monotonicNow(quota));
    }

    /**
     * Atomically transfers recycle-bin bytes into pending cleanup when permanent deletion or
     * 7-day retention expiry begins. Available storage remains unchanged until physical cleanup.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void moveRecycleBinToPendingCleanup(UUID userId, long bytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (bytes == 0L) {
            return;
        }
        StorageQuotaEntity quota = lockQuota(userId);
        quota.moveRecycleBinToPendingCleanup(bytes, monotonicNow(quota));
    }

    /**
     * Releases pending cleanup bytes EXACTLY ONCE. Caller MUST hold an atomic conditional
     * {@code PENDING_CLEANUP -> PURGED} update in this same transaction (rowcount == 1).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releasePendingCleanup(UUID userId, long bytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (bytes <= 0L) {
            return;
        }
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        quota.releasePendingCleanup(bytes, now);
        releasePlatformBudget(bytes, now);
    }

    /**
     * Reserves incoming bytes for restoring a historical version as a brand-new version copy.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReservationRef reserveForVersionRestore(UUID userId, UUID sourceVersionId, long bytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId must not be null");
        if (bytes <= 0L) {
            throw new IllegalArgumentException("bytes must be positive");
        }
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        if (!quota.canReserve(bytes)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "quota-exceeded",
                    "Storage Quota Exceeded",
                    "Available storage quota is insufficient to restore this version.",
                    "QUOTA_EXCEEDED");
        }
        reservePlatformBudgetOrThrow(bytes, now);
        quota.reserve(bytes, now);
        QuotaReservationEntity reservation =
                QuotaReservationEntity.holdForRestore(userId, sourceVersionId, bytes, now);
        reservationRepository.saveAndFlush(reservation);
        return new ReservationRef(reservation.getReservationId(), bytes);
    }

    /**
     * Converts a HELD upload reservation while demoting the previous ACTIVE version to historical.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void convertUploadReservationAndReplaceActive(UUID userId, UUID uploadId, long previousActiveBytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        QuotaReservationEntity reservation = reservationRepository.findByUploadIdAndUserId(uploadId, userId)
                .orElseThrow(() -> new IllegalStateException("Upload quota reservation not found"));
        int updated = reservationRepository.markConvertedIfHeld(reservation.getReservationId(), userId, now);
        if (updated != 1) {
            throw new IllegalStateException("Upload quota reservation is no longer HELD");
        }
        quota.replaceActiveVersion(previousActiveBytes, reservation.getReservedBytes(), now);
    }

    /**
     * Converts a HELD restore reservation (recording destinationVersionId) directly into active
     * usage for an independent copy that creates a brand-new file rather than replacing a version.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void convertRestoreReservationToActive(UUID userId,
                                                  UUID reservationId,
                                                  UUID destinationVersionId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(destinationVersionId, "destinationVersionId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        int updated = reservationRepository.markRestoreConvertedIfHeld(reservationId, userId, destinationVersionId, now);
        if (updated != 1) {
            throw new IllegalStateException("Restore quota reservation is no longer HELD");
        }
        QuotaReservationEntity reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new IllegalStateException("Restore quota reservation not found"));
        quota.convertReservationToActive(reservation.getReservedBytes(), now);
    }

    /**
     * Converts a HELD restore reservation (recording destinationVersionId) while demoting the
     * previous ACTIVE version to historical.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void convertRestoreReservationAndReplaceActive(UUID userId,
                                                          UUID reservationId,
                                                          UUID destinationVersionId,
                                                          long previousActiveBytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(destinationVersionId, "destinationVersionId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        int updated = reservationRepository.markRestoreConvertedIfHeld(reservationId, userId, destinationVersionId, now);
        if (updated != 1) {
            throw new IllegalStateException("Restore quota reservation is no longer HELD");
        }
        QuotaReservationEntity reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new IllegalStateException("Restore quota reservation not found"));
        quota.replaceActiveVersion(previousActiveBytes, reservation.getReservedBytes(), now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean releaseRestoreReservationIfHeld(UUID userId, UUID reservationId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        var opt = reservationRepository.findById(reservationId);
        if (opt.isEmpty() || opt.get().getReservationState() != QuotaReservationState.HELD) {
            return false;
        }
        int updated = reservationRepository.markReleasedIfHeld(reservationId, userId, now);
        if (updated != 1) {
            return false;
        }
        quota.releaseReservation(opt.get().getReservedBytes(), now);
        releasePlatformBudget(opt.get().getReservedBytes(), now);
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void holdRestoreReservationAsPendingCleanup(UUID userId, UUID reservationId, UUID destinationVersionId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(destinationVersionId, "destinationVersionId must not be null");
        StorageQuotaEntity quota = lockQuota(userId);
        Instant now = monotonicNow(quota);
        int updated = reservationRepository.markRestoreConvertedIfHeld(reservationId, userId, destinationVersionId, now);
        if (updated != 1) {
            return;
        }
        QuotaReservationEntity reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new IllegalStateException("Restore quota reservation not found"));
        quota.convertReservationToActive(reservation.getReservedBytes(), now);
        quota.moveFileToPendingCleanup(reservation.getReservedBytes(), 0L, now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void moveHistoricalToPendingCleanup(UUID userId, long bytes) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (bytes <= 0L) {
            return;
        }
        StorageQuotaEntity quota = lockQuota(userId);
        quota.moveHistoricalToPendingCleanup(bytes, monotonicNow(quota));
    }

    private void reservePlatformBudgetOrThrow(long bytes, Instant now) {
        if (jdbcTemplate == null) {
            return;
        }
        long[] row = jdbcTemplate.queryForObject("""
                SELECT max_platform_bytes, accounted_bytes
                FROM platform_storage_config
                WHERE config_id = 1
                FOR UPDATE
                """, (rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)});
        if (row == null) {
            throw new IllegalStateException("Singleton platform_storage_config row is missing");
        }
        long maxPlatform = row[0];
        long accounted = row[1];
        if (bytes > Math.max(0L, maxPlatform - accounted)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "platform-storage-limit-reached",
                    "Platform Storage Limit Reached",
                    "The platform storage budget is currently full. Please contact an administrator.",
                    "PLATFORM_STORAGE_LIMIT_REACHED");
        }
        jdbcTemplate.update("""
                UPDATE platform_storage_config
                SET accounted_bytes = accounted_bytes + ?, updated_at = ?
                WHERE config_id = 1
                """, bytes, Timestamp.from(now));
    }

    private void releasePlatformBudget(long bytes, Instant now) {
        if (jdbcTemplate == null || bytes <= 0L) {
            return;
        }
        // Acquire the singleton lock consistently after storage_quotas.
        jdbcTemplate.queryForObject(
                "SELECT config_id FROM platform_storage_config WHERE config_id = 1 FOR UPDATE",
                Integer.class);
        jdbcTemplate.update("""
                UPDATE platform_storage_config
                SET accounted_bytes = GREATEST(0, accounted_bytes - ?), updated_at = ?
                WHERE config_id = 1
                """, bytes, Timestamp.from(now));
    }

    private StorageQuotaEntity lockQuota(UUID userId) {
        return quotaRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException(
                        "Mandatory storage quota record is missing for authenticated user"));
    }

    private Instant monotonicNow(StorageQuotaEntity quota) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return now.isBefore(quota.getUpdatedAt()) ? quota.getUpdatedAt() : now;
    }
}
