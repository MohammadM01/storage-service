package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.file.FolderHierarchyService.BreadcrumbDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Centralized authorization engine for Phase 20.1 private user-to-user collaboration.
 *
 * Security invariants:
 * - Single authoritative resolver for OWNER, direct grant, and inherited folder grant access.
 * - Uses bounded, cycle-safe recursive PostgreSQL CTEs (never materializes per-descendant grant rows).
 * - Platform ADMIN role grants ZERO implicit access to private user files.
 * - Both resource owner and recipient must be ACTIVE + APPROVED + email_verified.
 * - Active lifecycle chain required (any deleted/purged file or ancestor folder blocks access).
 * - Scan status gate matches application policy (CLEAN required when malware scanning enabled).
 * - Strongest applicable grant wins (DOWNLOADER > VIEWER).
 * - Redacts private ancestor folders outside the caller's authorized shared root boundary.
 */
@Service
public class ResourceAccessService {

    public enum ResourceType {
        FILE,
        FOLDER
    }

    public enum SharePermission {
        VIEWER,
        DOWNLOADER,
        EDITOR;

        public boolean allowsDownload() {
            return this == DOWNLOADER || this == EDITOR;
        }

        public boolean allowsWrite() {
            return this == EDITOR;
        }

        public int rank() {
            return switch (this) {
                case VIEWER -> 1;
                case DOWNLOADER -> 2;
                case EDITOR -> 3;
            };
        }

        public static SharePermission strongest(SharePermission a, SharePermission b) {
            if (a == null) return b;
            if (b == null) return a;
            return a.rank() >= b.rank() ? a : b;
        }

        public static SharePermission parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-permission",
                        "Invalid Permission", "Permission must be VIEWER, DOWNLOADER, or EDITOR.", "INVALID_PERMISSION");
            }
            return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
                case "VIEWER" -> VIEWER;
                case "DOWNLOADER" -> DOWNLOADER;
                case "EDITOR" -> EDITOR;
                default -> throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-permission",
                        "Invalid Permission", "Permission must be VIEWER, DOWNLOADER, or EDITOR.", "INVALID_PERMISSION");
            };
        }
    }

    public enum ResourceAction {
        VIEW_METADATA,
        LIST_FOLDER,
        PREVIEW,
        DOWNLOAD,
        UPLOAD_FILE,
        CREATE_SUBFOLDER,
        UPLOAD_NEW_VERSION,
        RENAME,
        MANAGE_ACCESS
    }

    public enum AccessSource {
        OWNER,
        DIRECT,
        INHERITED,
        DIRECT_AND_INHERITED
    }

    public record EffectiveAccess(
            ResourceType resourceType,
            UUID resourceId,
            UUID ownerUserId,
            String ownerEmail,
            AccessSource source,
            SharePermission effectivePermission,
            UUID directShareId,
            SharePermission directPermission,
            SharePermission inheritedPermission,
            UUID authorizedRootFolderId,
            List<BreadcrumbDto> safeBreadcrumbs
    ) {
        public boolean canPerform(ResourceAction action) {
            if (source == AccessSource.OWNER) {
                return true;
            }
            return switch (action) {
                case VIEW_METADATA, LIST_FOLDER, PREVIEW -> effectivePermission != null;
                case DOWNLOAD -> effectivePermission == SharePermission.DOWNLOADER
                        || effectivePermission == SharePermission.EDITOR;
                case UPLOAD_FILE, CREATE_SUBFOLDER, UPLOAD_NEW_VERSION, RENAME ->
                        effectivePermission == SharePermission.EDITOR;
                case MANAGE_ACCESS -> false;
            };
        }
    }

    public record SharedFileAccessRef(
            UUID fileId,
            UUID ownerUserId,
            String ownerEmail,
            String displayName,
            String objectKey,
            String contentType,
            long sizeBytes,
            String sha256,
            long lockVersion,
            Instant updatedAt,
            UUID parentFolderId,
            EffectiveAccess access
    ) {
    }

    public record InheritedFolderGrant(
            boolean hasInheritedAccess,
            SharePermission strongestInheritedPermission,
            UUID nearestGrantFolderId
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final FolderHierarchyService folderHierarchyService;
    private final boolean malwareScanEnabled;

    public ResourceAccessService(JdbcTemplate jdbcTemplate,
                                 FolderHierarchyService folderHierarchyService,
                                 @Value("${malware.scan.enabled:true}") boolean malwareScanEnabled) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.malwareScanEnabled = malwareScanEnabled;
    }

    public boolean isScanAllowed(String scanStatus) {
        if (malwareScanEnabled) {
            return "CLEAN".equals(scanStatus);
        }
        return "CLEAN".equals(scanStatus) || "SKIPPED".equals(scanStatus);
    }

    public boolean isUserEligible(UUID userId) {
        if (userId == null) return false;
        Boolean ok = jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM users
                    WHERE user_id = ?
                      AND account_status = 'ACTIVE'
                      AND approval_status = 'APPROVED'
                      AND email_verified = TRUE
                )
                """, Boolean.class, userId);
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Resolves effective access for a folder. Returns empty if inaccessible, deleted,
     * ancestor-deleted, or either party is ineligible.
     */
    public Optional<EffectiveAccess> resolveFolderAccess(UUID actorUserId, UUID folderId) {
        if (actorUserId == null || folderId == null || !isUserEligible(actorUserId)) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT f.folder_id, f.owner_user_id, f.parent_folder_id, f.display_name, f.folder_state,
                       u.email AS owner_email,
                       u.account_status AS owner_account_status,
                       u.approval_status AS owner_approval_status,
                       u.email_verified AS owner_email_verified
                FROM folders f
                JOIN users u ON u.user_id = f.owner_user_id
                WHERE f.folder_id = ?
                  AND f.folder_state = 'ACTIVE'
                """, folderId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> folder = rows.get(0);
        UUID ownerId = (UUID) folder.get("owner_user_id");
        String ownerEmail = (String) folder.get("owner_email");

        if (!isOwnerEligibleRow(folder)) {
            return Optional.empty();
        }

        // Load full ancestor chain bottom-up using cycle-safe bounded CTE (folderId -> ... -> root).
        int maxDepth = folderHierarchyService.getMaxDepth();
        List<Map<String, Object>> chain = jdbcTemplate.queryForList("""
                WITH RECURSIVE anc AS (
                    SELECT f.folder_id, f.parent_folder_id, f.display_name, f.folder_state,
                           0 AS depth, ARRAY[f.folder_id] AS visited
                    FROM folders f
                    WHERE f.folder_id = ? AND f.owner_user_id = ?
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, p.display_name, p.folder_state,
                           a.depth + 1, a.visited || p.folder_id
                    FROM folders p
                    JOIN anc a ON p.folder_id = a.parent_folder_id
                    WHERE p.owner_user_id = ?
                      AND a.depth < ?
                      AND NOT (p.folder_id = ANY(a.visited))
                )
                SELECT a.folder_id, a.parent_folder_id, a.display_name, a.folder_state, a.depth,
                       rs.share_id, rs.permission
                FROM anc a
                LEFT JOIN resource_shares rs
                  ON rs.resource_type = 'FOLDER'
                 AND rs.folder_id = a.folder_id
                 AND rs.owner_user_id = ?
                 AND rs.recipient_user_id = ?
                 AND rs.revoked_at IS NULL
                ORDER BY a.depth ASC
                """, folderId, ownerId, ownerId, maxDepth, ownerId, actorUserId);

        if (chain.isEmpty()) {
            return Optional.empty();
        }
        // Verify unbroken active chain all the way to root (depth N must have NULL parent_folder_id).
        for (Map<String, Object> node : chain) {
            if (!"ACTIVE".equals(node.get("folder_state"))) {
                return Optional.empty();
            }
        }
        Map<String, Object> topNode = chain.get(chain.size() - 1);
        if (topNode.get("parent_folder_id") != null) {
            // Truncated or cyclic ancestor chain -> fail closed.
            return Optional.empty();
        }

        if (actorUserId.equals(ownerId)) {
            List<BreadcrumbDto> crumbs = buildRootToLeafBreadcrumbs(chain, chain.size() - 1);
            return Optional.of(new EffectiveAccess(
                    ResourceType.FOLDER, folderId, ownerId, ownerEmail,
                    AccessSource.OWNER, SharePermission.DOWNLOADER,
                    null, null, null, null, crumbs));
        }

        UUID directShareId = null;
        SharePermission directPerm = null;
        SharePermission inheritedPerm = null;
        int highestSharedDepth = -1;
        UUID highestSharedFolderId = null;

        for (Map<String, Object> node : chain) {
            int depth = ((Number) node.get("depth")).intValue();
            String permStr = (String) node.get("permission");
            if (permStr != null) {
                SharePermission p = SharePermission.valueOf(permStr);
                if (depth == 0) {
                    directShareId = (UUID) node.get("share_id");
                    directPerm = p;
                } else {
                    inheritedPerm = SharePermission.strongest(inheritedPerm, p);
                }
                if (depth > highestSharedDepth) {
                    highestSharedDepth = depth;
                    highestSharedFolderId = (UUID) node.get("folder_id");
                }
            }
        }

        SharePermission effective = SharePermission.strongest(directPerm, inheritedPerm);
        if (effective == null) {
            return Optional.empty();
        }
        AccessSource source = (directPerm != null && inheritedPerm != null)
                ? AccessSource.DIRECT_AND_INHERITED
                : (directPerm != null ? AccessSource.DIRECT : AccessSource.INHERITED);

        // Redact ALL private ancestors above the caller's highest authorized shared folder root!
        List<BreadcrumbDto> safeCrumbs = buildRootToLeafBreadcrumbs(chain, highestSharedDepth);

        return Optional.of(new EffectiveAccess(
                ResourceType.FOLDER, folderId, ownerId, ownerEmail,
                source, effective, directShareId, directPerm, inheritedPerm,
                highestSharedFolderId, safeCrumbs));
    }

    /**
     * Resolves effective access and safe active metadata for a file.
     * Enforces active file, active ancestor chain, scan status gate, and owner/recipient eligibility.
     */
    public Optional<SharedFileAccessRef> resolveFileAccess(UUID actorUserId, UUID fileId) {
        if (actorUserId == null || fileId == null || !isUserEligible(actorUserId)) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT f.file_id, f.owner_user_id, f.folder_id, f.display_name, f.file_state,
                       f.lock_version, f.updated_at,
                       fv.object_key, fv.content_type, fv.size_bytes, fv.sha256_hex, fv.scan_status,
                       u.email AS owner_email,
                       u.account_status AS owner_account_status,
                       u.approval_status AS owner_approval_status,
                       u.email_verified AS owner_email_verified,
                       rs.share_id AS direct_share_id,
                       rs.permission AS direct_permission
                FROM files f
                JOIN file_versions fv
                  ON fv.file_id = f.file_id
                 AND fv.owner_user_id = f.owner_user_id
                 AND fv.version_state = 'ACTIVE'
                JOIN users u ON u.user_id = f.owner_user_id
                LEFT JOIN resource_shares rs
                  ON rs.resource_type = 'FILE'
                 AND rs.file_id = f.file_id
                 AND rs.owner_user_id = f.owner_user_id
                 AND rs.recipient_user_id = ?
                 AND rs.revoked_at IS NULL
                WHERE f.file_id = ?
                  AND f.file_state = 'ACTIVE'
                """, actorUserId, fileId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        UUID ownerId = (UUID) row.get("owner_user_id");
        String ownerEmail = (String) row.get("owner_email");
        UUID parentFolderId = (UUID) row.get("folder_id");
        String scanStatus = (String) row.get("scan_status");

        if (!isOwnerEligibleRow(row) || !isScanAllowed(scanStatus)) {
            return Optional.empty();
        }

        UUID directShareId = (UUID) row.get("direct_share_id");
        String directPermStr = (String) row.get("direct_permission");
        SharePermission directPerm = directPermStr != null ? SharePermission.valueOf(directPermStr) : null;

        SharePermission inheritedPerm = null;
        UUID authorizedRootFolderId = null;
        List<BreadcrumbDto> safeBreadcrumbs = Collections.emptyList();

        if (parentFolderId != null) {
            int maxDepth = folderHierarchyService.getMaxDepth();
            List<Map<String, Object>> chain = jdbcTemplate.queryForList("""
                    WITH RECURSIVE anc AS (
                        SELECT f.folder_id, f.parent_folder_id, f.display_name, f.folder_state,
                               0 AS depth, ARRAY[f.folder_id] AS visited
                        FROM folders f
                        WHERE f.folder_id = ? AND f.owner_user_id = ?
                        UNION ALL
                        SELECT p.folder_id, p.parent_folder_id, p.display_name, p.folder_state,
                               a.depth + 1, a.visited || p.folder_id
                        FROM folders p
                        JOIN anc a ON p.folder_id = a.parent_folder_id
                        WHERE p.owner_user_id = ?
                          AND a.depth < ?
                          AND NOT (p.folder_id = ANY(a.visited))
                    )
                    SELECT a.folder_id, a.parent_folder_id, a.display_name, a.folder_state, a.depth,
                           rs.permission
                    FROM anc a
                    LEFT JOIN resource_shares rs
                      ON rs.resource_type = 'FOLDER'
                     AND rs.folder_id = a.folder_id
                     AND rs.owner_user_id = ?
                     AND rs.recipient_user_id = ?
                     AND rs.revoked_at IS NULL
                    ORDER BY a.depth ASC
                    """, parentFolderId, ownerId, ownerId, maxDepth, ownerId, actorUserId);
            if (chain.isEmpty()) {
                return Optional.empty();
            }
            for (Map<String, Object> node : chain) {
                if (!"ACTIVE".equals(node.get("folder_state"))) {
                    return Optional.empty();
                }
            }
            if (chain.get(chain.size() - 1).get("parent_folder_id") != null) {
                return Optional.empty();
            }

            if (actorUserId.equals(ownerId)) {
                safeBreadcrumbs = buildRootToLeafBreadcrumbs(chain, chain.size() - 1);
            } else {
                int highestSharedDepth = -1;
                for (Map<String, Object> node : chain) {
                    String permStr = (String) node.get("permission");
                    if (permStr != null) {
                        SharePermission p = SharePermission.valueOf(permStr);
                        inheritedPerm = SharePermission.strongest(inheritedPerm, p);
                        int depth = ((Number) node.get("depth")).intValue();
                        if (depth > highestSharedDepth) {
                            highestSharedDepth = depth;
                            authorizedRootFolderId = (UUID) node.get("folder_id");
                        }
                    }
                }
                if (highestSharedDepth >= 0) {
                    // Only reveal folder path starting from the shared root folder boundary!
                    safeBreadcrumbs = buildRootToLeafBreadcrumbs(chain, highestSharedDepth);
                }
            }
        }

        EffectiveAccess access;
        if (actorUserId.equals(ownerId)) {
            access = new EffectiveAccess(
                    ResourceType.FILE, fileId, ownerId, ownerEmail,
                    AccessSource.OWNER, SharePermission.DOWNLOADER,
                    null, null, null, null, safeBreadcrumbs);
        } else {
            SharePermission effective = SharePermission.strongest(directPerm, inheritedPerm);
            if (effective == null) {
                return Optional.empty();
            }
            AccessSource source = (directPerm != null && inheritedPerm != null)
                    ? AccessSource.DIRECT_AND_INHERITED
                    : (directPerm != null ? AccessSource.DIRECT : AccessSource.INHERITED);
            access = new EffectiveAccess(
                    ResourceType.FILE, fileId, ownerId, ownerEmail,
                    source, effective, directShareId, directPerm, inheritedPerm,
                    authorizedRootFolderId, safeBreadcrumbs);
        }

        java.sql.Timestamp updatedTs = (java.sql.Timestamp) row.get("updated_at");
        return Optional.of(new SharedFileAccessRef(
                fileId,
                ownerId,
                ownerEmail,
                (String) row.get("display_name"),
                (String) row.get("object_key"),
                (String) row.get("content_type"),
                ((Number) row.get("size_bytes")).longValue(),
                (String) row.get("sha256_hex"),
                ((Number) row.get("lock_version")).longValue(),
                updatedTs != null ? updatedTs.toInstant() : Instant.now(),
                parentFolderId,
                access));
    }

    /**
     * Checks whether a recipient still holds inherited access from any active ancestor folder
     * strictly above {@code folderId} (or starting at {@code parentFolderId} for a file).
     */
    public InheritedFolderGrant findInheritedFolderGrant(UUID ownerUserId,
                                                         UUID recipientUserId,
                                                         ResourceType resourceType,
                                                         UUID resourceId) {
        UUID startFolderId;
        if (resourceType == ResourceType.FILE) {
            List<UUID> parents = jdbcTemplate.query(
                    "SELECT folder_id FROM files WHERE file_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), resourceId, ownerUserId);
            startFolderId = parents.isEmpty() ? null : parents.get(0);
        } else {
            List<UUID> parents = jdbcTemplate.query(
                    "SELECT parent_folder_id FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), resourceId, ownerUserId);
            startFolderId = parents.isEmpty() ? null : parents.get(0);
        }
        if (startFolderId == null) {
            return new InheritedFolderGrant(false, null, null);
        }

        int maxDepth = folderHierarchyService.getMaxDepth();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                WITH RECURSIVE anc AS (
                    SELECT f.folder_id, f.parent_folder_id, f.folder_state,
                           0 AS depth, ARRAY[f.folder_id] AS visited
                    FROM folders f
                    WHERE f.folder_id = ? AND f.owner_user_id = ?
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, p.folder_state,
                           a.depth + 1, a.visited || p.folder_id
                    FROM folders p
                    JOIN anc a ON p.folder_id = a.parent_folder_id
                    WHERE p.owner_user_id = ?
                      AND a.depth < ?
                      AND NOT (p.folder_id = ANY(a.visited))
                )
                SELECT a.folder_id, a.parent_folder_id, a.folder_state, a.depth, rs.permission
                FROM anc a
                LEFT JOIN resource_shares rs
                  ON rs.resource_type = 'FOLDER'
                 AND rs.folder_id = a.folder_id
                 AND rs.owner_user_id = ?
                 AND rs.recipient_user_id = ?
                 AND rs.revoked_at IS NULL
                ORDER BY a.depth ASC
                """, startFolderId, ownerUserId, ownerUserId, maxDepth, ownerUserId, recipientUserId);

        if (rows.isEmpty()) {
            return new InheritedFolderGrant(false, null, null);
        }
        for (Map<String, Object> r : rows) {
            if (!"ACTIVE".equals(r.get("folder_state"))) {
                return new InheritedFolderGrant(false, null, null);
            }
        }
        if (rows.get(rows.size() - 1).get("parent_folder_id") != null) {
            return new InheritedFolderGrant(false, null, null);
        }

        SharePermission strongest = null;
        UUID nearestGrantFolderId = null;
        for (Map<String, Object> r : rows) {
            String permStr = (String) r.get("permission");
            if (permStr != null) {
                SharePermission p = SharePermission.valueOf(permStr);
                strongest = SharePermission.strongest(strongest, p);
                if (nearestGrantFolderId == null) {
                    nearestGrantFolderId = (UUID) r.get("folder_id");
                }
            }
        }
        return new InheritedFolderGrant(strongest != null, strongest, nearestGrantFolderId);
    }

    public SharedFileAccessRef requireFileAccess(UUID actorUserId, UUID fileId, ResourceAction action) {
        SharedFileAccessRef ref = resolveFileAccess(actorUserId, fileId)
                .orElseThrow(ResourceAccessService::resourceNotFound);
        if (!ref.access().canPerform(action)) {
            throw accessForbidden(action);
        }
        return ref;
    }

    public EffectiveAccess requireFolderAccess(UUID actorUserId, UUID folderId, ResourceAction action) {
        EffectiveAccess access = resolveFolderAccess(actorUserId, folderId)
                .orElseThrow(ResourceAccessService::resourceNotFound);
        if (!access.canPerform(action)) {
            throw accessForbidden(action);
        }
        return access;
    }

    /**
     * Prevents Editors from renaming the shared root folder itself (only its OWNER or an Editor
     * with strictly inherited EDITOR permission on a subfolder may rename).
     */
    public EffectiveAccess requireFolderRenameAccess(UUID actorUserId, UUID folderId) {
        EffectiveAccess access = requireFolderAccess(actorUserId, folderId, ResourceAction.RENAME);
        if (access.source() != AccessSource.OWNER
                && (access.inheritedPermission() != SharePermission.EDITOR
                    || folderId.equals(access.authorizedRootFolderId()))) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "cannot-rename-shared-root",
                    "Cannot Rename Shared Root",
                    "Only the owner can rename the top-level shared folder.",
                    "CANNOT_RENAME_SHARED_ROOT");
        }
        return access;
    }

    /**
     * Live authorization check used inside upload/scan finalization transactions before publishing
     * a collaborative file or version. Acquires {@code FOR SHARE} row locks on users, the target
     * file/folder chain, and matching {@code resource_shares} rows so concurrent revocation,
     * downgrade, suspension, deletion, or folder move is strictly serialized by PostgreSQL.
     *
     * Never throws on missing/revoked/purged access — returns false so workers cleanly abort,
     * schedule cleanup, and hold quota until physical removal completes.
     */
    public boolean canCollaborativeActorFinalize(UUID actorUserId,
                                                 UUID ownerUserId,
                                                 ResourceType resourceType,
                                                 UUID destinationFolderId,
                                                 UUID targetFileId,
                                                 boolean isReplacement) {
        if (actorUserId == null || ownerUserId == null) {
            // Fail closed: purged/missing contributor NEVER falls back to owner authorization.
            return false;
        }
        // Serialize against concurrent user suspension or deletion (FOR SHARE).
        List<Map<String, Object>> userRows = jdbcTemplate.queryForList("""
                SELECT user_id, account_status, approval_status, email_verified
                FROM users
                WHERE user_id IN (?, ?)
                ORDER BY user_id ASC
                FOR SHARE
                """, ownerUserId, actorUserId);
        int eligibleCount = 0;
        for (Map<String, Object> u : userRows) {
            if ("ACTIVE".equals(u.get("account_status"))
                    && "APPROVED".equals(u.get("approval_status"))
                    && Boolean.TRUE.equals(u.get("email_verified"))) {
                eligibleCount++;
            }
        }
        int expectedUsers = actorUserId.equals(ownerUserId) ? 1 : 2;
        if (eligibleCount < expectedUsers) {
            return false;
        }
        if (actorUserId.equals(ownerUserId)) {
            return true;
        }

        int maxDepth = folderHierarchyService.getMaxDepth();
        if (isReplacement) {
            if (targetFileId == null) {
                return false;
            }
            // Lock file row FOR SHARE against concurrent delete/move.
            List<Map<String, Object>> fileRows = jdbcTemplate.queryForList("""
                    SELECT file_id, owner_user_id, folder_id, file_state
                    FROM files
                    WHERE file_id = ? AND owner_user_id = ?
                    FOR SHARE
                    """, targetFileId, ownerUserId);
            if (fileRows.isEmpty() || !"ACTIVE".equals(fileRows.get(0).get("file_state"))) {
                return false;
            }
            UUID parentFolderId = (UUID) fileRows.get(0).get("folder_id");

            // Check & lock direct EDITOR grant on the file FOR SHARE.
            List<UUID> directFileGrants = jdbcTemplate.query("""
                    SELECT share_id FROM resource_shares
                    WHERE resource_type = 'FILE'
                      AND file_id = ?
                      AND owner_user_id = ?
                      AND recipient_user_id = ?
                      AND permission = 'EDITOR'
                      AND revoked_at IS NULL
                    FOR SHARE
                    """, (rs, i) -> rs.getObject(1, UUID.class), targetFileId, ownerUserId, actorUserId);

            if (parentFolderId == null) {
                return !directFileGrants.isEmpty();
            }
            // Lock full ancestor chain FOR SHARE and verify unbroken ACTIVE chain to root.
            if (!lockAndVerifyActiveFolderChain(ownerUserId, parentFolderId, maxDepth)) {
                return false;
            }
            if (!directFileGrants.isEmpty()) {
                return true;
            }
            return lockAndCheckAncestorEditorGrant(ownerUserId, actorUserId, parentFolderId, maxDepth);
        }

        if (destinationFolderId == null) {
            return false;
        }
        if (!lockAndVerifyActiveFolderChain(ownerUserId, destinationFolderId, maxDepth)) {
            return false;
        }
        return lockAndCheckAncestorEditorGrant(ownerUserId, actorUserId, destinationFolderId, maxDepth);
    }

    private boolean lockAndVerifyActiveFolderChain(UUID ownerUserId, UUID startFolderId, int maxDepth) {
        List<Map<String, Object>> chain = jdbcTemplate.queryForList("""
                WITH RECURSIVE anc AS (
                    SELECT f.folder_id, f.parent_folder_id, f.folder_state, 0 AS depth, ARRAY[f.folder_id] AS visited
                    FROM folders f
                    WHERE f.folder_id = ? AND f.owner_user_id = ?
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, p.folder_state, a.depth + 1, a.visited || p.folder_id
                    FROM folders p
                    JOIN anc a ON p.folder_id = a.parent_folder_id
                    WHERE p.owner_user_id = ?
                      AND a.depth < ?
                      AND NOT (p.folder_id = ANY(a.visited))
                )
                SELECT folder_id, parent_folder_id, folder_state, depth FROM anc ORDER BY depth ASC
                """, startFolderId, ownerUserId, ownerUserId, maxDepth);
        if (chain.isEmpty()) {
            return false;
        }
        // Acquire FOR SHARE locks deterministically ordered by folder_id to prevent deadlocks.
        List<UUID> folderIds = chain.stream()
                .map(r -> (UUID) r.get("folder_id"))
                .sorted()
                .toList();
        for (UUID fid : folderIds) {
            List<String> states = jdbcTemplate.query(
                    "SELECT folder_state FROM folders WHERE folder_id = ? AND owner_user_id = ? FOR SHARE",
                    (rs, i) -> rs.getString(1), fid, ownerUserId);
            if (states.isEmpty() || !"ACTIVE".equals(states.get(0))) {
                return false;
            }
        }
        // Re-check top node reaches NULL root and no node moved mid-lock.
        Map<String, Object> top = chain.get(chain.size() - 1);
        if (top.get("parent_folder_id") != null) {
            return false;
        }
        // Verify parent pointers haven't shifted after acquiring FOR SHARE.
        for (Map<String, Object> node : chain) {
            UUID fid = (UUID) node.get("folder_id");
            UUID expectedParent = (UUID) node.get("parent_folder_id");
            List<UUID> actualParents = jdbcTemplate.query(
                    "SELECT parent_folder_id FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), fid, ownerUserId);
            if (actualParents.isEmpty() || !Objects.equals(expectedParent, actualParents.get(0))) {
                return false;
            }
        }
        return true;
    }

    private boolean lockAndCheckAncestorEditorGrant(UUID ownerUserId, UUID actorUserId, UUID startFolderId, int maxDepth) {
        List<UUID> grantIds = jdbcTemplate.query("""
                WITH RECURSIVE anc AS (
                    SELECT f.folder_id, f.parent_folder_id, f.folder_state, 0 AS depth, ARRAY[f.folder_id] AS visited
                    FROM folders f
                    WHERE f.folder_id = ? AND f.owner_user_id = ?
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, p.folder_state, a.depth + 1, a.visited || p.folder_id
                    FROM folders p
                    JOIN anc a ON p.folder_id = a.parent_folder_id
                    WHERE p.owner_user_id = ?
                      AND a.depth < ?
                      AND NOT (p.folder_id = ANY(a.visited))
                )
                SELECT rs.share_id
                FROM anc a
                JOIN resource_shares rs
                  ON rs.resource_type = 'FOLDER'
                 AND rs.folder_id = a.folder_id
                 AND rs.owner_user_id = ?
                 AND rs.recipient_user_id = ?
                 AND rs.permission = 'EDITOR'
                 AND rs.revoked_at IS NULL
                ORDER BY rs.share_id ASC
                """, (rs, i) -> rs.getObject(1, UUID.class),
                startFolderId, ownerUserId, ownerUserId, maxDepth, ownerUserId, actorUserId);
        if (grantIds.isEmpty()) {
            return false;
        }
        for (UUID sid : grantIds) {
            List<String> perms = jdbcTemplate.query("""
                    SELECT permission FROM resource_shares
                    WHERE share_id = ? AND owner_user_id = ? AND recipient_user_id = ? AND revoked_at IS NULL
                    FOR SHARE
                    """, (rs, i) -> rs.getString(1), sid, ownerUserId, actorUserId);
            if (!perms.isEmpty() && "EDITOR".equals(perms.get(0))) {
                return true;
            }
        }
        return false;
    }

    public static ApiException sharedStorageFull() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "shared-storage-full",
                "Shared Workspace Full",
                "The shared workspace does not have enough available storage.",
                "SHARED_STORAGE_FULL");
    }

    public static ApiException sharedAccessRevoked() {
        return new ApiException(
                HttpStatus.FORBIDDEN,
                "shared-access-revoked",
                "Access Revoked",
                "Your editor access is no longer valid for this shared resource.",
                "SHARED_ACCESS_REVOKED");
    }

    private static boolean isOwnerEligibleRow(Map<String, Object> row) {
        return "ACTIVE".equals(row.get("owner_account_status"))
                && "APPROVED".equals(row.get("owner_approval_status"))
                && Boolean.TRUE.equals(row.get("owner_email_verified"));
    }

    private static List<BreadcrumbDto> buildRootToLeafBreadcrumbs(List<Map<String, Object>> chain, int topIndexInclusive) {
        if (topIndexInclusive < 0 || chain.isEmpty()) {
            return Collections.emptyList();
        }
        int capped = Math.min(topIndexInclusive, chain.size() - 1);
        List<BreadcrumbDto> result = new ArrayList<>(capped + 1);
        int depth = 1;
        for (int i = capped; i >= 0; i--) {
            Map<String, Object> node = chain.get(i);
            result.add(new BreadcrumbDto(
                    (UUID) node.get("folder_id"),
                    (String) node.get("display_name"),
                    depth++));
        }
        return result;
    }

    public static ApiException resourceNotFound() {
        return new ApiException(
                HttpStatus.NOT_FOUND,
                "shared-resource-not-found",
                "Resource Unavailable",
                "This shared item does not exist or you no longer have access.",
                "SHARED_RESOURCE_NOT_FOUND");
    }

    public static ApiException accessForbidden(ResourceAction action) {
        String detail = switch (action) {
            case DOWNLOAD -> "Your access level is view-only. Downloading is not permitted.";
            case UPLOAD_FILE, CREATE_SUBFOLDER, UPLOAD_NEW_VERSION, RENAME ->
                    "Editor permission is required to modify this shared resource.";
            default -> "You do not have permission to perform this action on this shared item.";
        };
        String code = switch (action) {
            case DOWNLOAD -> "SHARED_DOWNLOAD_FORBIDDEN";
            case UPLOAD_FILE, CREATE_SUBFOLDER, UPLOAD_NEW_VERSION, RENAME -> "SHARED_EDITOR_REQUIRED";
            default -> "SHARED_ACTION_FORBIDDEN";
        };
        return new ApiException(HttpStatus.FORBIDDEN, "shared-action-forbidden", "Permission Denied", detail, code);
    }
}
