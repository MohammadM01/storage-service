package com.objectstorage.file;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FolderNameValidator;
import com.objectstorage.common.validation.FolderNameValidator.ValidatedFolderName;
import com.objectstorage.common.validation.RelativePathValidator;
import com.objectstorage.common.validation.RelativePathValidator.ValidatedRelativePath;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
            Instant updatedAt,
            boolean starred,
            boolean pinned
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

    public record EnsureFolderPathResult(
            String relativePath,
            UUID folderId,
            String displayName,
            boolean created,
            boolean merged,
            boolean skipped,
            String conflictType
    ) {
    }

    public record EnsureFolderBatchResult(
            UUID batchId,
            List<EnsureFolderPathResult> mappings,
            List<String> skippedPaths,
            List<UUID> createdFolderIds,
            List<String> existingTopLevelFolderConflicts,
            List<String> existingRootFileConflicts
    ) {
    }

    public record CleanupEmptyFoldersResult(
            int deletedCount,
            int skippedCount
    ) {
    }

    /**
     * Backward-compatible overload creating a fresh upload batch ID automatically.
     */
    @Transactional
    public EnsureFolderBatchResult ensureFolderPaths(UUID ownerUserId,
                                                     UUID parentFolderId,
                                                     List<String> rawPaths,
                                                     List<String> rootFileNames,
                                                     String rawConflictPolicy,
                                                     boolean checkConflictsOnly) {
        return ensureFolderPaths(ownerUserId, null, parentFolderId, rawPaths, rootFileNames, rawConflictPolicy, checkConflictsOnly);
    }

    /**
     * Phase 14 & 14.1 idempotent batch directory creation & conflict preflight for recursive folder uploads.
     * Tracks authoritative server-side provenance in {@code folder_upload_batches} /
     * {@code folder_upload_batch_folders} so:
     * <ul>
     *   <li>{@link #cleanupEmptyFolders} can ONLY remove folders genuinely created by that exact batchId.</li>
     *   <li>Multiple chunks ({@code >500} paths) sharing the same {@code batchId} resolve
     *       {@code KEEP_BOTH} / {@code MERGE} / {@code SKIP} consistently across batches.</li>
     * </ul>
     */
    @Transactional
    public EnsureFolderBatchResult ensureFolderPaths(UUID ownerUserId,
                                                     UUID requestedBatchId,
                                                     UUID parentFolderId,
                                                     List<String> rawPaths,
                                                     List<String> rootFileNames,
                                                     String rawConflictPolicy,
                                                     boolean checkConflictsOnly) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (rawPaths == null) {
            throw invalidParam("paths list is required.");
        }
        if (rawPaths.size() > 500) {
            throw invalidParam("At most 500 folder paths may be processed per batch.");
        }
        if (parentFolderId != null && !hierarchyService.isFolderChainActive(ownerUserId, parentFolderId)) {
            throw FolderHierarchyService.folderNotFound();
        }
        String policy = (rawConflictPolicy == null || rawConflictPolicy.isBlank())
                ? "MERGE"
                : rawConflictPolicy.trim().toUpperCase(Locale.ROOT);
        if (!"MERGE".equals(policy) && !"KEEP_BOTH".equals(policy) && !"SKIP".equals(policy)) {
            throw invalidParam("conflictPolicy must be MERGE, KEEP_BOTH, or SKIP.");
        }

        // Validate & deduplicate all paths; reject ambiguous normalized collisions cleanly.
        Map<String, ValidatedRelativePath> byNormalized = new LinkedHashMap<>();
        for (String raw : rawPaths) {
            ValidatedRelativePath valid = RelativePathValidator.validate(raw, hierarchyService.getMaxDepth());
            ValidatedRelativePath prev = byNormalized.putIfAbsent(valid.canonicalNormalizedPath(), valid);
            if (prev != null && !prev.canonicalDisplayPath().equals(valid.canonicalDisplayPath())) {
                throw new ApiException(
                        HttpStatus.BAD_REQUEST,
                        "ambiguous-folder-path",
                        "Ambiguous Folder Path",
                        "Multiple folders normalize to the same case-insensitive path.",
                        "AMBIGUOUS_FOLDER_PATH");
            }
        }

        // Ensure every intermediate ancestor path is included and sort strictly parent-first.
        Map<String, ValidatedRelativePath> expanded = new LinkedHashMap<>(byNormalized);
        for (ValidatedRelativePath vp : byNormalized.values()) {
            for (int len = 1; len < vp.depth(); len++) {
                String normPrefix = String.join("/", vp.normalizedSegments().subList(0, len));
                if (!expanded.containsKey(normPrefix)) {
                    List<String> dispSub = vp.displaySegments().subList(0, len);
                    List<String> normSub = vp.normalizedSegments().subList(0, len);
                    expanded.put(normPrefix, new ValidatedRelativePath(
                            dispSub, normSub, String.join("/", dispSub), normPrefix));
                }
            }
        }

        List<ValidatedRelativePath> ordered = expanded.values().stream()
                .sorted(Comparator.comparingInt(ValidatedRelativePath::depth)
                        .thenComparing(ValidatedRelativePath::canonicalNormalizedPath))
                .toList();

        // Preflight conflict check mode: zero folders created, zero side effects (2 batched SQL round trips).
        if (checkConflictsOnly) {
            List<String> candidateNames = new ArrayList<>();
            Map<String, String> topFolderDisplayByNorm = new LinkedHashMap<>();
            for (ValidatedRelativePath vp : ordered) {
                if (vp.depth() == 1) {
                    String topNorm = vp.normalizedSegments().get(0);
                    topFolderDisplayByNorm.putIfAbsent(topNorm, vp.displaySegments().get(0));
                    candidateNames.add(topNorm);
                }
            }
            Map<String, String> rootFileDisplayByNorm = new LinkedHashMap<>();
            if (rootFileNames != null && !rootFileNames.isEmpty()) {
                int limit = Math.min(rootFileNames.size(), 500);
                for (int i = 0; i < limit; i++) {
                    String rf = rootFileNames.get(i);
                    if (rf == null || rf.isBlank()) continue;
                    String trimmed = rf.trim();
                    String norm = java.text.Normalizer.normalize(trimmed, java.text.Normalizer.Form.NFC)
                            .toLowerCase(Locale.ROOT);
                    rootFileDisplayByNorm.putIfAbsent(norm, trimmed);
                    candidateNames.add(norm);
                }
            }
            Set<String> conflictingNorms = findConflictingNormalizedNamesInDir(
                    ownerUserId, parentFolderId, candidateNames);
            List<String> topConflicts = new ArrayList<>();
            for (Map.Entry<String, String> e : topFolderDisplayByNorm.entrySet()) {
                if (conflictingNorms.contains(e.getKey())) {
                    topConflicts.add(e.getValue());
                }
            }
            List<String> rootFileConflicts = new ArrayList<>();
            for (Map.Entry<String, String> e : rootFileDisplayByNorm.entrySet()) {
                if (conflictingNorms.contains(e.getKey())) {
                    rootFileConflicts.add(e.getValue());
                }
            }
            return new EnsureFolderBatchResult(null, List.of(), List.of(), List.of(), topConflicts, rootFileConflicts);
        }

        // Register or verify ownership of the authoritative upload batchId.
        UUID batchId = requestedBatchId != null ? requestedBatchId : UUID.randomUUID();
        Timestamp batchTs = Timestamp.from(nowMicros());
        List<Map<String, Object>> existingBatch = jdbcTemplate.queryForList("""
                SELECT owner_user_id, destination_folder_id, conflict_policy
                FROM folder_upload_batches WHERE batch_id = ? FOR UPDATE
                """, batchId);
        if (existingBatch.isEmpty()) {
            jdbcTemplate.update("""
                    INSERT INTO folder_upload_batches (
                        batch_id, owner_user_id, destination_folder_id, conflict_policy, created_at
                    ) VALUES (?, ?, ?, ?, ?)
                    """, batchId, ownerUserId, parentFolderId, policy, batchTs);
        } else {
            UUID batchOwner = (UUID) existingBatch.get(0).get("owner_user_id");
            if (!ownerUserId.equals(batchOwner)) {
                throw FolderHierarchyService.folderNotFound();
            }
            policy = (String) existingBatch.get(0).get("conflict_policy");
        }

        // Preload previously resolved mappings from earlier chunks of this exact batchId.
        Map<String, UUID> normPathToId = new HashMap<>();
        Map<String, String> priorDisplayName = new HashMap<>();
        Set<String> skippedNorms = new HashSet<>();
        List<Map<String, Object>> priorRows = jdbcTemplate.queryForList("""
                SELECT normalized_path, folder_id, display_name, was_skipped
                FROM folder_upload_batch_folders
                WHERE batch_id = ? AND owner_user_id = ?
                """, batchId, ownerUserId);
        for (Map<String, Object> pr : priorRows) {
            String np = (String) pr.get("normalized_path");
            boolean sk = Boolean.TRUE.equals(pr.get("was_skipped"));
            if (sk) {
                skippedNorms.add(np);
            } else {
                normPathToId.put(np, (UUID) pr.get("folder_id"));
                priorDisplayName.put(np, (String) pr.get("display_name"));
            }
        }

        List<EnsureFolderPathResult> mappings = new ArrayList<>(ordered.size());
        List<String> skippedPaths = new ArrayList<>();
        List<UUID> createdFolderIds = new ArrayList<>();
        Set<String> requestedNorms = byNormalized.keySet();

        int parentDepth = parentFolderId == null ? 0 : hierarchyService.getDepth(ownerUserId, parentFolderId);

        for (ValidatedRelativePath vp : ordered) {
            String normPath = vp.canonicalNormalizedPath();
            String leafDisplay = vp.displaySegments().get(vp.depth() - 1);
            String leafNorm = vp.normalizedSegments().get(vp.depth() - 1);

            // Reuse prior mapping from this exact upload batchId (keeps KEEP_BOTH / MERGE / SKIP consistent >500 paths!).
            if (skippedNorms.contains(normPath)) {
                if (requestedNorms.contains(normPath)) {
                    skippedPaths.add(vp.canonicalDisplayPath());
                    mappings.add(new EnsureFolderPathResult(
                            vp.canonicalDisplayPath(), null, leafDisplay, false, false, true, "PRIOR_BATCH_SKIPPED"));
                }
                continue;
            }
            if (normPathToId.containsKey(normPath)) {
                if (requestedNorms.contains(normPath)) {
                    mappings.add(new EnsureFolderPathResult(
                            vp.canonicalDisplayPath(),
                            normPathToId.get(normPath),
                            priorDisplayName.getOrDefault(normPath, leafDisplay),
                            false, true, false, null));
                }
                continue;
            }

            String parentNormPath = vp.depth() == 1
                    ? null
                    : String.join("/", vp.normalizedSegments().subList(0, vp.depth() - 1));

            if (parentNormPath != null && skippedNorms.contains(parentNormPath)) {
                skippedNorms.add(normPath);
                recordBatchFolder(batchId, normPath, null, ownerUserId, leafDisplay, false, true, batchTs);
                if (requestedNorms.contains(normPath)) {
                    skippedPaths.add(vp.canonicalDisplayPath());
                    mappings.add(new EnsureFolderPathResult(
                            vp.canonicalDisplayPath(), null, leafDisplay, false, false, true, "PARENT_SKIPPED"));
                }
                continue;
            }

            UUID actualParentId = parentNormPath == null ? parentFolderId : normPathToId.get(parentNormPath);
            if (parentDepth + vp.depth() > hierarchyService.getMaxDepth()) {
                throw new ApiException(
                        HttpStatus.BAD_REQUEST,
                        "folder-depth-exceeded",
                        "Maximum Folder Depth Exceeded",
                        "Creating this folder exceeds the maximum depth of " + hierarchyService.getMaxDepth() + " levels.",
                        "FOLDER_DEPTH_EXCEEDED");
            }

            hierarchyService.lockDirectory(ownerUserId, actualParentId);
            UUID existingFolderId = findActiveFolderIdByNorm(ownerUserId, actualParentId, leafNorm);
            boolean existingFileCollision = hasActiveFileByNorm(ownerUserId, actualParentId, leafNorm);

            // Never overwrite an existing file with a folder!
            if (existingFileCollision && existingFolderId == null) {
                if ("SKIP".equals(policy)) {
                    skippedNorms.add(normPath);
                    recordBatchFolder(batchId, normPath, null, ownerUserId, leafDisplay, false, true, batchTs);
                    if (requestedNorms.contains(normPath)) {
                        skippedPaths.add(vp.canonicalDisplayPath());
                        mappings.add(new EnsureFolderPathResult(
                                vp.canonicalDisplayPath(), null, leafDisplay, false, false, true, "FILE_COLLISION"));
                    }
                    continue;
                }
                if ("KEEP_BOTH".equals(policy)) {
                    String suffixed = resolveUniqueFolderNameInDir(ownerUserId, actualParentId, leafDisplay);
                    UUID createdId = insertFolderRow(ownerUserId, actualParentId, suffixed);
                    normPathToId.put(normPath, createdId);
                    priorDisplayName.put(normPath, suffixed);
                    createdFolderIds.add(createdId);
                    recordBatchFolder(batchId, normPath, createdId, ownerUserId, suffixed, true, false, batchTs);
                    if (requestedNorms.contains(normPath)) {
                        mappings.add(new EnsureFolderPathResult(
                                vp.canonicalDisplayPath(), createdId, suffixed, true, false, false, "FILE_COLLISION"));
                    }
                    continue;
                }
                throw nameConflict("A file with the name \"" + leafDisplay + "\" already exists here.");
            }

            if (existingFolderId != null) {
                if ("SKIP".equals(policy)) {
                    skippedNorms.add(normPath);
                    recordBatchFolder(batchId, normPath, null, ownerUserId, leafDisplay, false, true, batchTs);
                    if (requestedNorms.contains(normPath)) {
                        skippedPaths.add(vp.canonicalDisplayPath());
                        mappings.add(new EnsureFolderPathResult(
                                vp.canonicalDisplayPath(), null, leafDisplay, false, false, true, "FOLDER_EXISTS"));
                    }
                    continue;
                }
                if ("KEEP_BOTH".equals(policy)) {
                    String suffixed = resolveUniqueFolderNameInDir(ownerUserId, actualParentId, leafDisplay);
                    UUID createdId = insertFolderRow(ownerUserId, actualParentId, suffixed);
                    normPathToId.put(normPath, createdId);
                    priorDisplayName.put(normPath, suffixed);
                    createdFolderIds.add(createdId);
                    recordBatchFolder(batchId, normPath, createdId, ownerUserId, suffixed, true, false, batchTs);
                    if (requestedNorms.contains(normPath)) {
                        mappings.add(new EnsureFolderPathResult(
                                vp.canonicalDisplayPath(), createdId, suffixed, true, false, false, "FOLDER_EXISTS"));
                    }
                    continue;
                }
                // MERGE: reuse existing eligible ACTIVE folder without marking it created by this batch!
                normPathToId.put(normPath, existingFolderId);
                priorDisplayName.put(normPath, leafDisplay);
                recordBatchFolder(batchId, normPath, existingFolderId, ownerUserId, leafDisplay, false, false, batchTs);
                if (requestedNorms.contains(normPath)) {
                    mappings.add(new EnsureFolderPathResult(
                            vp.canonicalDisplayPath(), existingFolderId, leafDisplay, false, true, false, "FOLDER_EXISTS"));
                }
                continue;
            }

            UUID createdId = insertFolderRow(ownerUserId, actualParentId, leafDisplay);
            normPathToId.put(normPath, createdId);
            priorDisplayName.put(normPath, leafDisplay);
            createdFolderIds.add(createdId);
            recordBatchFolder(batchId, normPath, createdId, ownerUserId, leafDisplay, true, false, batchTs);
            if (requestedNorms.contains(normPath)) {
                mappings.add(new EnsureFolderPathResult(
                        vp.canonicalDisplayPath(), createdId, leafDisplay, true, false, false, null));
            }
        }

        return new EnsureFolderBatchResult(batchId, mappings, skippedPaths, createdFolderIds, List.of(), List.of());
    }

    private void recordBatchFolder(UUID batchId,
                                   String normalizedPath,
                                   UUID folderId,
                                   UUID ownerUserId,
                                   String displayName,
                                   boolean wasCreated,
                                   boolean wasSkipped,
                                   Timestamp ts) {
        jdbcTemplate.update("""
                INSERT INTO folder_upload_batch_folders (
                    batch_id, normalized_path, folder_id, owner_user_id, display_name,
                    was_created, was_skipped, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (batch_id, normalized_path) DO NOTHING
                """, batchId, normalizedPath, folderId, ownerUserId, displayName, wasCreated, wasSkipped, ts);
    }

    /**
     * Authoritatively deletes empty directories created strictly by {@code batchId}.
     * NEVER deletes:
     * <ul>
     *   <li>Pre-existing empty directories belonging to the same user (absent or {@code was_created=FALSE}).</li>
     *   <li>Folders belonging to another user or another upload batch.</li>
     *   <li>Folders concurrently renamed or modified ({@code lock_version > 0}).</li>
     *   <li>Folders containing any child folder or file (active, deleted, or pending).</li>
     * </ul>
     */
    @Transactional
    public CleanupEmptyFoldersResult cleanupEmptyFolders(UUID ownerUserId, UUID batchId, List<UUID> optionalFilterIds) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (batchId == null) {
            throw invalidParam("batchId is required for safe empty-folder cleanup.");
        }
        List<UUID> ownedBatchCheck = jdbcTemplate.query(
                "SELECT owner_user_id FROM folder_upload_batches WHERE batch_id = ? FOR UPDATE",
                (rs, i) -> rs.getObject(1, UUID.class), batchId);
        if (ownedBatchCheck.isEmpty() || !ownerUserId.equals(ownedBatchCheck.get(0))) {
            return new CleanupEmptyFoldersResult(0, optionalFilterIds != null ? optionalFilterIds.size() : 0);
        }

        jdbcTemplate.update("""
                UPDATE folder_upload_batches SET cancelled_at = COALESCE(cancelled_at, ?) WHERE batch_id = ?
                """, Timestamp.from(nowMicros()), batchId);

        // Fetch strictly folders genuinely CREATED by this exact batchId.
        List<UUID> createdInBatch = jdbcTemplate.query("""
                SELECT folder_id FROM folder_upload_batch_folders
                WHERE batch_id = ? AND owner_user_id = ? AND was_created = TRUE AND folder_id IS NOT NULL
                """, (rs, i) -> rs.getObject(1, UUID.class), batchId, ownerUserId);

        Set<UUID> allowed = new HashSet<>(createdInBatch);
        List<UUID> candidates;
        int rejectedUnowned = 0;
        if (optionalFilterIds != null && !optionalFilterIds.isEmpty()) {
            candidates = new ArrayList<>();
            for (UUID fid : new HashSet<>(optionalFilterIds)) {
                if (allowed.contains(fid)) candidates.add(fid);
                else rejectedUnowned++;
            }
        } else {
            candidates = new ArrayList<>(allowed);
        }

        Map<UUID, Integer> depthMap = new HashMap<>();
        for (UUID fid : candidates) {
            depthMap.put(fid, hierarchyService.getDepthOrZero(ownerUserId, fid));
        }
        candidates.sort((a, b) -> Integer.compare(depthMap.getOrDefault(b, 0), depthMap.getOrDefault(a, 0)));

        int deleted = 0;
        int skipped = rejectedUnowned;
        for (UUID fid : candidates) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT parent_folder_id, folder_state, lock_version FROM folders
                    WHERE folder_id = ? AND owner_user_id = ? FOR UPDATE
                    """, fid, ownerUserId);
            if (rows.isEmpty() || !"ACTIVE".equals(rows.get(0).get("folder_state"))) {
                skipped++;
                continue;
            }
            // Preserve folders concurrently renamed or otherwise modified after batch creation.
            long lockVer = ((Number) rows.get(0).get("lock_version")).longValue();
            if (lockVer > 0L) {
                skipped++;
                continue;
            }
            Integer childFolders = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM folders WHERE parent_folder_id = ? AND owner_user_id = ?",
                    Integer.class, fid, ownerUserId);
            Integer childFiles = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM files WHERE folder_id = ? AND owner_user_id = ?",
                    Integer.class, fid, ownerUserId);
            if ((childFolders != null && childFolders > 0) || (childFiles != null && childFiles > 0)) {
                skipped++;
                continue;
            }
            int n = jdbcTemplate.update(
                    "DELETE FROM folders WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE' AND lock_version = 0",
                    fid, ownerUserId);
            if (n == 1) deleted++;
            else skipped++;
        }
        return new CleanupEmptyFoldersResult(deleted, skipped);
    }

    private UUID insertFolderRow(UUID ownerUserId, UUID parentFolderId, String displayName) {
        UUID folderId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(nowMicros());
        jdbcTemplate.update("""
                INSERT INTO folders (
                    folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                    folder_state, lock_version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                """, folderId, ownerUserId, parentFolderId, displayName, displayName.toLowerCase(Locale.ROOT), ts, ts);
        return folderId;
    }

    private Set<String> findConflictingNormalizedNamesInDir(UUID ownerUserId,
                                                             UUID parentFolderId,
                                                             List<String> normalizedNames) {
        if (normalizedNames == null || normalizedNames.isEmpty()) {
            return Set.of();
        }
        String[] uniqueNames = normalizedNames.stream().distinct().toArray(String[]::new);
        Set<String> conflicts = new HashSet<>();
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(parentFolderId == null
                    ? """
                      SELECT normalized_name AS name FROM folders
                      WHERE owner_user_id = ? AND parent_folder_id IS NULL
                        AND folder_state = 'ACTIVE' AND normalized_name = ANY(?)
                      UNION
                      SELECT LOWER(display_name) AS name FROM files
                      WHERE owner_user_id = ? AND folder_id IS NULL
                        AND file_state = 'ACTIVE' AND LOWER(display_name) = ANY(?)
                      """
                    : """
                      SELECT normalized_name AS name FROM folders
                      WHERE owner_user_id = ? AND parent_folder_id = ?
                        AND folder_state = 'ACTIVE' AND normalized_name = ANY(?)
                      UNION
                      SELECT LOWER(display_name) AS name FROM files
                      WHERE owner_user_id = ? AND folder_id = ?
                        AND file_state = 'ACTIVE' AND LOWER(display_name) = ANY(?)
                      """);
            var sqlArray = con.createArrayOf("text", uniqueNames);
            int idx = 1;
            ps.setObject(idx++, ownerUserId);
            if (parentFolderId != null) ps.setObject(idx++, parentFolderId);
            ps.setArray(idx++, sqlArray);
            ps.setObject(idx++, ownerUserId);
            if (parentFolderId != null) ps.setObject(idx++, parentFolderId);
            ps.setArray(idx, sqlArray);
            return ps;
        }, rs -> {
            conflicts.add(rs.getString("name"));
        });
        return conflicts;
    }

    private UUID findActiveFolderIdByNorm(UUID ownerUserId, UUID parentFolderId, String normalizedName) {
        List<UUID> ids = parentFolderId == null
                ? jdbcTemplate.query(
                "SELECT folder_id FROM folders WHERE owner_user_id = ? AND parent_folder_id IS NULL AND folder_state = 'ACTIVE' AND normalized_name = ?",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, normalizedName)
                : jdbcTemplate.query(
                "SELECT folder_id FROM folders WHERE owner_user_id = ? AND parent_folder_id = ? AND folder_state = 'ACTIVE' AND normalized_name = ?",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, parentFolderId, normalizedName);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private boolean hasActiveFileByNorm(UUID ownerUserId, UUID folderId, String normalizedName) {
        Integer cnt = folderId == null
                ? jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND folder_id IS NULL AND file_state = 'ACTIVE' AND LOWER(display_name) = ?",
                Integer.class, ownerUserId, normalizedName)
                : jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND folder_id = ? AND file_state = 'ACTIVE' AND LOWER(display_name) = ?",
                Integer.class, ownerUserId, folderId, normalizedName);
        return cnt != null && cnt > 0;
    }

    private String resolveUniqueFolderNameInDir(UUID ownerUserId, UUID parentFolderId, String baseDisplay) {
        for (int i = 1; i <= MAX_SUFFIX_ATTEMPTS; i++) {
            String candidate = FolderNameValidator.appendNumericSuffix(baseDisplay, i);
            String norm = candidate.toLowerCase(Locale.ROOT);
            if (findActiveFolderIdByNorm(ownerUserId, parentFolderId, norm) == null
                    && !hasActiveFileByNorm(ownerUserId, parentFolderId, norm)) {
                return candidate;
            }
        }
        throw nameConflict("Could not resolve a unique folder name.");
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

        // Combined single SQL round trip for folder + file counts (zero extra RTT on cloud links).
        List<Object> countArgs = new ArrayList<>(folderArgs.size() + fileArgs.size());
        countArgs.addAll(folderArgs);
        countArgs.addAll(fileArgs);
        long total = queryCount(
                "SELECT (SELECT COUNT(*) FROM folders f WHERE f.owner_user_id = ? AND f.folder_state = 'ACTIVE' AND "
                        + folderParentPred + folderSearchPred
                        + ") + (SELECT COUNT(*) FROM files fi WHERE fi.owner_user_id = ? AND fi.file_state = 'ACTIVE' AND "
                        + fileFolderPred + fileSearchPred + ")",
                countArgs.toArray());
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
                           EXISTS (
                               SELECT 1 FROM user_stars us
                               WHERE us.user_id = f.owner_user_id AND us.item_type = 'FOLDER' AND us.item_id = f.folder_id
                           ) AS starred,
                           EXISTS (
                               SELECT 1 FROM user_pinned_folders up
                               WHERE up.user_id = f.owner_user_id AND up.folder_id = f.folder_id
                           ) AS pinned,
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
                           EXISTS (
                               SELECT 1 FROM user_stars us
                               WHERE us.user_id = fi.owner_user_id AND us.item_type = 'FILE' AND us.item_id = fi.file_id
                           ) AS starred,
                           FALSE AS pinned,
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
                rs.getTimestamp("updated_at").toInstant(),
                rs.getBoolean("starred"),
                rs.getBoolean("pinned")), params.toArray());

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
            for (UUID subId : subtreeFolderIds) {
                jdbcTemplate.update("""
                        UPDATE resource_shares
                        SET revoked_at = GREATEST(created_at, ?),
                            revision = revision + 1,
                            updated_at = GREATEST(updated_at, ?)
                        WHERE owner_user_id = ?
                          AND resource_type = 'FOLDER'
                          AND folder_id = ?
                          AND revoked_at IS NULL
                        """, nowTs, nowTs, ownerUserId, subId);
            }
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
                jdbcTemplate.update("""
                        UPDATE resource_shares
                        SET revoked_at = GREATEST(created_at, ?),
                            revision = revision + 1,
                            updated_at = GREATEST(updated_at, ?)
                        WHERE owner_user_id = ?
                          AND resource_type = 'FILE'
                          AND file_id = ?
                          AND revoked_at IS NULL
                        """, nowTs, nowTs, ownerUserId, fileId);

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
                jdbcTemplate.update(
                        "DELETE FROM user_stars WHERE user_id = ? AND item_type = 'FILE' AND item_id = ?",
                        ownerUserId, fileId);
                jdbcTemplate.update(
                        "DELETE FROM user_recent_files WHERE user_id = ? AND file_id = ?",
                        ownerUserId, fileId);
                jdbcTemplate.update(
                        "DELETE FROM resource_shares WHERE owner_user_id = ? AND resource_type = 'FILE' AND file_id = ?",
                        ownerUserId, fileId);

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

            // Transition folder subtree to PENDING_PURGE so it disappears cleanly from trash & listings,
            // and remove personal navigation references (stars/pins) so they cannot linger past deletion.
            for (UUID fid : allFolders) {
                jdbcTemplate.update("""
                        UPDATE folders SET folder_state = 'PENDING_PURGE', lock_version = lock_version + 1,
                        updated_at = GREATEST(updated_at, ?) WHERE folder_id = ? AND owner_user_id = ?
                        """, ts, fid, ownerUserId);
                jdbcTemplate.update(
                        "DELETE FROM user_stars WHERE user_id = ? AND item_type = 'FOLDER' AND item_id = ?",
                        ownerUserId, fid);
                jdbcTemplate.update(
                        "DELETE FROM user_pinned_folders WHERE user_id = ? AND folder_id = ?",
                        ownerUserId, fid);
                jdbcTemplate.update(
                        "DELETE FROM resource_shares WHERE owner_user_id = ? AND resource_type = 'FOLDER' AND folder_id = ?",
                        ownerUserId, fid);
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
