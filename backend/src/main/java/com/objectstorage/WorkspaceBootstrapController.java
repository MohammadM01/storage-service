package com.objectstorage;

import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.UserRole;
import com.objectstorage.navigation.NavigationService.PinnedFolderDto;
import com.objectstorage.quota.QuotaSummary;
import com.objectstorage.upload.DirectMultipartService;
import com.objectstorage.upload.DirectMultipartService.TransferConfigDto;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Root-level composite workspace bootstrap endpoint ({@code GET /api/v1/workspace/bootstrap}).
 *
 * Collapses 5 independent dashboard startup HTTP calls (quota, pinned folders, unread notification
 * count, admin pending approvals count, and transfer config) into ONE single auto-commit SQL
 * query + in-memory config read — slashing cold/warm cloud-hybrid round trips while preserving
 * all existing individual endpoints and module boundaries.
 */
@RestController
@RequestMapping("/api/v1/workspace")
public class WorkspaceBootstrapController {

    private static final int MAX_DEPTH_BOUND = 60;
    private static final TypeReference<List<PinnedFolderJson>> PINNED_LIST_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final DirectMultipartService directMultipartService;
    private final ObjectMapper objectMapper;

    public WorkspaceBootstrapController(JdbcTemplate jdbcTemplate,
                                        DirectMultipartService directMultipartService,
                                        ObjectMapper objectMapper) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.directMultipartService = Objects.requireNonNull(directMultipartService);
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    public record BootstrapResponse(
            QuotaSummary quota,
            long unreadNotifications,
            long pendingApprovals,
            TransferConfigDto transferConfig,
            List<PinnedFolderDto> pinnedFolders
    ) {}

    private record PinnedFolderJson(
            UUID folderId,
            UUID parentFolderId,
            String displayName,
            String locationLabel,
            int sortOrder,
            Instant updatedAt,
            Instant pinnedAt,
            boolean starred
    ) {}

    @GetMapping("/bootstrap")
    public ResponseEntity<BootstrapResponse> bootstrap(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        UUID userId = principal.userId();
        boolean isAdmin = principal.role() == UserRole.ADMIN;
        TransferConfigDto transferConfig = directMultipartService.getTransferConfig();

        // Single auto-commit SQL round trip (zero BEGIN/COMMIT overhead) for all shell metadata.
        BootstrapResponse payload = jdbcTemplate.queryForObject("""
                WITH RECURSIVE active_folders AS (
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
                SELECT q.max_quota_bytes,
                       q.active_bytes,
                       q.historical_bytes,
                       q.recycle_bin_bytes,
                       q.reserved_bytes,
                       q.pending_cleanup_bytes,
                       q.updated_at AS quota_updated_at,
                       (SELECT COUNT(*) FROM user_notifications n WHERE n.user_id = ? AND n.is_read = FALSE) AS unread_count,
                       CASE WHEN ? THEN (SELECT COUNT(*) FROM users u WHERE u.approval_status = 'PENDING_APPROVAL') ELSE 0 END AS pending_count,
                       COALESCE((
                           SELECT jsonb_agg(
                               jsonb_build_object(
                                   'folderId', af.folder_id,
                                   'parentFolderId', af.parent_folder_id,
                                   'displayName', af.display_name,
                                   'locationLabel', COALESCE(pf.path_label, 'Root'),
                                   'sortOrder', up.sort_order,
                                   'updatedAt', f.updated_at,
                                   'pinnedAt', up.created_at,
                                   'starred', (us.item_id IS NOT NULL)
                               )
                               ORDER BY up.sort_order ASC, up.created_at ASC
                           )::text
                           FROM user_pinned_folders up
                           JOIN active_folders af ON af.folder_id = up.folder_id
                           JOIN folders f ON f.folder_id = af.folder_id
                           LEFT JOIN active_folders pf ON pf.folder_id = af.parent_folder_id
                           LEFT JOIN user_stars us
                             ON us.user_id = up.user_id AND us.item_type = 'FOLDER' AND us.item_id = af.folder_id
                           WHERE up.user_id = ?
                       ), '[]') AS pinned_json
                FROM storage_quotas q
                WHERE q.user_id = ?
                """.formatted(MAX_DEPTH_BOUND),
                (rs, i) -> {
                    long limit = rs.getLong("max_quota_bytes");
                    long active = rs.getLong("active_bytes");
                    long historical = rs.getLong("historical_bytes");
                    long trash = rs.getLong("recycle_bin_bytes");
                    long reserved = rs.getLong("reserved_bytes");
                    long pendingCleanup = rs.getLong("pending_cleanup_bytes");
                    long committed = Math.addExact(
                            Math.addExact(active, historical),
                            Math.addExact(trash, pendingCleanup));
                    long available = Math.max(0L, limit - committed - reserved);
                    Timestamp qu = rs.getTimestamp("quota_updated_at");
                    QuotaSummary quota = new QuotaSummary(
                            limit, committed, reserved, available, qu != null ? qu.toInstant() : Instant.EPOCH);

                    long unread = rs.getLong("unread_count");
                    long pendingApprovals = rs.getLong("pending_count");
                    List<PinnedFolderDto> pinned = parsePinned(rs.getString("pinned_json"));
                    return new BootstrapResponse(quota, unread, pendingApprovals, transferConfig, pinned);
                },
                userId, userId, userId, isAdmin, userId, userId);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(payload);
    }

    private List<PinnedFolderDto> parsePinned(String rawJson) {
        if (rawJson == null || rawJson.isBlank() || "[]".equals(rawJson)) {
            return List.of();
        }
        try {
            List<PinnedFolderJson> parsed = objectMapper.readValue(rawJson, PINNED_LIST_TYPE);
            return parsed.stream()
                    .map(p -> new PinnedFolderDto(
                            p.folderId(), p.parentFolderId(), p.displayName(),
                            p.locationLabel(), p.sortOrder(), p.updatedAt(), p.pinnedAt(), p.starred()))
                    .toList();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize pinned folder projection", ex);
        }
    }
}
