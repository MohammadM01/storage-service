package com.objectstorage.activity;

import com.objectstorage.common.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Records and queries genuine user-owned transfer and lifecycle activity events.
 * Zero DB writes occur per transferred chunk; no DB connection spans streaming I/O.
 */
@Service
public class ActivityService {

    private static final Logger log = LoggerFactory.getLogger(ActivityService.class);
    static final int MAX_PAGE_SIZE = 100;

    private final ActivityEventRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    ActivityService(ActivityEventRepository repository, JdbcTemplate jdbcTemplate, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
    }

    public record ActivityItemDto(
            UUID eventId,
            UUID fileId,
            String displayName,
            String eventType,
            Long bytesTransferred,
            Long durationMs,
            String errorCode,
            Instant occurredAt
    ) {
    }

    public record ActivityPageDto(
            List<ActivityItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record PersonalActivitySummaryDto(
            long uploadAttempts,
            long uploadsSucceeded,
            long uploadsFailed,
            long downloadRequests,
            long downloadsCompleted,
            long downloadsFailed,
            long filesSoftDeleted,
            long incomingBytes,
            long outgoingBytes,
            Double averageUploadDurationMs,
            Double averageDownloadDurationMs,
            Instant collectionStartedAt
    ) {
    }

    /**
     * Records UPLOAD_SUCCEEDED atomically inside the caller's finalization transaction.
     * Protected by {@code uq_activity_events_upload_succeeded} against duplicate replay rows.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordUploadSucceeded(UUID ownerUserId,
                                      UUID fileId,
                                      UUID versionId,
                                      UUID uploadId,
                                      String displayName,
                                      long bytesTransferred,
                                      long durationMs) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, uploadId, displayName,
                ActivityEventType.UPLOAD_SUCCEEDED, bytesTransferred, durationMs, null, clock.instant()));
    }

    /**
     * Records FILE_SOFT_DELETED atomically inside the caller's soft-delete transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSoftDeleted(UUID ownerUserId, UUID fileId, String displayName, long totalBytes) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, null, null, displayName,
                ActivityEventType.FILE_SOFT_DELETED, totalBytes, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRenamed(UUID ownerUserId, UUID fileId, String newDisplayName) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, null, null, newDisplayName,
                ActivityEventType.FILE_RENAMED, null, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRestored(UUID ownerUserId, UUID fileId, String resolvedDisplayName, long totalBytes) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, null, null, resolvedDisplayName,
                ActivityEventType.FILE_RESTORED, totalBytes, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordPermanentlyDeleted(UUID ownerUserId, UUID fileId, String displayName, long totalBytes) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, null, null, displayName,
                ActivityEventType.FILE_PERMANENTLY_DELETED, totalBytes, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVersionUploaded(UUID ownerUserId, UUID fileId, UUID versionId, UUID uploadId,
                                      String displayName, long bytesTransferred, long durationMs) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, uploadId, displayName,
                ActivityEventType.VERSION_UPLOADED, bytesTransferred, durationMs, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVersionRestored(UUID ownerUserId, UUID fileId, UUID versionId,
                                      String displayName, long bytesTransferred, long durationMs) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, null, displayName,
                ActivityEventType.VERSION_RESTORED, bytesTransferred, durationMs, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVersionPruned(UUID ownerUserId, UUID fileId, UUID versionId,
                                    String displayName, long bytesPruned) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, null, displayName,
                ActivityEventType.VERSION_PRUNED, bytesPruned, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordShareCreated(UUID ownerUserId, UUID fileId, UUID versionId, String displayName) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, null, displayName,
                ActivityEventType.SHARE_LINK_CREATED, null, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordShareRevoked(UUID ownerUserId, UUID fileId, UUID versionId, String displayName) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, null, displayName,
                ActivityEventType.SHARE_LINK_REVOKED, null, null, null, clock.instant()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordMultipartEvent(UUID ownerUserId,
                                     UUID fileId,
                                     UUID versionId,
                                     UUID uploadId,
                                     String displayName,
                                     ActivityEventType eventType,
                                     Long bytesTransferred,
                                     Long durationMs,
                                     String errorCode) {
        repository.save(new ActivityEventEntity(
                ownerUserId, fileId, versionId, uploadId, displayName,
                eventType, bytesTransferred, durationMs, errorCode, clock.instant()));
    }

    /**
     * Records standalone lifecycle/transfer events in an isolated short transaction so telemetry
     * persists safely even when an outer upload/download operation fails or rolls back.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordEventBestEffort(UUID ownerUserId,
                                      UUID fileId,
                                      UUID versionId,
                                      UUID uploadId,
                                      String displayName,
                                      ActivityEventType eventType,
                                      Long bytesTransferred,
                                      Long durationMs,
                                      String errorCode) {
        try {
            repository.save(new ActivityEventEntity(
                    ownerUserId, fileId, versionId, uploadId, displayName,
                    eventType, bytesTransferred, durationMs, errorCode, clock.instant()));
        } catch (RuntimeException ex) {
            // Telemetry failure must never mask the primary user-facing response.
            log.warn("Failed to record activity event (type={}, ex={})", eventType, ex.getClass().getSimpleName());
        }
    }

    @Transactional(readOnly = true)
    public ActivityPageDto getMyActivity(UUID ownerUserId, int page, int size, String rawEventType) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (page < 1) {
            throw invalidParam("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        ActivityEventType filterType = parseEventType(rawEventType);
        Page<ActivityEventEntity> result = repository.findByOwner(
                ownerUserId, filterType, PageRequest.of(page - 1, size));

        List<ActivityItemDto> items = result.getContent().stream()
                .map(e -> new ActivityItemDto(
                        e.getEventId(),
                        e.getFileId(),
                        e.getDisplayName(),
                        e.getEventType().name(),
                        e.getBytesTransferred(),
                        e.getDurationMs(),
                        e.getErrorCode(),
                        e.getOccurredAt()))
                .toList();

        return new ActivityPageDto(items, page, size, result.getTotalElements(), result.getTotalPages());
    }

    @Transactional(readOnly = true)
    public PersonalActivitySummaryDto getMySummary(UUID ownerUserId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Instant startedAt = jdbcTemplate.queryForObject(
                "SELECT collection_started_at FROM analytics_metadata WHERE id = 1",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp(1);
                    return ts != null ? ts.toInstant() : null;
                });

        return jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_ATTEMPT') AS upload_attempts,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED') AS uploads_succeeded,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_FAILED') AS uploads_failed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_REQUESTED') AS download_requests,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED') AS downloads_completed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_FAILED') AS downloads_failed,
                    COUNT(*) FILTER (WHERE event_type = 'FILE_SOFT_DELETED') AS files_soft_deleted,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED'), 0) AS incoming_bytes,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED'), 0) AS outgoing_bytes,
                    AVG(duration_ms) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED' AND duration_ms IS NOT NULL) AS avg_upload_ms,
                    AVG(duration_ms) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED' AND duration_ms IS NOT NULL) AS avg_download_ms
                FROM activity_events
                WHERE owner_user_id = ?
                """,
                (rs, rowNum) -> new PersonalActivitySummaryDto(
                        rs.getLong("upload_attempts"),
                        rs.getLong("uploads_succeeded"),
                        rs.getLong("uploads_failed"),
                        rs.getLong("download_requests"),
                        rs.getLong("downloads_completed"),
                        rs.getLong("downloads_failed"),
                        rs.getLong("files_soft_deleted"),
                        rs.getLong("incoming_bytes"),
                        rs.getLong("outgoing_bytes"),
                        rs.getObject("avg_upload_ms") != null ? rs.getDouble("avg_upload_ms") : null,
                        rs.getObject("avg_download_ms") != null ? rs.getDouble("avg_download_ms") : null,
                        startedAt),
                ownerUserId);
    }

    private static ActivityEventType parseEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ActivityEventType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw invalidParam("Unsupported activity event type filter.");
        }
    }

    private static ApiException invalidParam(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
