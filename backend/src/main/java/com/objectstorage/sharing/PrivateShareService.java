package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.file.FolderHierarchyService.BreadcrumbDto;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ResourceAccessService.EffectiveAccess;
import com.objectstorage.sharing.ResourceAccessService.InheritedFolderGrant;
import com.objectstorage.sharing.ResourceAccessService.ResourceAction;
import com.objectstorage.sharing.ResourceAccessService.ResourceType;
import com.objectstorage.sharing.ResourceAccessService.SharePermission;
import com.objectstorage.sharing.ResourceAccessService.SharedFileAccessRef;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Application service for Phase 20.1 private user-to-user sharing and Shared with Me browsing.
 *
 * Anti-enumeration invariant:
 * - Batch invite uses exact normalized email matching only (zero user directory/autocomplete).
 * - Non-existent, suspended, rejected, unverified, pending-deletion, and already-shared accounts
 *   return safe generic statuses so callers cannot probe account existence or status.
 */
@Service
public class PrivateShareService {

    public static final int MAX_RECIPIENTS_PER_REQUEST = 20;
    public static final int MAX_MESSAGE_LENGTH = 280;
    public static final int MAX_PAGE_SIZE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final ResourceAccessService accessService;
    private final FolderHierarchyService folderHierarchyService;
    private final Clock clock;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    public PrivateShareService(JdbcTemplate jdbcTemplate,
                               ResourceAccessService accessService,
                               FolderHierarchyService folderHierarchyService,
                               Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.accessService = Objects.requireNonNull(accessService);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.clock = Objects.requireNonNull(clock);
    }

    public record RecipientOutcomeDto(
            String email,
            String status, // PROCESSED | SELF_NOT_ALLOWED | INVALID_EMAIL
            String message
    ) {
    }

    public record BatchShareResultDto(
            String resourceType,
            UUID resourceId,
            String permission,
            int acceptedCount,
            List<RecipientOutcomeDto> results
    ) {
    }

    public record CollaboratorDto(
            UUID shareId,
            UUID recipientUserId,
            String email,
            String permission,
            String message,
            String source, // DIRECT | INHERITED | DIRECT_AND_INHERITED
            String inheritedPermission,
            long revision,
            Instant sharedAt,
            Instant updatedAt
    ) {
    }

    public record ResourceCollaboratorsDto(
            String resourceType,
            UUID resourceId,
            String displayName,
            String ownerEmail,
            List<CollaboratorDto> collaborators,
            boolean hasInheritedFolderShares
    ) {
    }

    public record RevokeShareResultDto(
            UUID shareId,
            boolean revoked,
            boolean stillHasInheritedAccess,
            String inheritedPermission
    ) {
    }

    public record SharedWithMeItemDto(
            UUID shareId,
            String itemType, // FILE | FOLDER
            UUID resourceId,
            String displayName,
            String contentType,
            Long sizeBytes,
            String permission, // VIEWER | DOWNLOADER
            String ownerEmail,
            String message,
            Instant sharedAt,
            Instant updatedAt
    ) {
    }

    public record SharedWithMePageDto(
            List<SharedWithMeItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record SharedFolderEntryDto(
            String entryType, // FILE | FOLDER
            UUID id,
            String displayName,
            String contentType,
            Long sizeBytes,
            String permission, // effective permission
            boolean hasDirectGrant,
            UUID directShareId,
            Instant updatedAt,
            String contributorEmail,
            long lockVersion,
            boolean isAuthorizedRoot
    ) {
    }

    public record SharedFolderContentsDto(
            UUID folderId,
            String displayName,
            String ownerEmail,
            String effectivePermission,
            String accessSource,
            UUID directShareId,
            boolean hasInheritedAccess,
            String inheritedPermission,
            List<BreadcrumbDto> breadcrumbs,
            List<SharedFolderEntryDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages,
            boolean canRenameCurrentFolder
    ) {
    }

    public record SharedFileDetailDto(
            UUID fileId,
            String displayName,
            String contentType,
            long sizeBytes,
            String sha256,
            String ownerEmail,
            String effectivePermission,
            String accessSource,
            UUID directShareId,
            boolean hasInheritedAccess,
            String inheritedPermission,
            UUID parentFolderId,
            List<BreadcrumbDto> breadcrumbs,
            Instant updatedAt,
            long lockVersion,
            String contributorEmail
    ) {
    }

    /**
     * Grants private access on an owned active file or folder to 1..20 exact normalized emails.
     * Prevents enumeration by returning the identical safe outcome ("PROCESSED") for both eligible
     * grants and ineligible/unknown/duplicate addresses.
     */
    @Transactional
    public BatchShareResultDto grantAccess(UUID ownerUserId,
                                           ResourceType resourceType,
                                           UUID resourceId,
                                           List<String> rawEmails,
                                           String rawPermission,
                                           String rawMessage) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(resourceType, "resourceType must not be null");
        Objects.requireNonNull(resourceId, "resourceId must not be null");

        if (!accessService.isUserEligible(ownerUserId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "account-not-eligible",
                    "Account Not Eligible", "Your account must be active and verified to share items.",
                    "ACCOUNT_NOT_ELIGIBLE");
        }
        if (rawEmails == null || rawEmails.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "recipients-required",
                    "Recipients Required", "Provide at least one recipient email address.", "RECIPIENTS_REQUIRED");
        }
        if (rawEmails.size() > MAX_RECIPIENTS_PER_REQUEST) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "too-many-recipients",
                    "Too Many Recipients",
                    "You can share with at most " + MAX_RECIPIENTS_PER_REQUEST + " recipients per request.",
                    "TOO_MANY_RECIPIENTS");
        }

        SharePermission permission = SharePermission.parse(rawPermission);
        String sanitizedMessage = sanitizeMessage(rawMessage);

        // Verify ownership, active state, unbroken active ancestors, and scan status (for files).
        String ownerEmail = assertOwnerCanShare(ownerUserId, resourceType, resourceId);

        Set<String> seen = new LinkedHashSet<>();
        List<RecipientOutcomeDto> outcomes = new ArrayList<>(rawEmails.size());
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        int createdCount = 0;

        for (String raw : rawEmails) {
            String normalized;
            try {
                normalized = normalizeEmail(raw);
            } catch (IllegalArgumentException ex) {
                outcomes.add(new RecipientOutcomeDto(
                        raw == null ? "" : raw.trim(),
                        "INVALID_EMAIL",
                        "Enter a valid email address."));
                continue;
            }
            if (!seen.add(normalized)) {
                continue;
            }
            if (normalized.equals(ownerEmail)) {
                outcomes.add(new RecipientOutcomeDto(
                        normalized,
                        "SELF_NOT_ALLOWED",
                        "You already own this item."));
                continue;
            }

            // Look up eligible recipient strictly by exact normalized email; never disclose failure reason.
            List<UUID> recipientRows = jdbcTemplate.query("""
                    SELECT user_id FROM users
                    WHERE email = ?
                      AND account_status = 'ACTIVE'
                      AND approval_status = 'APPROVED'
                      AND email_verified = TRUE
                    """, (rs, i) -> rs.getObject(1, UUID.class), normalized);

            if (!recipientRows.isEmpty()) {
                UUID recipientId = recipientRows.get(0);
                boolean created = upsertOrKeepGrant(
                        ownerUserId, recipientId, resourceType, resourceId, permission, sanitizedMessage, ts);
                if (created) {
                    createdCount++;
                    recordAudit("PRIVATE_SHARE_CREATED", "INFO", ownerUserId,
                            "Granted " + permission.name() + " access on a " + resourceType.name().toLowerCase(Locale.ROOT) + ".");
                }
            }

            outcomes.add(new RecipientOutcomeDto(
                    normalized,
                    "PROCESSED",
                    "If this email belongs to an eligible OBSTRIX account, access has been granted or updated."));
        }

        return new BatchShareResultDto(
                resourceType.name(), resourceId, permission.name(), createdCount, outcomes);
    }

    @Transactional(readOnly = true)
    public ResourceCollaboratorsDto listCollaborators(UUID ownerUserId,
                                                      ResourceType resourceType,
                                                      UUID resourceId) {
        String displayName;
        String ownerEmail;
        if (resourceType == ResourceType.FILE) {
            SharedFileAccessRef ref = accessService.resolveFileAccess(ownerUserId, resourceId)
                    .orElseThrow(ResourceAccessService::resourceNotFound);
            if (!ref.access().canPerform(ResourceAction.MANAGE_ACCESS)) {
                throw ResourceAccessService.accessForbidden(ResourceAction.MANAGE_ACCESS);
            }
            displayName = ref.displayName();
            ownerEmail = ref.ownerEmail();
        } else {
            EffectiveAccess acc = accessService.resolveFolderAccess(ownerUserId, resourceId)
                    .orElseThrow(ResourceAccessService::resourceNotFound);
            if (!acc.canPerform(ResourceAction.MANAGE_ACCESS)) {
                throw ResourceAccessService.accessForbidden(ResourceAction.MANAGE_ACCESS);
            }
            List<String> names = jdbcTemplate.query(
                    "SELECT display_name FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getString(1), resourceId, ownerUserId);
            displayName = names.isEmpty() ? "" : names.get(0);
            ownerEmail = acc.ownerEmail();
        }

        String idCol = resourceType == ResourceType.FILE ? "rs.file_id" : "rs.folder_id";
        List<Map<String, Object>> directRows = jdbcTemplate.queryForList("""
                SELECT rs.share_id, rs.recipient_user_id, u.email, rs.permission, rs.message,
                       rs.revision, rs.created_at, rs.updated_at
                FROM resource_shares rs
                JOIN users u ON u.user_id = rs.recipient_user_id
                WHERE rs.owner_user_id = ?
                  AND rs.resource_type = ?
                  AND %s = ?
                  AND rs.revoked_at IS NULL
                ORDER BY rs.created_at ASC, rs.share_id ASC
                """.formatted(idCol), ownerUserId, resourceType.name(), resourceId);

        // Compute inherited folder grants from strict ancestors in a single recursive CTE query.
        Map<UUID, SharePermission> inheritedByRecipient = loadInheritedRecipientPermissions(ownerUserId, resourceType, resourceId);

        List<CollaboratorDto> collaborators = new ArrayList<>(directRows.size());
        for (Map<String, Object> r : directRows) {
            UUID recipientId = (UUID) r.get("recipient_user_id");
            SharePermission directPerm = SharePermission.valueOf((String) r.get("permission"));
            SharePermission inhPerm = inheritedByRecipient.get(recipientId);
            String source = inhPerm != null ? "DIRECT_AND_INHERITED" : "DIRECT";
            Timestamp createdTs = (Timestamp) r.get("created_at");
            Timestamp updatedTs = (Timestamp) r.get("updated_at");
            collaborators.add(new CollaboratorDto(
                    (UUID) r.get("share_id"),
                    recipientId,
                    (String) r.get("email"),
                    directPerm.name(),
                    (String) r.get("message"),
                    source,
                    inhPerm != null ? inhPerm.name() : null,
                    ((Number) r.get("revision")).longValue(),
                    createdTs.toInstant(),
                    updatedTs.toInstant()));
        }

        return new ResourceCollaboratorsDto(
                resourceType.name(),
                resourceId,
                displayName,
                ownerEmail,
                collaborators,
                !inheritedByRecipient.isEmpty());
    }

    @Transactional
    public CollaboratorDto updatePermission(UUID ownerUserId, UUID shareId, String rawPermission) {
        SharePermission newPermission = SharePermission.parse(rawPermission);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT rs.share_id, rs.resource_type, rs.file_id, rs.folder_id,
                       rs.recipient_user_id, rs.permission, rs.message, rs.revision,
                       rs.created_at, u.email
                FROM resource_shares rs
                JOIN users u ON u.user_id = rs.recipient_user_id
                WHERE rs.share_id = ?
                  AND rs.owner_user_id = ?
                  AND rs.revoked_at IS NULL
                FOR UPDATE OF rs
                """, shareId, ownerUserId);
        if (rows.isEmpty()) {
            throw ResourceAccessService.resourceNotFound();
        }
        Map<String, Object> row = rows.get(0);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        long nextRevision = ((Number) row.get("revision")).longValue() + 1L;

        jdbcTemplate.update("""
                UPDATE resource_shares
                SET permission = ?, revision = ?, updated_at = GREATEST(updated_at, ?)
                WHERE share_id = ? AND owner_user_id = ? AND revoked_at IS NULL
                """, newPermission.name(), nextRevision, ts, shareId, ownerUserId);

        ResourceType type = ResourceType.valueOf((String) row.get("resource_type"));
        UUID resId = type == ResourceType.FILE ? (UUID) row.get("file_id") : (UUID) row.get("folder_id");
        UUID recipientId = (UUID) row.get("recipient_user_id");
        InheritedFolderGrant inh = accessService.findInheritedFolderGrant(ownerUserId, recipientId, type, resId);

        recordAudit("PRIVATE_SHARE_UPDATED", "INFO", ownerUserId,
                "Updated private share permission to " + newPermission.name() + ".");

        Timestamp createdTs = (Timestamp) row.get("created_at");
        return new CollaboratorDto(
                shareId,
                recipientId,
                (String) row.get("email"),
                newPermission.name(),
                (String) row.get("message"),
                inh.hasInheritedAccess() ? "DIRECT_AND_INHERITED" : "DIRECT",
                inh.strongestInheritedPermission() != null ? inh.strongestInheritedPermission().name() : null,
                nextRevision,
                createdTs.toInstant(),
                now);
    }

    @Transactional
    public RevokeShareResultDto revokeByOwner(UUID ownerUserId, UUID shareId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT resource_type, file_id, folder_id, recipient_user_id
                FROM resource_shares
                WHERE share_id = ? AND owner_user_id = ? AND revoked_at IS NULL
                FOR UPDATE
                """, shareId, ownerUserId);
        if (rows.isEmpty()) {
            throw ResourceAccessService.resourceNotFound();
        }
        Map<String, Object> row = rows.get(0);
        Timestamp ts = Timestamp.from(nowMicros());
        int updated = jdbcTemplate.update("""
                UPDATE resource_shares
                SET revoked_at = GREATEST(created_at, ?),
                    revision = revision + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE share_id = ? AND owner_user_id = ? AND revoked_at IS NULL
                """, ts, ts, shareId, ownerUserId);
        if (updated == 0) {
            throw ResourceAccessService.resourceNotFound();
        }

        ResourceType type = ResourceType.valueOf((String) row.get("resource_type"));
        UUID resId = type == ResourceType.FILE ? (UUID) row.get("file_id") : (UUID) row.get("folder_id");
        UUID recipientId = (UUID) row.get("recipient_user_id");
        InheritedFolderGrant inh = accessService.findInheritedFolderGrant(ownerUserId, recipientId, type, resId);

        recordAudit("PRIVATE_SHARE_REVOKED", "INFO", ownerUserId,
                "Revoked direct private share access.");
        return new RevokeShareResultDto(
                shareId,
                true,
                inh.hasInheritedAccess(),
                inh.strongestInheritedPermission() != null ? inh.strongestInheritedPermission().name() : null);
    }

    @Transactional
    public RevokeShareResultDto leaveByRecipient(UUID recipientUserId, UUID shareId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT owner_user_id, resource_type, file_id, folder_id
                FROM resource_shares
                WHERE share_id = ? AND recipient_user_id = ? AND revoked_at IS NULL
                FOR UPDATE
                """, shareId, recipientUserId);
        if (rows.isEmpty()) {
            throw ResourceAccessService.resourceNotFound();
        }
        Map<String, Object> row = rows.get(0);
        Timestamp ts = Timestamp.from(nowMicros());
        int updated = jdbcTemplate.update("""
                UPDATE resource_shares
                SET revoked_at = GREATEST(created_at, ?),
                    revision = revision + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE share_id = ? AND recipient_user_id = ? AND revoked_at IS NULL
                """, ts, ts, shareId, recipientUserId);
        if (updated == 0) {
            throw ResourceAccessService.resourceNotFound();
        }

        UUID ownerId = (UUID) row.get("owner_user_id");
        ResourceType type = ResourceType.valueOf((String) row.get("resource_type"));
        UUID resId = type == ResourceType.FILE ? (UUID) row.get("file_id") : (UUID) row.get("folder_id");
        InheritedFolderGrant inh = accessService.findInheritedFolderGrant(ownerId, recipientUserId, type, resId);

        recordAudit("PRIVATE_SHARE_LEFT", "INFO", recipientUserId,
                "Recipient left a direct private share.");
        return new RevokeShareResultDto(
                shareId,
                true,
                inh.hasInheritedAccess(),
                inh.strongestInheritedPermission() != null ? inh.strongestInheritedPermission().name() : null);
    }

    /**
     * Lists root-level direct shares accessible to the recipient (never clutters root with
     * inherited descendants of already-shared folders).
     */
    @Transactional(readOnly = true)
    public SharedWithMePageDto listSharedWithMe(UUID recipientUserId,
                                                String query,
                                                String typeFilter,
                                                String sortSpec,
                                                int page,
                                                int size) {
        if (!accessService.isUserEligible(recipientUserId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "account-not-eligible",
                    "Account Not Eligible", "Your account must be active and verified.", "ACCOUNT_NOT_ELIGIBLE");
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        String trimmedQuery = (query == null || query.isBlank()) ? null : query.trim().toLowerCase(Locale.ROOT);
        String escapedQuery = trimmedQuery != null ? escapeLike(trimmedQuery) : null;
        String normalizedType = (typeFilter == null || typeFilter.isBlank())
                ? "ALL"
                : typeFilter.trim().toUpperCase(Locale.ROOT);
        int maxDepth = folderHierarchyService.getMaxDepth();

        StringBuilder filterSql = new StringBuilder();
        List<Object> baseParams = new ArrayList<>();
        baseParams.add(recipientUserId); // shared_folder_grants CTE
        baseParams.add(maxDepth);        // valid_folders max depth
        baseParams.add(recipientUserId); // direct items recipient_user_id

        if (escapedQuery != null) {
            filterSql.append(" AND LOWER(d.display_name) LIKE ? ESCAPE '\\' ");
        }
        switch (normalizedType) {
            case "FOLDERS" -> filterSql.append(" AND d.item_type = 'FOLDER' ");
            case "FILES" -> filterSql.append(" AND d.item_type = 'FILE' ");
            case "IMAGES" -> filterSql.append(" AND d.item_type = 'FILE' AND LOWER(d.content_type) LIKE 'image/%' ");
            case "PDF" -> filterSql.append(" AND d.item_type = 'FILE' AND LOWER(d.content_type) = 'application/pdf' ");
            case "VIDEOS" -> filterSql.append(" AND d.item_type = 'FILE' AND LOWER(d.content_type) LIKE 'video/%' ");
            case "DOCUMENTS" -> filterSql.append(
                    " AND d.item_type = 'FILE' AND (LOWER(d.content_type) LIKE '%wordprocessingml%' OR LOWER(d.content_type) = 'application/msword' OR LOWER(d.content_type) LIKE '%spreadsheetml%' OR LOWER(d.content_type) LIKE '%presentationml%' OR LOWER(d.content_type) IN ('text/plain', 'text/csv')) ");
            default -> {
            }
        }

        String scanPredicate = accessService.isScanAllowed("SKIPPED")
                ? "fv.scan_status IN ('CLEAN', 'SKIPPED')"
                : "fv.scan_status = 'CLEAN'";

        String orderBy = switch (sortSpec == null ? "shared_desc" : sortSpec.trim().toLowerCase(Locale.ROOT)) {
            case "name_asc" -> "LOWER(d.display_name) ASC, d.item_type DESC, d.resource_id ASC";
            case "name_desc" -> "LOWER(d.display_name) DESC, d.item_type DESC, d.resource_id ASC";
            case "updated_desc" -> "d.updated_at DESC, d.resource_id ASC";
            case "size_desc" -> "COALESCE(d.size_bytes, -1) DESC, LOWER(d.display_name) ASC";
            case "size_asc" -> "COALESCE(d.size_bytes, -1) ASC, LOWER(d.display_name) ASC";
            case "shared_asc" -> "d.shared_at ASC, d.share_id ASC";
            default -> "d.shared_at DESC, d.share_id ASC";
        };

        // Compute active folder ancestor chains strictly for folders involved in this recipient's shares.
        // Zero N+1; excludes deleted ancestors and hides descendants whose ancestor is already shared directly.
        String cte = """
                WITH RECURSIVE active_shared_chain AS (
                    SELECT f.folder_id, f.owner_user_id, f.parent_folder_id,
                           ARRAY[f.folder_id] AS visited, 0 AS depth
                    FROM folders f
                    WHERE f.folder_state = 'ACTIVE'
                      AND f.folder_id IN (
                          SELECT rs.folder_id FROM resource_shares rs
                          WHERE rs.recipient_user_id = ? AND rs.resource_type = 'FOLDER' AND rs.revoked_at IS NULL
                          UNION
                          SELECT fi.folder_id FROM resource_shares rs
                          JOIN files fi ON fi.file_id = rs.file_id
                          WHERE rs.recipient_user_id = ? AND rs.resource_type = 'FILE' AND rs.revoked_at IS NULL
                            AND fi.folder_id IS NOT NULL
                      )
                    UNION ALL
                    SELECT p.folder_id, p.owner_user_id, p.parent_folder_id,
                           a.visited || p.folder_id, a.depth + 1
                    FROM folders p
                    JOIN active_shared_chain a
                      ON p.folder_id = a.parent_folder_id AND p.owner_user_id = a.owner_user_id
                    WHERE p.folder_state = 'ACTIVE'
                      AND a.depth < ?
                      AND NOT (p.folder_id = ANY(a.visited))
                ),
                folder_root_validity AS (
                    SELECT a.visited[1] AS leaf_folder_id,
                           BOOL_OR(a.parent_folder_id IS NULL) AS reaches_root,
                           BOOL_OR(
                               a.depth > 0 AND EXISTS (
                                   SELECT 1 FROM resource_shares prs
                                   WHERE prs.resource_type = 'FOLDER'
                                     AND prs.folder_id = a.folder_id
                                     AND prs.owner_user_id = a.owner_user_id
                                     AND prs.recipient_user_id = ?
                                     AND prs.revoked_at IS NULL
                               )
                           ) AS has_shared_ancestor
                    FROM active_shared_chain a
                    GROUP BY a.visited[1]
                ),
                direct_items AS (
                    SELECT rs.share_id,
                           'FILE'::text AS item_type,
                           f.file_id AS resource_id,
                           f.display_name AS display_name,
                           fv.content_type AS content_type,
                           fv.size_bytes AS size_bytes,
                           rs.permission AS permission,
                           u.email AS owner_email,
                           rs.message AS message,
                           rs.created_at AS shared_at,
                           f.updated_at AS updated_at
                    FROM resource_shares rs
                    JOIN files f ON f.file_id = rs.file_id AND f.owner_user_id = rs.owner_user_id AND f.file_state = 'ACTIVE'
                    JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id AND fv.version_state = 'ACTIVE' AND %s
                    JOIN users u ON u.user_id = rs.owner_user_id
                        AND u.account_status = 'ACTIVE' AND u.approval_status = 'APPROVED' AND u.email_verified = TRUE
                    LEFT JOIN folder_root_validity frv ON frv.leaf_folder_id = f.folder_id
                    WHERE rs.recipient_user_id = ?
                      AND rs.resource_type = 'FILE'
                      AND rs.revoked_at IS NULL
                      AND (f.folder_id IS NULL OR (frv.reaches_root IS TRUE AND COALESCE(frv.has_shared_ancestor, FALSE) = FALSE))
                    UNION ALL
                    SELECT rs.share_id,
                           'FOLDER'::text AS item_type,
                           fo.folder_id AS resource_id,
                           fo.display_name AS display_name,
                           'inode/directory'::text AS content_type,
                           NULL::bigint AS size_bytes,
                           rs.permission AS permission,
                           u.email AS owner_email,
                           rs.message AS message,
                           rs.created_at AS shared_at,
                           fo.updated_at AS updated_at
                    FROM resource_shares rs
                    JOIN folders fo ON fo.folder_id = rs.folder_id AND fo.owner_user_id = rs.owner_user_id AND fo.folder_state = 'ACTIVE'
                    JOIN users u ON u.user_id = rs.owner_user_id
                        AND u.account_status = 'ACTIVE' AND u.approval_status = 'APPROVED' AND u.email_verified = TRUE
                    JOIN folder_root_validity frv ON frv.leaf_folder_id = fo.folder_id
                    WHERE rs.recipient_user_id = ?
                      AND rs.resource_type = 'FOLDER'
                      AND rs.revoked_at IS NULL
                      AND frv.reaches_root IS TRUE
                      AND COALESCE(frv.has_shared_ancestor, FALSE) = FALSE
                )
                """.formatted(scanPredicate);

        List<Object> params = new ArrayList<>();
        params.add(recipientUserId);
        params.add(recipientUserId);
        params.add(maxDepth);
        params.add(recipientUserId);
        params.add(recipientUserId);
        params.add(recipientUserId);
        if (escapedQuery != null) {
            params.add("%" + escapedQuery + "%");
        }

        String sql = cte + " SELECT d.*, COUNT(*) OVER() AS total_count FROM direct_items d WHERE 1 = 1 "
                + filterSql + " ORDER BY " + orderBy + " LIMIT ? OFFSET ?";
        params.add(safeSize);
        params.add((long) (safePage - 1) * safeSize);

        long[] totalHolder = {0L};
        List<SharedWithMeItemDto> items = jdbcTemplate.query(sql, (rs, i) -> {
            totalHolder[0] = rs.getLong("total_count");
            long rawSize = rs.getLong("size_bytes");
            Long sizeVal = rs.wasNull() ? null : rawSize;
            return new SharedWithMeItemDto(
                    rs.getObject("share_id", UUID.class),
                    rs.getString("item_type"),
                    rs.getObject("resource_id", UUID.class),
                    rs.getString("display_name"),
                    rs.getString("content_type"),
                    sizeVal,
                    rs.getString("permission"),
                    rs.getString("owner_email"),
                    rs.getString("message"),
                    rs.getTimestamp("shared_at").toInstant(),
                    rs.getTimestamp("updated_at").toInstant());
        }, params.toArray());

        long totalItems = totalHolder[0];
        int totalPages = totalItems == 0L ? 0 : (int) ((totalItems + safeSize - 1L) / safeSize);
        return new SharedWithMePageDto(items, safePage, safeSize, totalItems, totalPages);
    }

    /**
     * Lists contents of an authorized shared folder. Breadcrumbs strictly begin at the caller's
     * authorized shared folder root — private ancestor names are NEVER leaked.
     */
    @Transactional(readOnly = true)
    public SharedFolderContentsDto listSharedFolderContents(UUID actorUserId,
                                                            UUID folderId,
                                                            String query,
                                                            String sortSpec,
                                                            int page,
                                                            int size) {
        EffectiveAccess folderAccess = accessService.requireFolderAccess(actorUserId, folderId, ResourceAction.LIST_FOLDER);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        String trimmedQuery = (query == null || query.isBlank()) ? null : query.trim().toLowerCase(Locale.ROOT);
        String escapedQuery = trimmedQuery != null ? escapeLike(trimmedQuery) : null;

        String displayName = jdbcTemplate.queryForObject(
                "SELECT display_name FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                String.class, folderId, folderAccess.ownerUserId());

        String scanPredicate = accessService.isScanAllowed("SKIPPED")
                ? "fv.scan_status IN ('CLEAN', 'SKIPPED')"
                : "fv.scan_status = 'CLEAN'";

        String searchPred = escapedQuery != null ? " AND LOWER(e.display_name) LIKE ? ESCAPE '\\' " : "";
        String orderBy = switch (sortSpec == null ? "name_asc" : sortSpec.trim().toLowerCase(Locale.ROOT)) {
            case "name_desc" -> "e.type_rank ASC, LOWER(e.display_name) DESC, e.id ASC";
            case "updated_desc" -> "e.type_rank ASC, e.updated_at DESC, e.id ASC";
            case "size_desc" -> "e.type_rank ASC, COALESCE(e.size_bytes, -1) DESC, LOWER(e.display_name) ASC";
            case "size_asc" -> "e.type_rank ASC, COALESCE(e.size_bytes, -1) ASC, LOWER(e.display_name) ASC";
            default -> "e.type_rank ASC, LOWER(e.display_name) ASC, e.id ASC";
        };

        String sql = """
                WITH entries AS (
                    SELECT 'FOLDER'::text AS entry_type,
                           f.folder_id AS id,
                           f.display_name AS display_name,
                           'inode/directory'::text AS content_type,
                           NULL::bigint AS size_bytes,
                           rs.share_id AS direct_share_id,
                           rs.permission AS direct_permission,
                           f.updated_at AS updated_at,
                           COALESCE(cu.email, CASE WHEN f.created_by_user_id IS NULL THEN NULL ELSE 'Deleted user' END) AS contributor_email,
                           f.lock_version AS lock_version,
                           0 AS type_rank
                    FROM folders f
                    LEFT JOIN users cu ON cu.user_id = f.created_by_user_id
                    LEFT JOIN resource_shares rs
                      ON rs.resource_type = 'FOLDER'
                     AND rs.folder_id = f.folder_id
                     AND rs.owner_user_id = f.owner_user_id
                     AND rs.recipient_user_id = ?
                     AND rs.revoked_at IS NULL
                    WHERE f.owner_user_id = ?
                      AND f.parent_folder_id = ?
                      AND f.folder_state = 'ACTIVE'
                    UNION ALL
                    SELECT 'FILE'::text AS entry_type,
                           fi.file_id AS id,
                           fi.display_name AS display_name,
                           fv.content_type AS content_type,
                           fv.size_bytes AS size_bytes,
                           rs.share_id AS direct_share_id,
                           rs.permission AS direct_permission,
                           fi.updated_at AS updated_at,
                           COALESCE(vu.email, cu.email, CASE WHEN fv.uploaded_by_user_id IS NULL AND fi.created_by_user_id IS NULL THEN NULL ELSE 'Deleted user' END) AS contributor_email,
                           fi.lock_version AS lock_version,
                           1 AS type_rank
                    FROM files fi
                    JOIN file_versions fv
                      ON fv.file_id = fi.file_id AND fv.owner_user_id = fi.owner_user_id
                     AND fv.version_state = 'ACTIVE' AND %s
                    LEFT JOIN users vu ON vu.user_id = fv.uploaded_by_user_id
                    LEFT JOIN users cu ON cu.user_id = fi.created_by_user_id
                    LEFT JOIN resource_shares rs
                      ON rs.resource_type = 'FILE'
                     AND rs.file_id = fi.file_id
                     AND rs.owner_user_id = fi.owner_user_id
                     AND rs.recipient_user_id = ?
                     AND rs.revoked_at IS NULL
                    WHERE fi.owner_user_id = ?
                      AND fi.folder_id = ?
                      AND fi.file_state = 'ACTIVE'
                )
                SELECT e.*, COUNT(*) OVER() AS total_count
                FROM entries e
                WHERE 1 = 1 %s
                ORDER BY %s
                LIMIT ? OFFSET ?
                """.formatted(scanPredicate, searchPred, orderBy);

        List<Object> params = new ArrayList<>();
        params.add(actorUserId);
        params.add(folderAccess.ownerUserId());
        params.add(folderId);
        params.add(actorUserId);
        params.add(folderAccess.ownerUserId());
        params.add(folderId);
        if (escapedQuery != null) {
            params.add("%" + escapedQuery + "%");
        }
        params.add(safeSize);
        params.add((long) (safePage - 1) * safeSize);

        SharePermission folderPerm = folderAccess.effectivePermission();
        long[] totalHolder = {0L};
        List<SharedFolderEntryDto> items = jdbcTemplate.query(sql, (rs, i) -> {
            totalHolder[0] = rs.getLong("total_count");
            String directPermStr = rs.getString("direct_permission");
            SharePermission directPerm = directPermStr != null ? SharePermission.valueOf(directPermStr) : null;
            SharePermission effective = SharePermission.strongest(folderPerm, directPerm);
            UUID directShareId = rs.getObject("direct_share_id", UUID.class);
            long rawSize = rs.getLong("size_bytes");
            Long sizeVal = rs.wasNull() ? null : rawSize;
            return new SharedFolderEntryDto(
                    rs.getString("entry_type"),
                    rs.getObject("id", UUID.class),
                    rs.getString("display_name"),
                    rs.getString("content_type"),
                    sizeVal,
                    effective.name(),
                    directShareId != null,
                    directShareId,
                    rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("contributor_email"),
                    rs.getLong("lock_version"),
                    false);
        }, params.toArray());

        boolean canRenameCurrentFolder = folderAccess.source() == ResourceAccessService.AccessSource.OWNER
                || (folderAccess.inheritedPermission() == SharePermission.EDITOR
                    && !folderId.equals(folderAccess.authorizedRootFolderId()));

        long totalItems = totalHolder[0];
        int totalPages = totalItems == 0L ? 0 : (int) ((totalItems + safeSize - 1L) / safeSize);
        return new SharedFolderContentsDto(
                folderId,
                displayName,
                folderAccess.ownerEmail(),
                folderAccess.effectivePermission().name(),
                folderAccess.source().name(),
                folderAccess.directShareId(),
                folderAccess.inheritedPermission() != null,
                folderAccess.inheritedPermission() != null ? folderAccess.inheritedPermission().name() : null,
                folderAccess.safeBreadcrumbs(),
                items,
                safePage,
                safeSize,
                totalItems,
                totalPages,
                canRenameCurrentFolder);
    }

    @Transactional(readOnly = true)
    public SharedFileDetailDto getSharedFileDetail(UUID actorUserId, UUID fileId) {
        SharedFileAccessRef ref = accessService.requireFileAccess(actorUserId, fileId, ResourceAction.VIEW_METADATA);
        EffectiveAccess acc = ref.access();
        // Only reveal parentFolderId when the caller actually has access to the parent folder!
        UUID safeParentFolderId = acc.authorizedRootFolderId() != null || acc.source() == ResourceAccessService.AccessSource.OWNER
                ? ref.parentFolderId()
                : null;
        List<String> contribRows = jdbcTemplate.query("""
                SELECT COALESCE(vu.email, cu.email)
                FROM files f
                LEFT JOIN file_versions fv ON fv.file_id = f.file_id AND fv.version_state = 'ACTIVE'
                LEFT JOIN users vu ON vu.user_id = fv.uploaded_by_user_id
                LEFT JOIN users cu ON cu.user_id = f.created_by_user_id
                WHERE f.file_id = ? AND f.owner_user_id = ?
                """, (rs, i) -> rs.getString(1), ref.fileId(), ref.ownerUserId());
        String contributorEmail = contribRows.isEmpty() ? null : contribRows.get(0);
        return new SharedFileDetailDto(
                ref.fileId(),
                ref.displayName(),
                ref.contentType(),
                ref.sizeBytes(),
                ref.sha256(),
                ref.ownerEmail(),
                acc.effectivePermission().name(),
                acc.source().name(),
                acc.directShareId(),
                acc.inheritedPermission() != null,
                acc.inheritedPermission() != null ? acc.inheritedPermission().name() : null,
                safeParentFolderId,
                acc.safeBreadcrumbs(),
                ref.updatedAt(),
                ref.lockVersion(),
                contributorEmail);
    }

    /**
     * Permanently removes share grants referencing a file entering irreversible purge.
     */
    public void deleteSharesForFile(UUID ownerUserId, UUID fileId) {
        jdbcTemplate.update(
                "DELETE FROM resource_shares WHERE owner_user_id = ? AND resource_type = 'FILE' AND file_id = ?",
                ownerUserId, fileId);
    }

    private String assertOwnerCanShare(UUID ownerUserId, ResourceType resourceType, UUID resourceId) {
        if (resourceType == ResourceType.FILE) {
            SharedFileAccessRef ref = accessService.resolveFileAccess(ownerUserId, resourceId)
                    .orElseThrow(ResourceAccessService::resourceNotFound);
            if (!ref.access().canPerform(ResourceAction.MANAGE_ACCESS)) {
                throw ResourceAccessService.accessForbidden(ResourceAction.MANAGE_ACCESS);
            }
            return ref.ownerEmail();
        }
        EffectiveAccess acc = accessService.resolveFolderAccess(ownerUserId, resourceId)
                .orElseThrow(ResourceAccessService::resourceNotFound);
        if (!acc.canPerform(ResourceAction.MANAGE_ACCESS)) {
            throw ResourceAccessService.accessForbidden(ResourceAction.MANAGE_ACCESS);
        }
        return acc.ownerEmail();
    }

    private boolean upsertOrKeepGrant(UUID ownerUserId,
                                      UUID recipientUserId,
                                      ResourceType resourceType,
                                      UUID resourceId,
                                      SharePermission permission,
                                      String message,
                                      Timestamp ts) {
        String idCol = resourceType == ResourceType.FILE ? "file_id" : "folder_id";
        List<Map<String, Object>> existing = jdbcTemplate.queryForList("""
                SELECT share_id, permission, message FROM resource_shares
                WHERE owner_user_id = ?
                  AND recipient_user_id = ?
                  AND resource_type = ?
                  AND %s = ?
                  AND revoked_at IS NULL
                FOR UPDATE
                """.formatted(idCol), ownerUserId, recipientUserId, resourceType.name(), resourceId);

        if (!existing.isEmpty()) {
            UUID shareId = (UUID) existing.get(0).get("share_id");
            String existingPerm = (String) existing.get(0).get("permission");
            String existingMsg = (String) existing.get(0).get("message");
            if (!permission.name().equals(existingPerm) || !Objects.equals(message, existingMsg)) {
                jdbcTemplate.update("""
                        UPDATE resource_shares
                        SET permission = ?, message = ?, revision = revision + 1, updated_at = GREATEST(updated_at, ?)
                        WHERE share_id = ?
                        """, permission.name(), message, ts, shareId);
                return true;
            }
            return false;
        }

        try {
            jdbcTemplate.update("""
                    INSERT INTO resource_shares (
                        share_id, resource_type, file_id, folder_id,
                        owner_user_id, recipient_user_id, permission, message,
                        revision, created_at, updated_at, revoked_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, NULL)
                    """,
                    UUID.randomUUID(),
                    resourceType.name(),
                    resourceType == ResourceType.FILE ? resourceId : null,
                    resourceType == ResourceType.FOLDER ? resourceId : null,
                    ownerUserId,
                    recipientUserId,
                    permission.name(),
                    message,
                    ts,
                    ts);
            return true;
        } catch (DuplicateKeyException ex) {
            // Concurrent identical invite race: keep single active row safely.
            return false;
        }
    }

    private Map<UUID, SharePermission> loadInheritedRecipientPermissions(UUID ownerUserId,
                                                                         ResourceType resourceType,
                                                                         UUID resourceId) {
        UUID startParentId;
        if (resourceType == ResourceType.FILE) {
            List<UUID> parents = jdbcTemplate.query(
                    "SELECT folder_id FROM files WHERE file_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), resourceId, ownerUserId);
            startParentId = parents.isEmpty() ? null : parents.get(0);
        } else {
            List<UUID> parents = jdbcTemplate.query(
                    "SELECT parent_folder_id FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), resourceId, ownerUserId);
            startParentId = parents.isEmpty() ? null : parents.get(0);
        }
        if (startParentId == null) {
            return Collections.emptyMap();
        }
        int maxDepth = folderHierarchyService.getMaxDepth();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                WITH RECURSIVE anc AS (
                    SELECT f.folder_id, f.parent_folder_id, 0 AS depth, ARRAY[f.folder_id] AS visited
                    FROM folders f
                    WHERE f.folder_id = ? AND f.owner_user_id = ? AND f.folder_state = 'ACTIVE'
                    UNION ALL
                    SELECT p.folder_id, p.parent_folder_id, a.depth + 1, a.visited || p.folder_id
                    FROM folders p
                    JOIN anc a ON p.folder_id = a.parent_folder_id
                    WHERE p.owner_user_id = ? AND p.folder_state = 'ACTIVE'
                      AND a.depth < ? AND NOT (p.folder_id = ANY(a.visited))
                )
                SELECT rs.recipient_user_id, rs.permission
                FROM anc a
                JOIN resource_shares rs
                  ON rs.resource_type = 'FOLDER'
                 AND rs.folder_id = a.folder_id
                 AND rs.owner_user_id = ?
                 AND rs.revoked_at IS NULL
                """, startParentId, ownerUserId, ownerUserId, maxDepth, ownerUserId);

        Map<UUID, SharePermission> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            UUID rid = (UUID) r.get("recipient_user_id");
            SharePermission p = SharePermission.valueOf((String) r.get("permission"));
            out.merge(rid, p, SharePermission::strongest);
        }
        return out;
    }

    private void recordAudit(String eventType, String severity, UUID actorUserId, String description) {
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    eventType, severity, "SHARING", actorUserId,
                    null, null, null, description,
                    null, false, null, null, "/shared-with-me",
                    false, false, null, null);
        }
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.trim().replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "");
        if (cleaned.length() > MAX_MESSAGE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "message-too-long",
                    "Message Too Long",
                    "Optional share message must be " + MAX_MESSAGE_LENGTH + " characters or fewer.",
                    "SHARE_MESSAGE_TOO_LONG");
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String normalizeEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Email is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 254 || !normalized.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) {
            throw new IllegalArgumentException("Invalid email format");
        }
        return normalized;
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private Instant nowMicros() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
