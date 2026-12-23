package com.objectstorage.file;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal owner-scoped persistence interface for {@link FileVersionEntity}.
 */
interface FileVersionRepository extends Repository<FileVersionEntity, UUID> {

    FileVersionEntity save(FileVersionEntity version);

    FileVersionEntity saveAndFlush(FileVersionEntity version);

    Optional<FileVersionEntity> findByVersionIdAndOwnerUserId(UUID versionId, UUID ownerUserId);

    @Query("""
            SELECT v FROM FileVersionEntity v
            WHERE v.fileId = :fileId
              AND v.ownerUserId = :ownerUserId
              AND v.versionState = com.objectstorage.file.FileVersionState.ACTIVE
            """)
    Optional<FileVersionEntity> findActiveByFileIdAndOwnerUserId(@Param("fileId") UUID fileId,
                                                                 @Param("ownerUserId") UUID ownerUserId);

    @Query("""
            SELECT v FROM FileVersionEntity v
            WHERE v.fileId = :fileId
              AND v.ownerUserId = :ownerUserId
              AND v.versionState IN (
                  com.objectstorage.file.FileVersionState.ACTIVE,
                  com.objectstorage.file.FileVersionState.SUPERSEDED
              )
            ORDER BY v.versionNumber DESC
            """)
    List<FileVersionEntity> findVisibleHistoryByFileIdAndOwnerUserId(@Param("fileId") UUID fileId,
                                                                     @Param("ownerUserId") UUID ownerUserId);
}
