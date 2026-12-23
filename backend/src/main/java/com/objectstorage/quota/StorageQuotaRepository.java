package com.objectstorage.quota;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Minimal persistence interface for {@link StorageQuotaEntity}.
 *
 * Extends {@link Repository} instead of {@code JpaRepository} / {@code CrudRepository}
 * so destructive bulk delete and unbounded findAll operations are not exposed.
 *
 * Pessimistic write locking MUST run inside an active database transaction and MUST
 * never be held open across external object storage I/O.
 */
interface StorageQuotaRepository extends Repository<StorageQuotaEntity, UUID> {

    StorageQuotaEntity save(StorageQuotaEntity quota);

    Optional<StorageQuotaEntity> findById(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT q FROM StorageQuotaEntity q WHERE q.userId = :userId")
    Optional<StorageQuotaEntity> findByIdForUpdate(@Param("userId") UUID userId);
}
