package com.objectstorage.file;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Minimal owner-scoped persistence interface for {@link FileEntity}.
 *
 * All user-facing queries require {@code ownerUserId} directly in SQL so ownership isolation
 * is enforced at the database query level (anti-IDOR). No {@code findAll} or {@code deleteAll}.
 */
interface FileRepository extends Repository<FileEntity, UUID> {

    FileEntity save(FileEntity file);

    FileEntity saveAndFlush(FileEntity file);

    Optional<FileEntity> findByFileIdAndOwnerUserId(UUID fileId, UUID ownerUserId);

    @Query("""
            SELECT COUNT(f) > 0 FROM FileEntity f
            WHERE f.ownerUserId = :ownerUserId
              AND f.fileState = com.objectstorage.file.FileState.ACTIVE
              AND ((:folderId IS NULL AND f.folderId IS NULL) OR f.folderId = :folderId)
              AND LOWER(f.displayName) = LOWER(:displayName)
            """)
    boolean existsActiveByOwnerAndFolderAndDisplayNameIgnoreCase(@Param("ownerUserId") UUID ownerUserId,
                                                                 @Param("folderId") UUID folderId,
                                                                 @Param("displayName") String displayName);

    @Query("""
            SELECT COUNT(f) > 0 FROM FileEntity f
            WHERE f.ownerUserId = :ownerUserId
              AND f.folderId IS NULL
              AND f.fileState = com.objectstorage.file.FileState.ACTIVE
              AND LOWER(f.displayName) = LOWER(:displayName)
            """)
    boolean existsActiveByOwnerAndDisplayNameIgnoreCase(@Param("ownerUserId") UUID ownerUserId,
                                                        @Param("displayName") String displayName);

    /**
     * Deterministic active listing matching {@code idx_files_active_owner_updated_at}
     * ({@code updated_at DESC, file_id ASC}).
     */
    @Query(value = """
            SELECT f FROM FileEntity f
            WHERE f.ownerUserId = :ownerUserId
              AND f.fileState = com.objectstorage.file.FileState.ACTIVE
            ORDER BY f.updatedAt DESC, f.fileId ASC
            """,
            countQuery = """
            SELECT COUNT(f) FROM FileEntity f
            WHERE f.ownerUserId = :ownerUserId
              AND f.fileState = com.objectstorage.file.FileState.ACTIVE
            """)
    Page<FileEntity> findActiveByOwner(@Param("ownerUserId") UUID ownerUserId, Pageable pageable);

    /**
     * Recycle bin slice matching {@code idx_files_trash_owner_purge_after}
     * (uses {@link Slice} to avoid an unnecessary COUNT query).
     */
    @Query("""
            SELECT f FROM FileEntity f
            WHERE f.ownerUserId = :ownerUserId
              AND f.fileState = com.objectstorage.file.FileState.SOFT_DELETED
            ORDER BY f.purgeAfter ASC, f.fileId ASC
            """)
    Slice<FileEntity> findTrashByOwner(@Param("ownerUserId") UUID ownerUserId, Pageable pageable);
}
