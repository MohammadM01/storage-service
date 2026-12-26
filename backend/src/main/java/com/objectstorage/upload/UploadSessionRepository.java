package com.objectstorage.upload;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Owner-scoped repository for {@link UploadSessionEntity}.
 */
interface UploadSessionRepository extends Repository<UploadSessionEntity, UUID> {

    UploadSessionEntity save(UploadSessionEntity session);

    UploadSessionEntity saveAndFlush(UploadSessionEntity session);

    Optional<UploadSessionEntity> findByUploadIdAndOwnerUserId(UUID uploadId, UUID ownerUserId);

    Optional<UploadSessionEntity> findByOwnerUserIdAndIdempotencyKey(UUID ownerUserId, String idempotencyKey);

    @Query("""
            SELECT COUNT(u) FROM UploadSessionEntity u
            WHERE u.ownerUserId = :ownerUserId
              AND u.collaborativeUpload = FALSE
              AND u.sessionState IN (
                  com.objectstorage.upload.UploadSessionState.INITIATING,
                  com.objectstorage.upload.UploadSessionState.UPLOADING,
                  com.objectstorage.upload.UploadSessionState.COMPLETING,
                  com.objectstorage.upload.UploadSessionState.PENDING_VERIFICATION,
                  com.objectstorage.upload.UploadSessionState.PENDING_SCAN
              )
            """)
    long countActiveByOwnerUserId(@Param("ownerUserId") UUID ownerUserId);
}
