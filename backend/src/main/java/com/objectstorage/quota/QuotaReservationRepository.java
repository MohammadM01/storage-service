package com.objectstorage.quota;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal repository for {@link QuotaReservationEntity} with conditional once-only transitions.
 */
interface QuotaReservationRepository extends Repository<QuotaReservationEntity, UUID> {

    QuotaReservationEntity save(QuotaReservationEntity reservation);

    QuotaReservationEntity saveAndFlush(QuotaReservationEntity reservation);

    Optional<QuotaReservationEntity> findById(UUID reservationId);

    Optional<QuotaReservationEntity> findByUploadIdAndUserId(UUID uploadId, UUID userId);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE QuotaReservationEntity r
            SET r.reservationState = com.objectstorage.quota.QuotaReservationState.CONVERTED,
                r.resolvedAt = :resolvedAt
            WHERE r.reservationId = :reservationId
              AND r.userId = :userId
              AND r.reservationState = com.objectstorage.quota.QuotaReservationState.HELD
            """)
    int markConvertedIfHeld(@Param("reservationId") UUID reservationId,
                            @Param("userId") UUID userId,
                            @Param("resolvedAt") Instant resolvedAt);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE QuotaReservationEntity r
            SET r.reservationState = com.objectstorage.quota.QuotaReservationState.CONVERTED,
                r.destinationVersionId = :destinationVersionId,
                r.resolvedAt = :resolvedAt
            WHERE r.reservationId = :reservationId
              AND r.userId = :userId
              AND r.sourceVersionId IS NOT NULL
              AND r.reservationState = com.objectstorage.quota.QuotaReservationState.HELD
            """)
    int markRestoreConvertedIfHeld(@Param("reservationId") UUID reservationId,
                                   @Param("userId") UUID userId,
                                   @Param("destinationVersionId") UUID destinationVersionId,
                                   @Param("resolvedAt") Instant resolvedAt);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE QuotaReservationEntity r
            SET r.reservationState = com.objectstorage.quota.QuotaReservationState.RELEASED,
                r.resolvedAt = :resolvedAt
            WHERE r.reservationId = :reservationId
              AND r.userId = :userId
              AND r.reservationState = com.objectstorage.quota.QuotaReservationState.HELD
            """)
    int markReleasedIfHeld(@Param("reservationId") UUID reservationId,
                           @Param("userId") UUID userId,
                           @Param("resolvedAt") Instant resolvedAt);
}
