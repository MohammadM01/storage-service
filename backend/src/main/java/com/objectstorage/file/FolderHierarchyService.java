package com.objectstorage.file;

import com.objectstorage.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Reusable PostgreSQL recursive-CTE hierarchy validation & traversal service.
 * Enforces configurable max depth (default 50), cycle detection, owner isolation,
 * and active-ancestor invariants without Java recursion (zero stack-overflow risk).
 * Designed for direct reuse by future folder move operations.
 */
@Service
public class FolderHierarchyService {

    private final JdbcTemplate jdbcTemplate;
    private final int maxDepth;

    public FolderHierarchyService(JdbcTemplate jdbcTemplate,
                                  @Value("${app.folders.max-depth:50}") int maxDepth) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.maxDepth = Math.max(1, maxDepth);
    }

    public record BreadcrumbDto(UUID folderId, String displayName, int depth) {
    }

    public int getMaxDepth() {
        return maxDepth;
    }

    /**
     * Acquires a PostgreSQL transaction-scoped advisory lock for the exact logical directory
     * {@code (ownerUserId, folderIdOrRoot)}. Serializes concurrent cross-table file-vs-folder
     * creation, rename, and restore inside the same directory (including virtual root NULL)
     * across multiple JVMs without affecting unrelated directories or users.
     */
    public void lockDirectory(UUID ownerUserId, UUID folderId) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        String key = "obstrix:dir:" + ownerUserId + ":" + (folderId != null ? folderId : "ROOT");
        jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, key);
    }

    /**
     * Validates that {@code parentFolderId} (if non-null) exists, belongs to {@code ownerUserId},
     * has an unbroken ACTIVE ancestor chain, and has depth strictly below {@code maxDepth}.
     *
     * @return depth of the validated parent (0 for root), so the new child will be at depth + 1.
     */
    public int validateParentForNewChild(UUID ownerUserId, UUID parentFolderId) {
        if (parentFolderId == null) {
            return 0;
        }
        List<AncestorRow> ancestors = queryAncestors(ownerUserId, parentFolderId);
        if (ancestors.isEmpty()) {
            throw folderNotFound();
        }
        boolean cycleDetected = ancestors.get(0).cycleDetected();
        if (cycleDetected) {
            throw new ApiException(HttpStatus.CONFLICT, "folder-cycle",
                    "Invalid Folder Hierarchy", "Circular folder hierarchy detected.", "FOLDER_CYCLE");
        }
        for (AncestorRow row : ancestors) {
            if (!"ACTIVE".equals(row.folderState())) {
                throw new ApiException(HttpStatus.CONFLICT, "parent-folder-unavailable",
                        "Parent Folder Unavailable",
                        "The destination folder or one of its parent folders is deleted or unavailable.",
                        "DESTINATION_FOLDER_UNAVAILABLE");
            }
        }
        int depth = ancestors.size();
        if (depth >= maxDepth) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "max-folder-depth",
                    "Maximum Folder Depth Exceeded",
                    "Folders cannot be nested deeper than " + maxDepth + " levels.",
                    "MAX_FOLDER_DEPTH_EXCEEDED");
        }
        return depth;
    }

    /**
     * Reusable cycle & depth validator for future folder move operations.
     */
    public void assertCanMoveInto(UUID ownerUserId, UUID folderId, UUID targetParentFolderId) {
        if (targetParentFolderId == null) {
            return;
        }
        if (folderId.equals(targetParentFolderId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "folder-self-parent",
                    "Invalid Destination", "A folder cannot be moved into itself.", "FOLDER_SELF_PARENT");
        }
        List<AncestorRow> targetAncestors = queryAncestors(ownerUserId, targetParentFolderId);
        if (targetAncestors.isEmpty()) {
            throw folderNotFound();
        }
        for (AncestorRow row : targetAncestors) {
            if (row.folderId().equals(folderId)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "folder-cycle",
                        "Invalid Destination",
                        "A folder cannot be moved into one of its own subfolders.",
                        "FOLDER_CYCLE");
            }
            if (!"ACTIVE".equals(row.folderState())) {
                throw new ApiException(HttpStatus.CONFLICT, "parent-folder-unavailable",
                        "Parent Folder Unavailable",
                        "The destination folder is deleted or unavailable.",
                        "DESTINATION_FOLDER_UNAVAILABLE");
            }
        }
        int subtreeHeight = queryMaxSubtreeDepth(ownerUserId, folderId);
        if (targetAncestors.size() + 1 + subtreeHeight > maxDepth) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "max-folder-depth",
                    "Maximum Folder Depth Exceeded",
                    "Moving this folder would exceed the maximum nesting depth of " + maxDepth + " levels.",
                    "MAX_FOLDER_DEPTH_EXCEEDED");
        }
    }

    public int getDepth(UUID ownerUserId, UUID folderId) {
        if (folderId == null) {
            return 0;
        }
        List<AncestorRow> ancestors = queryAncestors(ownerUserId, folderId);
        if (ancestors.isEmpty()) {
            throw folderNotFound();
        }
        return ancestors.size();
    }

    public int getDepthOrZero(UUID ownerUserId, UUID folderId) {
        if (folderId == null) {
            return 0;
        }
        return queryAncestors(ownerUserId, folderId).size();
    }

    /**
     * Returns true when {@code folderId} is null (virtual root) or the folder and all of its
     * ancestors are owned by {@code ownerUserId} and in {@code ACTIVE} state.
     */
    public boolean isFolderChainActive(UUID ownerUserId, UUID folderId) {
        if (folderId == null) {
            return true;
        }
        List<AncestorRow> ancestors = queryAncestors(ownerUserId, folderId);
        if (ancestors.isEmpty()) {
            return false;
        }
        for (AncestorRow row : ancestors) {
            if (row.cycleDetected() || !"ACTIVE".equals(row.folderState())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns root-to-current ordered breadcrumbs for an ACTIVE owned folder.
     */
    public List<BreadcrumbDto> getBreadcrumbs(UUID ownerUserId, UUID folderId) {
        if (folderId == null) {
            return List.of();
        }
        List<AncestorRow> ancestors = queryAncestors(ownerUserId, folderId);
        if (ancestors.isEmpty()) {
            throw folderNotFound();
        }
        for (AncestorRow row : ancestors) {
            if (row.cycleDetected() || !"ACTIVE".equals(row.folderState())) {
                throw folderNotFound();
            }
        }
        List<BreadcrumbDto> result = new ArrayList<>(ancestors.size());
        List<AncestorRow> reversed = new ArrayList<>(ancestors);
        Collections.reverse(reversed);
        for (int i = 0; i < reversed.size(); i++) {
            AncestorRow r = reversed.get(i);
            result.add(new BreadcrumbDto(r.folderId(), r.displayName(), i + 1));
        }
        return result;
    }

    /**
     * Returns immediate-to-root ancestor chain with cycle protection, ordered leaf -> root.
     */
    private List<AncestorRow> queryAncestors(UUID ownerUserId, UUID leafFolderId) {
        int bound = maxDepth + 2;
        return jdbcTemplate.query("""
                WITH RECURSIVE ancestors AS (
                    SELECT f.folder_id, f.parent_folder_id, f.display_name, f.folder_state,
                           1 AS step,
                           ARRAY[f.folder_id] AS visited,
                           FALSE AS has_cycle
                    FROM folders f
                    WHERE f.folder_id = ?
                      AND f.owner_user_id = ?
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, p.display_name, p.folder_state,
                           a.step + 1,
                           a.visited || p.folder_id,
                           (p.folder_id = ANY(a.visited))
                    FROM folders p
                    JOIN ancestors a ON a.parent_folder_id = p.folder_id
                    WHERE p.owner_user_id = ?
                      AND NOT a.has_cycle
                      AND a.step < ?
                )
                SELECT folder_id, display_name, folder_state, has_cycle
                FROM ancestors
                ORDER BY step ASC
                """,
                (rs, i) -> new AncestorRow(
                        rs.getObject("folder_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("folder_state"),
                        rs.getBoolean("has_cycle")),
                leafFolderId, ownerUserId, ownerUserId, bound);
    }

    private int queryMaxSubtreeDepth(UUID ownerUserId, UUID rootFolderId) {
        int bound = maxDepth + 2;
        Integer max = jdbcTemplate.queryForObject("""
                WITH RECURSIVE sub AS (
                    SELECT folder_id, 0 AS depth, ARRAY[folder_id] AS visited
                    FROM folders
                    WHERE folder_id = ? AND owner_user_id = ?
                    UNION ALL
                    SELECT c.folder_id, s.depth + 1, s.visited || c.folder_id
                    FROM folders c
                    JOIN sub s ON c.parent_folder_id = s.folder_id
                    WHERE c.owner_user_id = ?
                      AND NOT (c.folder_id = ANY(s.visited))
                      AND s.depth < ?
                )
                SELECT COALESCE(MAX(depth), 0) FROM sub
                """, Integer.class, rootFolderId, ownerUserId, ownerUserId, bound);
        return max != null ? max : 0;
    }

    private record AncestorRow(UUID folderId, String displayName, String folderState, boolean cycleDetected) {
    }

    static ApiException folderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "folder-not-found",
                "Folder Not Found", "The requested folder was not found.", "FOLDER_NOT_FOUND");
    }
}
