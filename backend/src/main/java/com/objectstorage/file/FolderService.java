package com.objectstorage.file;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FolderNameValidator;
import com.objectstorage.common.validation.FolderNameValidator.ValidatedFolderName;
import com.objectstorage.file.FolderHierarchyService.BreadcrumbDto;
import com.objectstorage.job.CleanupJobScheduler;
import com.objectstorage.quota.QuotaService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Core directory management service implementing folder CRUD, combined directory listing,
 * on-demand recursive properties, subtree soft deletion with deletion provenance,
 * conflict-safe restoration, and durable async permanent deletion.
 */
@Service
public class FolderService {

    static final Duration RECYCLE_BIN_RETENTION = Duration.ofDays(7);
    static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_SUFFIX_ATTEMPTS = 500;

    private final JdbcTemplate jdbcTemplate;
    private final FolderHierarchyService hierarchyService;
    private final QuotaService quotaService;
    private final CleanupJobScheduler cleanupJobScheduler;
    private final ActivityService activityService;
    private final Clock clock;

    public FolderService(JdbcTemplate jdbcTemplate,
                         FolderHierarchyService hierarchyService,
                         QuotaService quotaService,
                         CleanupJobScheduler cleanupJobScheduler,
                         ActivityService activityService,
                         Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.hierarchyService = Objects.requireNonNull(hierarchyService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.cleanupJobScheduler = Objects.requireNonNull(cleanupJobScheduler);
        this.activityService = Objects.requireNonNull(activityService);
        this.clock = Objects.requireNonNull(clock);
    }

    public record FolderDto(
            UUID folderId,
            UUID parentFolderId,
            String displayName,
            long lockVersion,
            Instant createdAt,
            Instant updatedAt,
            List<BreadcrumbDto> breadcrumbs
    ) {
    }

    public record FolderPropertiesDto(
            UUID folderId,
            String displayName,
            UUID parentFolderId,
            String parentLocation,
            Instant createdAt,
            Instant updatedAt,
            long immediateFileCount,
            long immediateSubfolderCount,
            long recursiveFileCount,
            long recursiveSubfolderCount,
            long totalActiveSizeBytes
    ) {
    }

    public record DirectoryEntryDto(
            String entryType, // "FOLDER" or "FILE"
            UUID id,
            String displayName,
            Long sizeBytes,
            String contentType,
            Integer versionCount,
            long lockVersion,
            Instant updatedAt
    ) {
    }

    public record DirectoryContentsPageDto(
            FolderDto currentFolder,
            List<BreadcrumbDto> breadcrumbs,
            List<DirectoryEntryDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record FolderTrashItemDto(
            UUID folderId,
            String displayName,
            UUID parentFolderId,
            Instant deletedAt,
            Instant purgeAfter,
            long remainingSeconds,
            boolean expired,
            long lockVersion,
            long affectedFiles,
            long affectedSubfolders
    ) {
    }

    public record FolderRestoreResultDto(
            UUID folderId,
            UUID parentFolderId,
            String displayName,
            boolean restoredToRoot,
            boolean renamedOnConflict,
            int restoredSubfolders,
            int restoredFiles,
            long lockVersion
    ) {
    }

    public record FolderPermanentDeleteResponse(
            UUID folderId,
            String folderState,
            int cleanupJobsEnqueued
    ) {
    }

    @Transactional
    public FolderDto createFolder(UUID ownerUserId, UUID parentFolderId, String rawName) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        ValidatedFolderName valid = FolderNameValidator.validate(rawName);

        // Serialize cross-table file-vs-folder name checks for this directory (including root NULL).
        hierarchyService.lockDirectory(ownerUserId, parentFolderId);

        // Lock parent row (if non-null) to serialize concurrent depth & lifecycle checks.
        if (parentFolderId != null) {
            List<UUID> locked = jdbcTemplate.query(
                    "SELECT folder_id FROM folders WHERE folder_id = ? AND owner_user_id = ? FOR UPDATE",
                    (rs, i) -> rs.getObject(1, UUID.class),
                    parentFolderId, ownerUserId);
            if (locked.isEmpty()) {
                throw FolderHierarchyService.folderNotFound();
            }
        }
        hierarchyService.validateParentForNewChild(ownerUserId, parentFolderId);
        assertNoFileNameCollision(ownerUserId, parentFolderId, valid.normalizedName());

        UUID folderId = UUID.randomUUID();
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        try {
            jdbcTemplate.update("""
                    INSERT INTO folders (
                        folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                        folder_state, lock_version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                    """, folderId, ownerUserId, parentFolderId, valid.displayName(), valid.normalizedName(), ts, ts);
        } catch (DataIntegrityViolationException ex) {
            throw nameConflict("A folder with this name already exists in this directory.");
        }

        activityService.recordEventBestEffort(
                ownerUserId, null, null, null, valid.displayName(),
                ActivityEventType.FOLDER_CREATED, null, null, null);
        return getFolderDetails(ownerUserId, folderId);
    }

    public record FolderTreePageDto(
            List<FolderDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages,
            boolean hasMore
    ) {
    }

    @Transactional(readOnly = true)
    public FolderTreePageDto listChildFoldersPage(UUID ownerUserId, UUID parentFolderId, int page, int size) {
        if (page < 1) throw invalidParam("Page number must be at least 1.");
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        if (parentFolderId != null && !hierarchyService.isFolderChainActive(ownerUserId, parentFolderId)) {
            throw FolderHierarchyService.folderNotFound();
        }
        String countSql = parentFolderId == null
                ? "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND parent_folder_id IS NULL AND folder_state = 'ACTIVE'"
                : "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND parent_folder_id = ? AND folder_state = 'ACTIVE'";
        Object[] countArgs = parentFolderId == null ? new Object[]{ownerUserId} : new Object[]{ownerUserId, parentFolderId};
        long totalItems = queryCount(countSql, countArgs);
        int totalPages = totalItems == 0L ? 0 : (int) ((totalItems + size - 1L) / size);
        long offset = (long) (page - 1) * size;
        if (totalItems == 0L || offset >= totalItems) {
            return new FolderTreePageDto(List.of(), page, size, totalItems, totalPages, false);
        }

        String sql = parentFolderId == null
                ? """
                  SELECT folder_id, parent_folder_id, display_name, lock_version, created_at, updated_at
                  FROM folders
                  WHERE owner_user_id = ? AND parent_folder_id IS NULL AND folder_state = 'ACTIVE'
                  ORDER BY normalized_name ASC, folder_id ASC
                  LIMIT ? OFFSET ?
                  """
                : """
                  SELECT folder_id, parent_folder_id, display_name, lock_version, created_at, updated_at
                  FROM folders
                  WHERE owner_user_id = ? AND parent_folder_id = ? AND folder_state = 'ACTIVE'
                  ORDER BY normalized_name ASC, folder_id ASC
                  LIMIT ? OFFSET ?
                  """;
        Object[] args = parentFolderId == null
                ? new Object[]{ownerUserId, size, offset}
                : new Object[]{ownerUserId, parentFolderId, size, offset};
        List<FolderDto> items = jdbcTemplate.query(sql, (rs, i) -> new FolderDto(
                rs.getObject("folder_id", UUID.class),
                rs.getObject("parent_folder_id", UUID.class),
                rs.getString("display_name"),
                rs.getLong("lock_version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                List.of()), args);
        boolean hasMore = offset + items.size() < totalItems;
        return new FolderTreePageDto(items, page, size, totalItems, totalPages, hasMore);
    }

    @Transactional(readOnly = true)
    public List<FolderDto> listChildFolders(UUID ownerUserId, UUID parentFolderId) {
        return listChildFoldersPage(ownerUserId, parentFolderId, 1, MAX_PAGE_SIZE).items();
    }

    @Transactional(readOnly = true)
    public FolderDto getFolderDetails(UUID ownerUserId, UUID folderId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT folder_id, parent_folder_id, display_name, lock_version, created_at, updated_at
                FROM folders
                WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                """, folderId, ownerUserId);
        if (rows.isEmpty()) {
            throw FolderHierarchyService.folderNotFound();
        }
        List<BreadcrumbDto> breadcrumbs = hierarchyService.getBreadcrumbs(ownerUserId, folderId);
        Map<String, Object> r = rows.get(0);
        return new FolderDto(
                (UUID) r.get("folder_id"),
                (UUID) r.get("parent_folder_id"),
                (String) r.get("display_name"),
                ((Number) r.get("lock_version")).longValue(),
                ((Timestamp) r.get("created_at")).toInstant(),
                ((Timestamp) r.get("updated_at")).toInstant(),
                breadcrumbs);
    }

    @Transactional(readOnly = true)
    public FolderPropertiesDto getFolderProperties(UUID ownerUserId, UUID folderId) {
        FolderDto details = getFolderDetails(ownerUserId, folderId);
        String parentLocation = "My Files";
        if (details.breadcrumbs().size() > 1) {
            StringBuilder sb = new StringBuilder("My Files");
            for (int i = 0; i < details.breadcrumbs().size() - 1; i++) {
                sb.append(" / ").append(details.breadcrumbs().get(i).displayName());
            }
            parentLocation = sb.toString();
        }

        Long immediateFiles = queryCount("""
                SELECT COUNT(*) FROM files
                WHERE owner_user_id = ? AND folder_id = ? AND file_state = 'ACTIVE'
                """, ownerUserId, folderId);
        Long immediateSubfolders = queryCount("""
                SELECT COUNT(*) FROM folders
                WHERE owner_user_id = ? AND parent_folder_id = ? AND folder_state = 'ACTIVE'
                """, ownerUserId, folderId);

        int bound = hierarchyService.getMaxDepth() + 2;
        Map<String, Object> rec = jdbcTemplate.queryForMap("""
                WITH RECURSIVE subtree AS (
                    SELECT folder_id, 0 AS depth, ARRAY[folder_id] AS visited
                    FROM folders
                    WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                    UNION ALL
                    SELECT c.folder_id, s.depth + 1, s.visited || c.folder_id
                    FROM folders c
                    JOIN subtree s ON c.parent_folder_id = s.folder_id
                    WHERE c.owner_user_id = ?
                      AND c.folder_state = 'ACTIVE'
                      AND NOT (c.folder_id = ANY(s.visited))
                      AND s.depth < ?
                )
                SELECT
                    (SELECT COUNT(*) FROM subtree WHERE folder_id <> ?) AS rec_folders,
                    (SELECT COUNT(*) FROM files f JOIN subtree s ON s.folder_id = f.folder_id
                     WHERE f.owner_user_id = ? AND f.file_state = 'ACTIVE') AS rec_files,
                    (SELECT COALESCE(SUM(fv.size_bytes), 0)
                     FROM files f
                     JOIN subtree s ON s.folder_id = f.folder_id
                     JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                     WHERE f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                       AND fv.version_state = 'ACTIVE') AS total_bytes
                """, folderId, ownerUserId, ownerUserId, bound, folderId, ownerUserId, ownerUserId);

        return new FolderPropertiesDto(
                details.folderId(),
                details.displayName(),
                details.parentFolderId(),
                parentLocation,
                details.createdAt(),
                details.updatedAt(),
                immediateFiles,
                immediateSubfolders,
                ((Number) rec.get("rec_files")).longValue(),
                ((Number) rec.get("rec_folders")).longValue(),
                ((Number) rec.get("total_bytes")).longValue());
    }

    /**
     * Combined paginated listing: folders ALWAYS first, then files, deterministic sort tie-breaker.
     * Single UNION ALL query + single count query — zero N+1, zero full-tree loading.
     */
    @Transactional(readOnly = true)
    public DirectoryContentsPageDto listDirectoryContents(UUID ownerUserId,
                                                          UUID folderId,
                                                          String searchQuery,
                                                          String sortSpec,
                                                          int page,
                                                          int size) {
        if (page < 1) throw invalidParam("Page number must be at least 1.");
        if (size < 1 || size > MAX_PAGE_SIZE) throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");

        FolderDto currentFolder = folderId != null ? getFolderDetails(ownerUserId, folderId) : null;
        List<BreadcrumbDto> breadcrumbs = currentFolder != null ? currentFolder.breadcrumbs() : List.of();
        String likePattern = buildLikePattern(searchQuery);

        String folderParentPred = folderId == null ? "f.parent_folder_id IS NULL" : "f.parent_folder_id = ?";
        String fileFolderPred = folderId == null ? "fi.folder_id IS NULL" : "fi.folder_id = ?";
        String folderSearchPred = likePattern != null ? " AND f.normalized_name LIKE ? ESCAPE '\\'" : "";
        String fileSearchPred = likePattern != null ? " AND LOWER(fi.display_name) LIKE ? ESCAPE '\\'" : "";

        List<Object> folderArgs = new ArrayList<>();
        folderArgs.add(ownerUserId);
        if (folderId != null) folderArgs.add(folderId);
        if (likePattern != null) folderArgs.add(likePattern);

        List<Object> fileArgs = new ArrayList<>();
        fileArgs.add(ownerUserId);
        if (folderId != null) fileArgs.add(folderId);
        if (likePattern != null) fileArgs.add(likePattern);

        long totalFolders = queryCount(
                "SELECT COUNT(*) FROM folders f WHERE f.owner_user_id = ? AND f.folder_state = 'ACTIVE' AND "
                        + folderParentPred + folderSearchPred,
                folderArgs.toArray());
        long totalFiles = queryCount(
                "SELECT COUNT(*) FROM files fi WHERE fi.owner_user_id = ? AND fi.file_state = 'ACTIVE' AND "
                        + fileFolderPred + fileSearchPred,
                fileArgs.toArray());
        long total = totalFolders + totalFiles;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;

        if (total == 0L || offset >= total) {
            return new DirectoryContentsPageDto(currentFolder, breadcrumbs, List.of(), page, size, total, totalPages);
        }

        String orderBy = resolveOrderBy(sortSpec);
        String sql = """
                SELECT * FROM (
                    SELECT 'FOLDER' AS entry_type,
                           f.folder_id AS id,
                           f.display_name AS display_name,
                           f.normalized_name AS sort_name,
                           NULL::BIGINT AS size_bytes,
                           NULL::TEXT AS content_type,
                           NULL::INTEGER AS version_count,
                           f.lock_version AS lock_version,
                           f.updated_at AS updated_at,
                           0 AS type_rank
                    FROM folders f
                    WHERE f.owner_user_id = ? AND f.folder_state = 'ACTIVE' AND %s %s
                    UNION ALL
                    SELECT 'FILE' AS entry_type,
                           fi.file_id AS id,
                           fi.display_name AS display_name,
                           LOWER(fi.display_name) AS sort_name,
                           av.size_bytes AS size_bytes,
                           av.content_type AS content_type,
                           (SELECT COUNT(*)::INTEGER FROM file_versions fv2
                            WHERE fv2.file_id = fi.file_id AND fv2.owner_user_id = fi.owner_user_id
                              AND fv2.version_state IN ('ACTIVE', 'SUPERSEDED')) AS version_count,
                           fi.lock_version AS lock_version,
                           fi.updated_at AS updated_at,
                           1 AS type_rank
                    FROM files fi
                    LEFT JOIN file_versions av
                      ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id AND av.version_state = 'ACTIVE'
                    WHERE fi.owner_user_id = ? AND fi.file_state = 'ACTIVE' AND %s %s
                ) entries
                ORDER BY type_rank ASC, %s, id ASC
                LIMIT ? OFFSET ?
                """.formatted(folderParentPred, folderSearchPred, fileFolderPred, fileSearchPred, orderBy);

        List<Object> params = new ArrayList<>();
        params.addAll(folderArgs);
        params.addAll(fileArgs);
        params.add(size);
        params.add(offset);

        List<DirectoryEntryDto> items = jdbcTemplate.query(sql, (rs, i) -> new DirectoryEntryDto(
                rs.getString("entry_type"),
                rs.getObject("id", UUID.class),
                rs.getString("display_name"),
                rs.getObject("size_bytes") != null ? rs.getLong("size_bytes") : null,
                rs.getString("content_type"),
                rs.getObject("version_count") != null ? rs.getInt("version_count") : null,
                rs.getLong("lock_version"),
                rs.getTimestamp("updated_at").toInstant()), params.toArray());

        return new DirectoryContentsPageDto(currentFolder, breadcrumbs, items, page, size, total, totalPages);
    }

    @Transactional
    public FolderDto renameFolder(UUID ownerUserId, UUID folderId, String rawName, String ifMatchHeader) {
        ValidatedFolderName valid = FolderNameValidator.validate(rawName);
        if (!hierarchyService.isFolderChainActive(ownerUserId, folderId)) {
            throw FolderHierarchyService.folderNotFound();
        }
        Map<String, Object> row = lockFolderOrThrow(ownerUserId, folderId);
        if (!"ACTIVE".equals(row.get("folder_state"))) {
            throw FolderHierarchyService.folderNotFound();
        }
        verifyIfMatch(((Number) row.get("lock_version")).longValue(), ifMatchHeader);
        UUID parentFolderId = (UUID) row.get("parent_folder_id");
        hierarchyService.lockDirectory(ownerUserId, parentFolderId);
        String currentNorm = (String) row.get("normalized_name");
        if (!currentNorm.equals(valid.normalizedName())) {
            assertNoFileNameCollision(ownerUserId, parentFolderId, valid.normalizedName());
        }

        Instant now = nowMicros();
        try {
            jdbcTemplate.update("""
                    UPDATE folders
                    SET display_name = ?,
                        normalized_name = ?,
                        lock_version = lock_version + 1,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                    """, valid.displayName(), valid.normalizedName(), Timestamp.from(now), folderId, ownerUserId);
        } catch (DataIntegrityViolationException ex) {
            throw nameConflict("A folder with this name already exists in this directory.");
        }
        activityService.recordEventBestEffort(
                ownerUserId, null, null, null, valid.displayName(),
                ActivityEventType.FOLDER_RENAMED, null, null, null);
        return getFolderDetails(ownerUserId, folderId);
    }

    @Transactional
    public void softDeleteFolder(UUID ownerUserId, UUID folderId, String ifMatchHeader) {
        Map<String, Object> root = lockFolderOrThrow(ownerUserId, folderId);
        if (!"ACTIVE".equals(root.get("folder_state"))) {
            throw FolderHierarchyService.folderNotFound();
        }
        verifyIfMatch(((Number) root.get("lock_version")).longValue(), ifMatchHeader);
        String displayName = (String) root.get("display_name");

        Instant now = nowMicros();
        Instant purgeAfter = now.plus(RECYCLE_BIN_RETENTION);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp purgeTs = Timestamp.from(purgeAfter);

        List<UUID> subtreeFolderIds = findSubtreeFolderIds(ownerUserId, folderId, "ACTIVE");

        // Mark root folder SOFT_DELETED with deleted_by_folder_id = NULL (single trash entry).
        jdbcTemplate.update("""
                UPDATE folders
                SET folder_state = 'SOFT_DELETED',
                    deleted_by_folder_id = NULL,
                    deleted_at = ?,
                    purge_after = ?,
                    lock_version = lock_version + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                """, nowTs, purgeTs, nowTs, folderId, ownerUserId);

        // Mark ACTIVE descendants with deletion provenance = root folderId (never overwrite already-trashed items!).
        for (UUID subId : subtreeFolderIds) {
            if (!subId.equals(folderId)) {
                jdbcTemplate.update("""
                        UPDATE folders
                        SET folder_state = 'SOFT_DELETED',
                            deleted_by_folder_id = ?,
                            deleted_at = ?,
                            purge_after = ?,
                            lock_version = lock_version + 1,
                            updated_at = GREATEST(updated_at, ?)
                        WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                        """, folderId, nowTs, purgeTs, nowTs, subId, ownerUserId);
            }
        }

        // Soft-delete ACTIVE files inside the subtree, revoke share links, and shift quota to recycle_bin_bytes.
        if (!subtreeFolderIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(subtreeFolderIds.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(ownerUserId);
            args.addAll(subtreeFolderIds);

            List<Map<String, Object>> activeFiles = jdbcTemplate.queryForList("""
                    SELECT f.file_id
                    FROM files f
                    WHERE f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                      AND f.folder_id IN (""" + placeholders + ") ORDER BY f.file_id ASC FOR UPDATE",
                    args.toArray());

            for (Map<String, Object> f : activeFiles) {
                UUID fileId = (UUID) f.get("file_id");
                jdbcTemplate.update("""
                        UPDATE files
                        SET file_state = 'SOFT_DELETED',
                            deleted_by_folder_id = ?,
                            deleted_at = ?,
                            purge_after = ?,
                            lock_version = lock_version + 1,
                            updated_at = GREATEST(updated_at, ?)
                        WHERE file_id = ? AND owner_user_id = ? AND file_state = 'ACTIVE'
                        """, folderId, nowTs, purgeTs, nowTs, fileId, ownerUserId);

                // Revoke active shares for all versions of this file.
                jdbcTemplate.update("""
                        UPDATE share_links sl
                        SET revoked_at = GREATEST(sl.created_at, ?)
                        FROM file_versions fv
                        WHERE sl.file_version_id = fv.version_id
                          AND sl.owner_user_id = ?
                          AND fv.file_id = ?
                          AND sl.revoked_at IS NULL
                        """, nowTs, ownerUserId, fileId);

                shiftFileQuotaToRecycleBin(ownerUserId, fileId);
            }
        }

        activityService.recordEventBestEffort(
                ownerUserId, null, null, null, displayName,
                ActivityEventType.FOLDER_SOFT_DELETED, null, null, null);
    }

    @Transactional(readOnly = true)
    public List<FolderTrashItemDto> listTrashedFolders(UUID ownerUserId) {
        Instant now = nowMicros();
        int bound = hierarchyService.getMaxDepth() + 2;
        return jdbcTemplate.query("""
                SELECT f.folder_id, f.display_name, f.parent_folder_id,
                       f.deleted_at, f.purge_after, f.lock_version,
                       (SELECT COUNT(*) FROM folders d WHERE d.owner_user_id = f.owner_user_id AND d.deleted_by_folder_id = f.folder_id AND d.folder_state = 'SOFT_DELETED') AS aff_folders,
                       (SELECT COUNT(*) FROM files fi WHERE fi.owner_user_id = f.owner_user_id AND fi.deleted_by_folder_id = f.folder_id AND fi.file_state = 'SOFT_DELETED') AS aff_files
                FROM folders f
                WHERE f.owner_user_id = ?
                  AND f.folder_state = 'SOFT_DELETED'
                  AND f.deleted_by_folder_id IS NULL
                ORDER BY f.purge_after ASC, f.folder_id ASC
                LIMIT 100
                """,
                (rs, i) -> {
                    Instant purgeAfter = rs.getTimestamp("purge_after").toInstant();
                    long remaining = Math.max(0L, Duration.between(now, purgeAfter).getSeconds());
                    return new FolderTrashItemDto(
                            rs.getObject("folder_id", UUID.class),
                            rs.getString("display_name"),
                            rs.getObject("parent_folder_id", UUID.class),
                            rs.getTimestamp("deleted_at").toInstant(),
                            purgeAfter,
                            remaining,
                            !now.isBefore(purgeAfter),
                            rs.getLong("lock_version"),
                            rs.getLong("aff_files"),
                            rs.getLong("aff_folders"));
                }, ownerUserId);
    }

    @Transactional
    public FolderRestoreResultDto restoreFolder(UUID ownerUserId, UUID folderId, String ifMatchHeader) {
        Map<String, Object> root = lockFolderOrThrow(ownerUserId, folderId);
        if (!"SOFT_DELETED".equals(root.get("folder_state")) || root.get("deleted_by_folder_id") != null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "folder-not-found",
                    "Folder Not Found", "Trashed folder not found or must be restored via its parent folder.",
                    "FOLDER_NOT_FOUND");
        }
        verifyIfMatch(((Number) root.get("lock_version")).longValue(), ifMatchHeader);

        UUID originalParent = (UUID) root.get("parent_folder_id");
        boolean restoredToRoot = false;
        UUID targetParent = originalParent;
        if (targetParent != null && !hierarchyService.isFolderChainActive(ownerUserId, targetParent)) {
            targetParent = null;
            restoredToRoot = true;
        }
        hierarchyService.lockDirectory(ownerUserId, targetParent);

        String originalName = (String) root.get("display_name");
        String resolvedName = resolveAvailableFolderName(ownerUserId, targetParent, originalName);
        boolean renamed = !resolvedName.equals(originalName);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        jdbcTemplate.update("""
                UPDATE folders
                SET folder_state = 'ACTIVE',
                    parent_folder_id = ?,
                    display_name = ?,
                    normalized_name = ?,
                    deleted_by_folder_id = NULL,
                    deleted_at = NULL,
                    purge_after = NULL,
                    lock_version = lock_version + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE folder_id = ? AND owner_user_id = ?
                """, targetParent, resolvedName, resolvedName.toLowerCase(Locale.ROOT), ts, folderId, ownerUserId);

        // Restore ONLY descendants trashed together with this root (deletion provenance = folderId).
        int restoredSubfolders = jdbcTemplate.update("""
                UPDATE folders
                SET folder_state = 'ACTIVE',
                    deleted_by_folder_id = NULL,
                    deleted_at = NULL,
                    purge_after = NULL,
                    lock_version = lock_version + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE owner_user_id = ?
                  AND deleted_by_folder_id = ?
                  AND folder_state = 'SOFT_DELETED'
                """, ts, ownerUserId, folderId);

        List<UUID> filesToRestore = jdbcTemplate.query("""
                SELECT file_id FROM files
                WHERE owner_user_id = ?
                  AND deleted_by_folder_id = ?
                  AND file_state = 'SOFT_DELETED'
                ORDER BY file_id ASC
                FOR UPDATE
                """, (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, folderId);

        for (UUID fileId : filesToRestore) {
            jdbcTemplate.update("""
                    UPDATE files
                    SET file_state = 'ACTIVE',
                        deleted_by_folder_id = NULL,
                        deleted_at = NULL,
                        purge_after = NULL,
                        lock_version = lock_version + 1,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE file_id = ? AND owner_user_id = ?
                    """, ts, fileId, ownerUserId);
            shiftFileQuotaFromRecycleBin(ownerUserId, fileId);
        }

        activityService.recordEventBestEffort(
                ownerUserId, null, null, null, resolvedName,
                ActivityEventType.FILE_RESTORED, null, null, null);

        long nextLock = ((Number) root.get("lock_version")).longValue() + 1L;
        return new FolderRestoreResultDto(folderId, targetParent, resolvedName, restoredToRoot, renamed,
                restoredSubfolders, filesToRestore.size(), nextLock);
    }

    @Transactional
    public FolderPermanentDeleteResponse permanentlyDeleteFolder(UUID ownerUserId, UUID folderId, String ifMatchHeader) {
        Map<String, Object> root = lockFolderOrThrow(ownerUserId, folderId);
        if (!"SOFT_DELETED".equals(root.get("folder_state"))) {
            throw new ApiException(HttpStatus.CONFLICT, "folder-not-in-trash",
                    "Folder Not in Recycle Bin", "Move the folder to the recycle bin before deleting permanently.",
                    "FOLDER_NOT_IN_TRASH");
        }
        verifyIfMatch(((Number) root.get("lock_version")).longValue(), ifMatchHeader);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        // Gather ALL descendant folders (including independently trashed ones so nothing escapes cleanup).
        List<UUID> allFolders = findSubtreeFolderIds(ownerUserId, folderId, null);
        int jobsEnqueued = 0;

        if (!allFolders.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(allFolders.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(ownerUserId);
            args.addAll(allFolders);

            List<Map<String, Object>> files = jdbcTemplate.queryForList("""
                    SELECT file_id, file_state
                    FROM files
                    WHERE owner_user_id = ?
                      AND folder_id IN (""" + placeholders + ") AND file_state IN ('ACTIVE', 'SOFT_DELETED') ORDER BY file_id ASC FOR UPDATE",
                    args.toArray());

            for (Map<String, Object> f : files) {
                UUID fileId = (UUID) f.get("file_id");
                String state = (String) f.get("file_state");

                jdbcTemplate.update("""
                        UPDATE share_links sl SET revoked_at = GREATEST(sl.created_at, ?)
                        FROM file_versions fv
                        WHERE sl.file_version_id = fv.version_id AND sl.owner_user_id = ?
                          AND fv.file_id = ? AND sl.revoked_at IS NULL
                        """, ts, ownerUserId, fileId);

                jdbcTemplate.update("""
                        UPDATE files SET file_state = 'PENDING_PURGE', lock_version = lock_version + 1,
                        updated_at = GREATEST(updated_at, ?) WHERE file_id = ? AND owner_user_id = ?
                        """, ts, fileId, ownerUserId);

                List<Map<String, Object>> versions = jdbcTemplate.queryForList("""
                        SELECT version_id, version_state, size_bytes FROM file_versions
                        WHERE file_id = ? AND owner_user_id = ?
                          AND version_state IN ('ACTIVE', 'SUPERSEDED', 'PENDING')
                        FOR UPDATE
                        """, fileId, ownerUserId);

                long activeBytes = 0L;
                long histBytes = 0L;
                for (Map<String, Object> v : versions) {
                    UUID vid = (UUID) v.get("version_id");
                    String vs = (String) v.get("version_state");
                    long sz = ((Number) v.get("size_bytes")).longValue();
                    jdbcTemplate.update("""
                            UPDATE file_versions SET version_state = 'PENDING_CLEANUP', fencing_token = fencing_token + 1
                            WHERE version_id = ? AND owner_user_id = ?
                            """, vid, ownerUserId);
                    if ("ACTIVE".equals(vs)) activeBytes += sz;
                    else if ("SUPERSEDED".equals(vs)) histBytes += sz;
                    cleanupJobScheduler.enqueueObjectCleanup(vid, "FOLDER_PERMANENT_DELETE");
                    jobsEnqueued++;
                }
                if ("SOFT_DELETED".equals(state)) {
                    quotaService.moveRecycleBinToPendingCleanup(ownerUserId, activeBytes + histBytes);
                } else {
                    if (activeBytes > 0) {
                        quotaService.moveToRecycleBin(ownerUserId, activeBytes, 0L);
                        quotaService.moveRecycleBinToPendingCleanup(ownerUserId, activeBytes);
                    }
                    if (histBytes > 0) quotaService.moveHistoricalToPendingCleanup(ownerUserId, histBytes);
                }
            }

            // Transition folder subtree to PENDING_PURGE so it disappears cleanly from trash & listings.
            for (UUID fid : allFolders) {
                jdbcTemplate.update("""
                        UPDATE folders SET folder_state = 'PENDING_PURGE', lock_version = lock_version + 1,
                        updated_at = GREATEST(updated_at, ?) WHERE folder_id = ? AND owner_user_id = ?
                        """, ts, fid, ownerUserId);
            }
        }

        activityService.recordEventBestEffort(
                ownerUserId, null, null, null, (String) root.get("display_name"),
                ActivityEventType.FOLDER_PERMANENTLY_DELETED, null, null, null);
        return new FolderPermanentDeleteResponse(folderId, "PENDING_PURGE", jobsEnqueued);
    }

    private List<UUID> findSubtreeFolderIds(UUID ownerUserId, UUID rootFolderId, String stateFilter) {
        int bound = hierarchyService.getMaxDepth() + 2;
        String extra = stateFilter != null ? " AND c.folder_state = '" + stateFilter + "' " : "";
        return jdbcTemplate.query("""
                WITH RECURSIVE sub AS (
                    SELECT folder_id, 0 AS depth, ARRAY[folder_id] AS visited
                    FROM folders WHERE folder_id = ? AND owner_user_id = ?
                    UNION ALL
                    SELECT c.folder_id, s.depth + 1, s.visited || c.folder_id
                    FROM folders c
                    JOIN sub s ON c.parent_folder_id = s.folder_id
                    WHERE c.owner_user_id = ? %s
                      AND NOT (c.folder_id = ANY(s.visited))
                      AND s.depth < ?
                )
                SELECT folder_id FROM sub ORDER BY depth DESC
                """.formatted(extra),
                (rs, i) -> rs.getObject(1, UUID.class),
                rootFolderId, ownerUserId, ownerUserId, bound);
    }

    private void shiftFileQuotaToRecycleBin(UUID ownerUserId, UUID fileId) {
        long[] buckets = queryFileVersionBuckets(ownerUserId, fileId);
        if (buckets[0] > 0L || buckets[1] > 0L) {
            quotaService.moveToRecycleBin(ownerUserId, buckets[0], buckets[1]);
        }
    }

    private void shiftFileQuotaFromRecycleBin(UUID ownerUserId, UUID fileId) {
        long[] buckets = queryFileVersionBuckets(ownerUserId, fileId);
        if (buckets[0] > 0L || buckets[1] > 0L) {
            quotaService.restoreFromRecycleBin(ownerUserId, buckets[0], buckets[1]);
        }
    }

    private long[] queryFileVersionBuckets(UUID ownerUserId, UUID fileId) {
        long active = 0L;
        long historical = 0L;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT version_state, COALESCE(SUM(size_bytes), 0) AS total
                FROM file_versions
                WHERE file_id = ? AND owner_user_id = ? AND version_state IN ('ACTIVE', 'SUPERSEDED')
                GROUP BY version_state
                """, fileId, ownerUserId);
        for (Map<String, Object> r : rows) {
            String state = (String) r.get("version_state");
            long total = ((Number) r.get("total")).longValue();
            if ("ACTIVE".equals(state)) active += total;
            else if ("SUPERSEDED".equals(state)) historical += total;
        }
        return new long[]{active, historical};
    }

    private void assertNoFileNameCollision(UUID ownerUserId, UUID parentFolderId, String normalizedName) {
        String pred = parentFolderId == null ? "folder_id IS NULL" : "folder_id = ?";
        Long count = parentFolderId == null
                ? queryCount("SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND " + pred + " AND LOWER(display_name) = ?", ownerUserId, normalizedName)
                : queryCount("SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND " + pred + " AND LOWER(display_name) = ?", ownerUserId, parentFolderId, normalizedName);
        if (count > 0L) {
            throw nameConflict("A file with this name already exists in this directory.");
        }
    }

    private String resolveAvailableFolderName(UUID ownerUserId, UUID parentFolderId, String baseName) {
        if (!isNameTaken(ownerUserId, parentFolderId, baseName.toLowerCase(Locale.ROOT))) {
            return baseName;
        }
        for (int i = 1; i <= MAX_SUFFIX_ATTEMPTS; i++) {
            String candidate = FolderNameValidator.appendNumericSuffix(baseName, i);
            if (!isNameTaken(ownerUserId, parentFolderId, candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        throw nameConflict("Could not resolve a unique folder name after restoring.");
    }

    private boolean isNameTaken(UUID ownerUserId, UUID parentFolderId, String normalized) {
        long fCount = parentFolderId == null
                ? queryCount("SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id IS NULL AND normalized_name = ?", ownerUserId, normalized)
                : queryCount("SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id = ? AND normalized_name = ?", ownerUserId, parentFolderId, normalized);
        if (fCount > 0L) return true;
        long fiCount = parentFolderId == null
                ? queryCount("SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND folder_id IS NULL AND LOWER(display_name) = ?", ownerUserId, normalized)
                : queryCount("SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND folder_id = ? AND LOWER(display_name) = ?", ownerUserId, parentFolderId, normalized);
        return fiCount > 0L;
    }

    private Map<String, Object> lockFolderOrThrow(UUID ownerUserId, UUID folderId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT folder_id, parent_folder_id, display_name, normalized_name,
                       folder_state, deleted_by_folder_id, lock_version
                FROM folders
                WHERE folder_id = ? AND owner_user_id = ?
                FOR UPDATE
                """, folderId, ownerUserId);
        if (rows.isEmpty()) {
            throw FolderHierarchyService.folderNotFound();
        }
        return rows.get(0);
    }

    private void verifyIfMatch(long currentVersion, String ifMatchHeader) {
        if (ifMatchHeader == null || ifMatchHeader.isBlank()) {
            return;
        }
        String expected = "\"v" + currentVersion + "\"";
        String cleaned = ifMatchHeader.trim();
        if (!cleaned.equals(expected) && !cleaned.equals("v" + currentVersion) && !cleaned.equals(String.valueOf(currentVersion))) {
            throw new ApiException(HttpStatus.PRECONDITION_FAILED, "precondition-failed",
                    "Concurrent Modification", "This folder was modified by another request. Refresh and try again.",
                    "ETAG_MISMATCH");
        }
    }

    private String resolveOrderBy(String sortSpec) {
        String s = sortSpec != null ? sortSpec.trim().toLowerCase(Locale.ROOT) : "updatedat,desc";
        return switch (s) {
            case "name,asc", "displayname,asc" -> "sort_name ASC";
            case "name,desc", "displayname,desc" -> "sort_name DESC";
            case "size,asc", "sizebytes,asc" -> "COALESCE(size_bytes, 0) ASC, sort_name ASC";
            case "size,desc", "sizebytes,desc" -> "COALESCE(size_bytes, 0) DESC, sort_name ASC";
            case "updatedat,asc", "modified,asc" -> "updated_at ASC";
            default -> "updated_at DESC";
        };
    }

    private static String buildLikePattern(String q) {
        if (q == null || q.isBlank()) return null;
        String escaped = q.trim().toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private long queryCount(String sql, Object... args) {
        Long val = jdbcTemplate.queryForObject(sql, Long.class, args);
        return val != null ? val : 0L;
    }

    private static ApiException nameConflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "name-conflict", "Name Already Exists", message, "NAME_CONFLICT");
    }

    private static ApiException invalidParam(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter", message, "INVALID_PARAMETER");
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
