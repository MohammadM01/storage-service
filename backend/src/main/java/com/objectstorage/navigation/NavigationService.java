package com.objectstorage.navigation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Phase 15 personalised navigation service: starred files/folders, recently accessed files,
 * manually ordered pinned folders, navigation preferences, and bounded Quick Access snapshot.
 *
 * Security & lifecycle invariants:
 * - Stars, pins, and recent entries NEVER grant access. Every read joins strictly against
 *   caller-owned ACTIVE items whose full ancestor folder chain is ACTIVE (and for files,
 *   whose active version is scan-CLEAN).
 * - Never mutates {@code files.updated_at} or {@code folders.updated_at}.
 * - Disabling recent tracking never affects security events or admin audit logs.
 */
@Service
@EnableConfigurationProperties(NavigationProperties.class)
public class NavigationService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_BULK_STAR_ITEMS = 200;
    private static final int QUICK_ACCESS_RECENT_LIMIT = 6;
    private static final int QUICK_ACCESS_MODIFIED_LIMIT = 6;
    private static final int MAX_DEPTH_BOUND = 60;

    // Single bounded recursive CTE per query computing active non-trashed-ancestor folders & breadcrumb paths.
    private static final String ACTIVE_FOLDERS_CTE = """
            active_folders AS (
                SELECT f.folder_id,
                       f.parent_folder_id,
                       f.display_name,
                       f.display_name::TEXT AS path_label,
                       1 AS depth,
                       ARRAY[f.folder_id] AS visited
                FROM folders f
                WHERE f.owner_user_id = ?
                  AND f.parent_folder_id IS NULL
                  AND f.folder_state = 'ACTIVE'
                UNION ALL
                SELECT c.folder_id,
                       c.parent_folder_id,
                       c.display_name,
                       (af.path_label || ' / ' || c.display_name)::TEXT AS path_label,
                       af.depth + 1,
                       af.visited || c.folder_id
                FROM folders c
                JOIN active_folders af ON c.parent_folder_id = af.folder_id
                WHERE c.owner_user_id = ?
                  AND c.folder_state = 'ACTIVE'
                  AND NOT (c.folder_id = ANY(af.visited))
                  AND af.depth < %d
            )
            """.formatted(MAX_DEPTH_BOUND);

    private final JdbcTemplate jdbcTemplate;
    private final NavigationProperties props;
    private final Clock clock;

    public NavigationService(JdbcTemplate jdbcTemplate, NavigationProperties props, Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.props = Objects.requireNonNull(props);
        this.clock = Objects.requireNonNull(clock);
    }

    public enum AccessSource {
        DOWNLOAD_REQUEST,
        DOWNLOAD_URL,
        DETAILS_VIEW,
        VERSION_ACCESS
    }

    public record StarredItemDto(
            String itemType, // "FILE" or "FOLDER"
            UUID itemId,
            String displayName,
            UUID parentFolderId,
            String locationLabel,
            Long sizeBytes,
            String contentType,
            Integer versionCount,
            long lockVersion,
            Instant updatedAt,
            Instant starredAt,
            boolean pinned
    ) {
    }

    public record StarredPageDto(
            List<StarredItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record BulkStarItem(String itemType, UUID itemId) {
    }

    public record BulkStarResultDto(int updatedCount, int skippedCount) {
    }

    public record RecentFileDto(
            UUID fileId,
            String displayName,
            UUID parentFolderId,
            String locationLabel,
            long sizeBytes,
            String contentType,
            int versionCount,
            long lockVersion,
            Instant updatedAt,
            Instant lastAccessedAt,
            String lastAccessSource,
            boolean starred
    ) {
    }

    public record RecentPageDto(
            List<RecentFileDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages,
            boolean trackingEnabled,
            int retentionDays,
            int maxItems
    ) {
    }

    public record PinnedFolderDto(
            UUID folderId,
            UUID parentFolderId,
            String displayName,
            String locationLabel,
            int sortOrder,
            Instant updatedAt,
            Instant pinnedAt,
            boolean starred
    ) {
    }

    public record NavigationPreferencesDto(
            boolean recentTrackingEnabled,
            boolean quickAccessVisible,
            boolean quickAccessCollapsed,
            int maxPinnedFolders,
            int maxRecentItems,
            int recentRetentionDays
    ) {
    }

    public record QuickAccessFileDto(
            UUID fileId,
            String displayName,
            UUID parentFolderId,
            String locationLabel,
            long sizeBytes,
            String contentType,
            Instant timestamp,
            boolean starred
    ) {
    }

    public record QuickAccessDto(
            NavigationPreferencesDto preferences,
            List<PinnedFolderDto> pinnedFolders,
            List<QuickAccessFileDto> recentFiles,
            List<QuickAccessFileDto> recentlyModifiedFiles
    ) {
    }

    // --- 1. STARRED FILES & FOLDERS ---

    @Transactional
    public void starItem(UUID userId, String rawType, UUID itemId) {
        String itemType = normalizeItemType(rawType);
        assertItemAccessibleForOwner(userId, itemType, itemId);
        jdbcTemplate.update("""
                INSERT INTO user_stars (star_id, user_id, item_type, item_id, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, item_type, item_id) DO NOTHING
                """, UUID.randomUUID(), userId, itemType, itemId, Timestamp.from(nowMicros()));
    }

    @Transactional
    public void unstarItem(UUID userId, String rawType, UUID itemId) {
        String itemType = normalizeItemType(rawType);
        jdbcTemplate.update(
                "DELETE FROM user_stars WHERE user_id = ? AND item_type = ? AND item_id = ?",
                userId, itemType, itemId);
    }

    @Transactional
    public BulkStarResultDto bulkSetStar(UUID userId, String rawAction, List<BulkStarItem> items) {
        if (items == null || items.isEmpty()) {
            throw badRequest("At least one item is required.");
        }
        if (items.size() > MAX_BULK_STAR_ITEMS) {
            throw badRequest("At most " + MAX_BULK_STAR_ITEMS + " items may be updated per request.");
        }
        String action = rawAction == null ? "" : rawAction.trim().toUpperCase(Locale.ROOT);
        if (!"STAR".equals(action) && !"UNSTAR".equals(action)) {
            throw badRequest("action must be STAR or UNSTAR.");
        }
        int updated = 0;
        int skipped = 0;
        Timestamp now = Timestamp.from(nowMicros());
        Set<String> seen = new HashSet<>();
        for (BulkStarItem it : items) {
            if (it == null || it.itemId() == null) {
                skipped++;
                continue;
            }
            String type = normalizeItemType(it.itemType());
            if (!seen.add(type + ":" + it.itemId())) {
                skipped++;
                continue;
            }
            if ("STAR".equals(action)) {
                if (!isItemAccessibleForOwner(userId, type, it.itemId())) {
                    skipped++;
                    continue;
                }
                jdbcTemplate.update("""
                        INSERT INTO user_stars (star_id, user_id, item_type, item_id, created_at)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (user_id, item_type, item_id) DO NOTHING
                        """, UUID.randomUUID(), userId, type, it.itemId(), now);
                updated++;
            } else {
                int n = jdbcTemplate.update(
                        "DELETE FROM user_stars WHERE user_id = ? AND item_type = ? AND item_id = ?",
                        userId, type, it.itemId());
                if (n > 0) updated++;
                else skipped++;
            }
        }
        return new BulkStarResultDto(updated, skipped);
    }

    @Transactional(readOnly = true)
    public StarredPageDto listStarred(UUID userId,
                                      String rawTypeFilter,
                                      String searchQuery,
                                      String sortSpec,
                                      int page,
                                      int size) {
        if (page < 1) throw badRequest("Page must be at least 1.");
        if (size < 1 || size > MAX_PAGE_SIZE) throw badRequest("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");

        String typeFilter = (rawTypeFilter == null || rawTypeFilter.isBlank() || "ALL".equalsIgnoreCase(rawTypeFilter.trim()))
                ? null : normalizeItemType(rawTypeFilter);
        String like = buildLikePattern(searchQuery);
        boolean includeFolders = typeFilter == null || "FOLDER".equals(typeFilter);
        boolean includeFiles = typeFilter == null || "FILE".equals(typeFilter);

        List<String> branches = new ArrayList<>();
        List<Object> baseArgs = new ArrayList<>();
        baseArgs.add(userId);
        baseArgs.add(userId);

        if (includeFolders) {
            branches.add("""
                    SELECT 'FOLDER' AS item_type,
                           af.folder_id AS item_id,
                           af.display_name AS display_name,
                           LOWER(af.display_name) AS sort_name,
                           af.parent_folder_id AS parent_folder_id,
                           COALESCE(pf.path_label, 'Root') AS location_label,
                           NULL::BIGINT AS size_bytes,
                           NULL::TEXT AS content_type,
                           NULL::INTEGER AS version_count,
                           f.lock_version AS lock_version,
                           f.updated_at AS updated_at,
                           us.created_at AS starred_at,
                           EXISTS (
                               SELECT 1 FROM user_pinned_folders up
                               WHERE up.user_id = us.user_id AND up.folder_id = af.folder_id
                           ) AS pinned,
                           0 AS type_rank
                    FROM user_stars us
                    JOIN active_folders af ON af.folder_id = us.item_id
                    JOIN folders f ON f.folder_id = af.folder_id AND f.owner_user_id = us.user_id
                    LEFT JOIN active_folders pf ON pf.folder_id = af.parent_folder_id
                    WHERE us.user_id = ? AND us.item_type = 'FOLDER' %s
                    """.formatted(like != null ? "AND LOWER(af.display_name) LIKE ? ESCAPE '\\'" : ""));
            baseArgs.add(userId);
            if (like != null) baseArgs.add(like);
        }

        if (includeFiles) {
            branches.add("""
                    SELECT 'FILE' AS item_type,
                           fi.file_id AS item_id,
                           fi.display_name AS display_name,
                           LOWER(fi.display_name) AS sort_name,
                           fi.folder_id AS parent_folder_id,
                           COALESCE(af.path_label, 'Root') AS location_label,
                           av.size_bytes AS size_bytes,
                           av.content_type AS content_type,
                           (SELECT COUNT(*)::INTEGER FROM file_versions fv2
                            WHERE fv2.file_id = fi.file_id AND fv2.owner_user_id = fi.owner_user_id
                              AND fv2.version_state IN ('ACTIVE', 'SUPERSEDED')) AS version_count,
                           fi.lock_version AS lock_version,
                           fi.updated_at AS updated_at,
                           us.created_at AS starred_at,
                           FALSE AS pinned,
                           1 AS type_rank
                    FROM user_stars us
                    JOIN files fi ON fi.file_id = us.item_id AND fi.owner_user_id = us.user_id
                    JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                         AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                    LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                    WHERE us.user_id = ? AND us.item_type = 'FILE'
                      AND fi.file_state = 'ACTIVE'
                      AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL) %s
                    """.formatted(like != null ? "AND LOWER(fi.display_name) LIKE ? ESCAPE '\\'" : ""));
            baseArgs.add(userId);
            if (like != null) baseArgs.add(like);
        }

        String unionSql = String.join(" UNION ALL ", branches);
        Long totalObj = jdbcTemplate.queryForObject(
                "WITH RECURSIVE " + ACTIVE_FOLDERS_CTE + " SELECT COUNT(*) FROM (" + unionSql + ") s",
                Long.class, baseArgs.toArray());
        long total = totalObj != null ? totalObj : 0L;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new StarredPageDto(List.of(), page, size, total, totalPages);
        }

        String orderBy = resolveStarredOrderBy(sortSpec);
        List<Object> pageArgs = new ArrayList<>(baseArgs);
        pageArgs.add(size);
        pageArgs.add(offset);

        String sql = "WITH RECURSIVE " + ACTIVE_FOLDERS_CTE
                + " SELECT * FROM (" + unionSql + ") s ORDER BY " + orderBy + ", item_id ASC LIMIT ? OFFSET ?";

        List<StarredItemDto> rows = jdbcTemplate.query(sql, (rs, i) -> new StarredItemDto(
                rs.getString("item_type"),
                rs.getObject("item_id", UUID.class),
                rs.getString("display_name"),
                rs.getObject("parent_folder_id", UUID.class),
                rs.getString("location_label"),
                rs.getObject("size_bytes") != null ? rs.getLong("size_bytes") : null,
                rs.getString("content_type"),
                rs.getObject("version_count") != null ? rs.getInt("version_count") : null,
                rs.getLong("lock_version"),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getTimestamp("starred_at").toInstant(),
                rs.getBoolean("pinned")), pageArgs.toArray());

        return new StarredPageDto(rows, page, size, total, totalPages);
    }

    // --- 2. RECENTLY ACCESSED FILES ---

    /**
     * Records a single meaningful user access if tracking is enabled for {@code userId}.
     * Never throws to callers (best-effort) so navigation tracking cannot break file downloads.
     * Protected against stale concurrent timestamps via {@code WHERE EXCLUDED.last_accessed_at > current}.
     */
    @Transactional
    public void recordMeaningfulAccess(UUID userId, UUID fileId, AccessSource source) {
        recordMeaningfulAccessAt(userId, fileId, source, nowMicros());
    }

    @Transactional
    public void recordMeaningfulAccessAt(UUID userId, UUID fileId, AccessSource source, Instant accessedAt) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        Objects.requireNonNull(source, "source must not be null");
        if (!isRecentTrackingEnabled(userId)) {
            return;
        }
        if (!isFileAccessibleForOwner(userId, fileId)) {
            return;
        }
        Timestamp ts = Timestamp.from((accessedAt != null ? accessedAt : nowMicros()).truncatedTo(ChronoUnit.MICROS));
        jdbcTemplate.update("""
                INSERT INTO user_recent_files (user_id, file_id, last_accessed_at, last_access_source)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id, file_id) DO UPDATE
                    SET last_accessed_at = EXCLUDED.last_accessed_at,
                        last_access_source = EXCLUDED.last_access_source
                    WHERE EXCLUDED.last_accessed_at > user_recent_files.last_accessed_at
                """, userId, fileId, ts, source.name());

        // Cap per-user recent rows strictly at maxRecentItems (prunes only oldest overflow).
        jdbcTemplate.update("""
                DELETE FROM user_recent_files
                WHERE user_id = ?
                  AND file_id IN (
                      SELECT file_id FROM user_recent_files
                      WHERE user_id = ?
                      ORDER BY last_accessed_at DESC, file_id ASC
                      OFFSET ?
                  )
                """, userId, userId, props.maxRecentItems());
    }

    public void recordMeaningfulAccessBestEffort(UUID userId, UUID fileId, AccessSource source) {
        try {
            recordMeaningfulAccess(userId, fileId, source);
        } catch (RuntimeException ignored) {
            // Best-effort navigation history must never fail core download or detail reads.
        }
    }

    @Transactional(readOnly = true)
    public RecentPageDto listRecent(UUID userId, int page, int size) {
        if (page < 1) throw badRequest("Page must be at least 1.");
        if (size < 1 || size > MAX_PAGE_SIZE) throw badRequest("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");

        boolean trackingEnabled = isRecentTrackingEnabled(userId);
        Timestamp cutoff = Timestamp.from(nowMicros().minus(Duration.ofDays(props.recentRetentionDays())));

        Long totalObj = jdbcTemplate.queryForObject("""
                WITH RECURSIVE %s
                SELECT COUNT(*)
                FROM user_recent_files ur
                JOIN files fi ON fi.file_id = ur.file_id AND fi.owner_user_id = ur.user_id
                JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                     AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                WHERE ur.user_id = ?
                  AND ur.last_accessed_at >= ?
                  AND fi.file_state = 'ACTIVE'
                  AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL)
                """.formatted(ACTIVE_FOLDERS_CTE), Long.class, userId, userId, userId, cutoff);

        long total = totalObj != null ? totalObj : 0L;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new RecentPageDto(List.of(), page, size, total, totalPages,
                    trackingEnabled, props.recentRetentionDays(), props.maxRecentItems());
        }

        List<RecentFileDto> items = jdbcTemplate.query("""
                WITH RECURSIVE %s
                SELECT fi.file_id,
                       fi.display_name,
                       fi.folder_id AS parent_folder_id,
                       COALESCE(af.path_label, 'Root') AS location_label,
                       av.size_bytes,
                       av.content_type,
                       (SELECT COUNT(*)::INTEGER FROM file_versions fv2
                        WHERE fv2.file_id = fi.file_id AND fv2.owner_user_id = fi.owner_user_id
                          AND fv2.version_state IN ('ACTIVE', 'SUPERSEDED')) AS version_count,
                       fi.lock_version,
                       fi.updated_at,
                       ur.last_accessed_at,
                       ur.last_access_source,
                       EXISTS (
                           SELECT 1 FROM user_stars us
                           WHERE us.user_id = ur.user_id AND us.item_type = 'FILE' AND us.item_id = fi.file_id
                       ) AS starred
                FROM user_recent_files ur
                JOIN files fi ON fi.file_id = ur.file_id AND fi.owner_user_id = ur.user_id
                JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                     AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                WHERE ur.user_id = ?
                  AND ur.last_accessed_at >= ?
                  AND fi.file_state = 'ACTIVE'
                  AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL)
                ORDER BY ur.last_accessed_at DESC, fi.file_id ASC
                LIMIT ? OFFSET ?
                """.formatted(ACTIVE_FOLDERS_CTE),
                (rs, i) -> new RecentFileDto(
                        rs.getObject("file_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getObject("parent_folder_id", UUID.class),
                        rs.getString("location_label"),
                        rs.getLong("size_bytes"),
                        rs.getString("content_type"),
                        rs.getInt("version_count"),
                        rs.getLong("lock_version"),
                        rs.getTimestamp("updated_at").toInstant(),
                        rs.getTimestamp("last_accessed_at").toInstant(),
                        rs.getString("last_access_source"),
                        rs.getBoolean("starred")),
                userId, userId, userId, cutoff, size, offset);

        return new RecentPageDto(items, page, size, total, totalPages,
                trackingEnabled, props.recentRetentionDays(), props.maxRecentItems());
    }

    @Transactional
    public void removeRecentFile(UUID userId, UUID fileId) {
        jdbcTemplate.update("DELETE FROM user_recent_files WHERE user_id = ? AND file_id = ?", userId, fileId);
    }

    @Transactional
    public int clearRecentHistory(UUID userId) {
        return jdbcTemplate.update("DELETE FROM user_recent_files WHERE user_id = ?", userId);
    }

    // --- 3. PINNED FOLDERS ---

    @Transactional
    public PinnedFolderDto pinFolder(UUID userId, UUID folderId) {
        lockUserPinNamespace(userId);
        assertItemAccessibleForOwner(userId, "FOLDER", folderId);

        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_pinned_folders WHERE user_id = ? AND folder_id = ?",
                Integer.class, userId, folderId);
        if (exists != null && exists == 0) {
            Integer activeCount = jdbcTemplate.queryForObject("""
                    WITH RECURSIVE %s
                    SELECT COUNT(*)
                    FROM user_pinned_folders up
                    JOIN active_folders af ON af.folder_id = up.folder_id
                    WHERE up.user_id = ?
                    """.formatted(ACTIVE_FOLDERS_CTE), Integer.class, userId, userId, userId);
            if (activeCount != null && activeCount >= props.maxPinnedFolders()) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "pin-limit-reached",
                        "Pinned Folder Limit Reached",
                        "You can pin up to " + props.maxPinnedFolders() + " folders. Unpin one first.",
                        "PIN_LIMIT_EXCEEDED");
            }
            // Remove any stale hidden/trashed pins if they somehow remained before inserting at end.
            Integer maxOrder = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(MAX(sort_order), -1) FROM user_pinned_folders WHERE user_id = ?",
                    Integer.class, userId);
            int nextOrder = (maxOrder != null ? maxOrder : -1) + 1;
            jdbcTemplate.update("""
                    INSERT INTO user_pinned_folders (user_id, folder_id, sort_order, created_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (user_id, folder_id) DO NOTHING
                    """, userId, folderId, nextOrder, Timestamp.from(nowMicros()));
        }

        return listPinnedFolders(userId).stream()
                .filter(p -> p.folderId().equals(folderId))
                .findFirst()
                .orElseThrow(NavigationService::itemNotFound);
    }

    @Transactional
    public void unpinFolder(UUID userId, UUID folderId) {
        lockUserPinNamespace(userId);
        jdbcTemplate.update("DELETE FROM user_pinned_folders WHERE user_id = ? AND folder_id = ?", userId, folderId);
    }

    @Transactional
    public List<PinnedFolderDto> reorderPinnedFolders(UUID userId, List<UUID> orderedFolderIds) {
        lockUserPinNamespace(userId);
        if (orderedFolderIds == null || orderedFolderIds.size() > props.maxPinnedFolders()) {
            throw badRequest("Provide at most " + props.maxPinnedFolders() + " pinned folder IDs.");
        }
        Set<UUID> unique = new HashSet<>(orderedFolderIds);
        if (unique.size() != orderedFolderIds.size()) {
            throw badRequest("Duplicate folder IDs are not allowed.");
        }
        List<UUID> currentPinned = jdbcTemplate.query(
                "SELECT folder_id FROM user_pinned_folders WHERE user_id = ? ORDER BY sort_order ASC, folder_id ASC",
                (rs, i) -> rs.getObject(1, UUID.class), userId);
        Set<UUID> currentSet = new HashSet<>(currentPinned);
        for (UUID fid : orderedFolderIds) {
            if (!currentSet.contains(fid)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "pinned-folder-not-found",
                        "Pinned Folder Not Found", "One or more folders are not pinned by your account.",
                        "PINNED_FOLDER_NOT_FOUND");
            }
        }
        int order = 0;
        for (UUID fid : orderedFolderIds) {
            jdbcTemplate.update(
                    "UPDATE user_pinned_folders SET sort_order = ? WHERE user_id = ? AND folder_id = ?",
                    order++, userId, fid);
        }
        // Keep any omitted (e.g., trashed) pins safely behind visible ones without dropping them.
        for (UUID fid : currentPinned) {
            if (!unique.contains(fid)) {
                jdbcTemplate.update(
                        "UPDATE user_pinned_folders SET sort_order = ? WHERE user_id = ? AND folder_id = ?",
                        order++, userId, fid);
            }
        }
        return listPinnedFolders(userId);
    }

    @Transactional(readOnly = true)
    public List<PinnedFolderDto> listPinnedFolders(UUID userId) {
        return jdbcTemplate.query("""
                WITH RECURSIVE %s
                SELECT af.folder_id,
                       af.parent_folder_id,
                       af.display_name,
                       COALESCE(pf.path_label, 'Root') AS location_label,
                       up.sort_order,
                       f.updated_at,
                       up.created_at AS pinned_at,
                       EXISTS (
                           SELECT 1 FROM user_stars us
                           WHERE us.user_id = up.user_id AND us.item_type = 'FOLDER' AND us.item_id = af.folder_id
                       ) AS starred
                FROM user_pinned_folders up
                JOIN active_folders af ON af.folder_id = up.folder_id
                JOIN folders f ON f.folder_id = af.folder_id AND f.owner_user_id = up.user_id
                LEFT JOIN active_folders pf ON pf.folder_id = af.parent_folder_id
                WHERE up.user_id = ?
                ORDER BY up.sort_order ASC, af.folder_id ASC
                LIMIT ?
                """.formatted(ACTIVE_FOLDERS_CTE),
                (rs, i) -> new PinnedFolderDto(
                        rs.getObject("folder_id", UUID.class),
                        rs.getObject("parent_folder_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("location_label"),
                        rs.getInt("sort_order"),
                        rs.getTimestamp("updated_at").toInstant(),
                        rs.getTimestamp("pinned_at").toInstant(),
                        rs.getBoolean("starred")),
                userId, userId, userId, props.maxPinnedFolders());
    }

    // --- 4. PREFERENCES ---

    @Transactional(readOnly = true)
    public NavigationPreferencesDto getPreferences(UUID userId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT recent_tracking_enabled, quick_access_visible, quick_access_collapsed
                FROM user_navigation_preferences WHERE user_id = ?
                """, userId);
        if (rows.isEmpty()) {
            return new NavigationPreferencesDto(true, true, false,
                    props.maxPinnedFolders(), props.maxRecentItems(), props.recentRetentionDays());
        }
        Map<String, Object> r = rows.get(0);
        return new NavigationPreferencesDto(
                Boolean.TRUE.equals(r.get("recent_tracking_enabled")),
                Boolean.TRUE.equals(r.get("quick_access_visible")),
                Boolean.TRUE.equals(r.get("quick_access_collapsed")),
                props.maxPinnedFolders(),
                props.maxRecentItems(),
                props.recentRetentionDays());
    }

    @Transactional
    public NavigationPreferencesDto updatePreferences(UUID userId,
                                                      Boolean recentTrackingEnabled,
                                                      Boolean quickAccessVisible,
                                                      Boolean quickAccessCollapsed) {
        NavigationPreferencesDto current = getPreferences(userId);
        boolean nextRecent = recentTrackingEnabled != null ? recentTrackingEnabled : current.recentTrackingEnabled();
        boolean nextVisible = quickAccessVisible != null ? quickAccessVisible : current.quickAccessVisible();
        boolean nextCollapsed = quickAccessCollapsed != null ? quickAccessCollapsed : current.quickAccessCollapsed();
        jdbcTemplate.update("""
                INSERT INTO user_navigation_preferences (
                    user_id, recent_tracking_enabled, quick_access_visible, quick_access_collapsed, updated_at
                ) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET
                    recent_tracking_enabled = EXCLUDED.recent_tracking_enabled,
                    quick_access_visible = EXCLUDED.quick_access_visible,
                    quick_access_collapsed = EXCLUDED.quick_access_collapsed,
                    updated_at = EXCLUDED.updated_at
                """, userId, nextRecent, nextVisible, nextCollapsed, Timestamp.from(nowMicros()));
        return new NavigationPreferencesDto(nextRecent, nextVisible, nextCollapsed,
                props.maxPinnedFolders(), props.maxRecentItems(), props.recentRetentionDays());
    }

    // --- 5. QUICK ACCESS ---

    @Transactional(readOnly = true)
    public QuickAccessDto getQuickAccess(UUID userId) {
        NavigationPreferencesDto prefs = getPreferences(userId);
        List<PinnedFolderDto> pinned = listPinnedFolders(userId);

        Timestamp cutoff = Timestamp.from(nowMicros().minus(Duration.ofDays(props.recentRetentionDays())));
        List<QuickAccessFileDto> recent = jdbcTemplate.query("""
                WITH RECURSIVE %s
                SELECT fi.file_id, fi.display_name, fi.folder_id AS parent_folder_id,
                       COALESCE(af.path_label, 'Root') AS location_label,
                       av.size_bytes, av.content_type, ur.last_accessed_at AS ts,
                       EXISTS (
                           SELECT 1 FROM user_stars us
                           WHERE us.user_id = ur.user_id AND us.item_type = 'FILE' AND us.item_id = fi.file_id
                       ) AS starred
                FROM user_recent_files ur
                JOIN files fi ON fi.file_id = ur.file_id AND fi.owner_user_id = ur.user_id
                JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                     AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                WHERE ur.user_id = ?
                  AND ur.last_accessed_at >= ?
                  AND fi.file_state = 'ACTIVE'
                  AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL)
                ORDER BY ur.last_accessed_at DESC, fi.file_id ASC
                LIMIT ?
                """.formatted(ACTIVE_FOLDERS_CTE),
                (rs, i) -> new QuickAccessFileDto(
                        rs.getObject("file_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getObject("parent_folder_id", UUID.class),
                        rs.getString("location_label"),
                        rs.getLong("size_bytes"),
                        rs.getString("content_type"),
                        rs.getTimestamp("ts").toInstant(),
                        rs.getBoolean("starred")),
                userId, userId, userId, cutoff, QUICK_ACCESS_RECENT_LIMIT);

        List<QuickAccessFileDto> modified = jdbcTemplate.query("""
                WITH RECURSIVE %s
                SELECT fi.file_id, fi.display_name, fi.folder_id AS parent_folder_id,
                       COALESCE(af.path_label, 'Root') AS location_label,
                       av.size_bytes, av.content_type, fi.updated_at AS ts,
                       EXISTS (
                           SELECT 1 FROM user_stars us
                           WHERE us.user_id = fi.owner_user_id AND us.item_type = 'FILE' AND us.item_id = fi.file_id
                       ) AS starred
                FROM files fi
                JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                     AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                WHERE fi.owner_user_id = ?
                  AND fi.file_state = 'ACTIVE'
                  AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL)
                ORDER BY fi.updated_at DESC, fi.file_id ASC
                LIMIT ?
                """.formatted(ACTIVE_FOLDERS_CTE),
                (rs, i) -> new QuickAccessFileDto(
                        rs.getObject("file_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getObject("parent_folder_id", UUID.class),
                        rs.getString("location_label"),
                        rs.getLong("size_bytes"),
                        rs.getString("content_type"),
                        rs.getTimestamp("ts").toInstant(),
                        rs.getBoolean("starred")),
                userId, userId, userId, QUICK_ACCESS_MODIFIED_LIMIT);

        return new QuickAccessDto(prefs, pinned, recent, modified);
    }

    // --- 6. MAINTENANCE & LIFECYCLE CLEANUP ---

    @Transactional
    public int cleanupExpiredRecentAccessBatch() {
        Timestamp cutoff = Timestamp.from(nowMicros().minus(Duration.ofDays(props.recentRetentionDays())));
        return jdbcTemplate.update("""
                DELETE FROM user_recent_files
                WHERE (user_id, file_id) IN (
                    SELECT user_id, file_id FROM user_recent_files
                    WHERE last_accessed_at < ?
                    ORDER BY last_accessed_at ASC
                    LIMIT ?
                )
                """, cutoff, props.cleanupBatchSize());
    }

    @Transactional
    public void removeStarsForFile(UUID ownerUserId, UUID fileId) {
        jdbcTemplate.update("DELETE FROM user_stars WHERE user_id = ? AND item_type = 'FILE' AND item_id = ?",
                ownerUserId, fileId);
        jdbcTemplate.update("DELETE FROM user_recent_files WHERE user_id = ? AND file_id = ?",
                ownerUserId, fileId);
    }

    @Transactional
    public void removeReferencesForFolders(UUID ownerUserId, List<UUID> folderIds) {
        if (folderIds == null || folderIds.isEmpty()) return;
        for (UUID fid : folderIds) {
            jdbcTemplate.update("DELETE FROM user_stars WHERE user_id = ? AND item_type = 'FOLDER' AND item_id = ?",
                    ownerUserId, fid);
            jdbcTemplate.update("DELETE FROM user_pinned_folders WHERE user_id = ? AND folder_id = ?",
                    ownerUserId, fid);
        }
    }

    @Transactional
    public void purgeUserNavigationData(UUID userId) {
        jdbcTemplate.update("DELETE FROM user_stars WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM user_recent_files WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM user_pinned_folders WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM user_navigation_preferences WHERE user_id = ?", userId);
    }

    // --- Helpers ---

    private boolean isRecentTrackingEnabled(UUID userId) {
        List<Boolean> res = jdbcTemplate.query(
                "SELECT recent_tracking_enabled FROM user_navigation_preferences WHERE user_id = ?",
                (rs, i) -> rs.getBoolean(1), userId);
        return res.isEmpty() || Boolean.TRUE.equals(res.get(0));
    }

    private void lockUserPinNamespace(UUID userId) {
        jdbcTemplate.execute("SELECT pg_advisory_xact_lock(hashtextextended('pin:" + userId + "', 0))");
    }

    private void assertItemAccessibleForOwner(UUID userId, String itemType, UUID itemId) {
        if (!isItemAccessibleForOwner(userId, itemType, itemId)) {
            throw itemNotFound();
        }
    }

    private boolean isItemAccessibleForOwner(UUID userId, String itemType, UUID itemId) {
        if ("FOLDER".equals(itemType)) {
            Integer cnt = jdbcTemplate.queryForObject("""
                    WITH RECURSIVE %s
                    SELECT COUNT(*) FROM active_folders WHERE folder_id = ?
                    """.formatted(ACTIVE_FOLDERS_CTE), Integer.class, userId, userId, itemId);
            return cnt != null && cnt > 0;
        }
        return isFileAccessibleForOwner(userId, itemId);
    }

    private boolean isFileAccessibleForOwner(UUID userId, UUID fileId) {
        Integer cnt = jdbcTemplate.queryForObject("""
                WITH RECURSIVE %s
                SELECT COUNT(*)
                FROM files fi
                JOIN file_versions av ON av.file_id = fi.file_id AND av.owner_user_id = fi.owner_user_id
                                     AND av.version_state = 'ACTIVE' AND av.scan_status = 'CLEAN'
                LEFT JOIN active_folders af ON af.folder_id = fi.folder_id
                WHERE fi.file_id = ?
                  AND fi.owner_user_id = ?
                  AND fi.file_state = 'ACTIVE'
                  AND (fi.folder_id IS NULL OR af.folder_id IS NOT NULL)
                """.formatted(ACTIVE_FOLDERS_CTE), Integer.class, userId, userId, fileId, userId);
        return cnt != null && cnt > 0;
    }

    private static String normalizeItemType(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!"FILE".equals(s) && !"FOLDER".equals(s)) {
            throw badRequest("itemType must be FILE or FOLDER.");
        }
        return s;
    }

    private static String resolveStarredOrderBy(String sortSpec) {
        String s = sortSpec == null ? "starredat,desc" : sortSpec.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "name,asc", "displayname,asc" -> "type_rank ASC, sort_name ASC";
            case "name,desc", "displayname,desc" -> "type_rank ASC, sort_name DESC";
            case "size,asc", "sizebytes,asc" -> "type_rank ASC, COALESCE(size_bytes, 0) ASC, sort_name ASC";
            case "size,desc", "sizebytes,desc" -> "type_rank ASC, COALESCE(size_bytes, 0) DESC, sort_name ASC";
            case "updatedat,desc", "modified,desc" -> "type_rank ASC, updated_at DESC";
            case "updatedat,asc", "modified,asc" -> "type_rank ASC, updated_at ASC";
            case "starredat,asc" -> "starred_at ASC";
            default -> "starred_at DESC";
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

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException itemNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "item-not-found", "Item Not Found",
                "The requested item does not exist or is not accessible.", "ITEM_NOT_FOUND");
    }

    private static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter",
                message, "INVALID_PARAMETER");
    }
}
