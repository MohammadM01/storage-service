package com.objectstorage.admin;

import com.objectstorage.admin.AdminAnalyticsDtos.AdminAuditLogItemDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminAuditLogPageDto;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.quota.QuotaService.QuotaUpdateResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Administrator account lifecycle, bulk approval, quota management, suspension revocation,
 * and durable append-only audit logging service.
 *
 * Enforces {@code ROLE_ADMIN}, self-suspension prevention, last active admin protection,
 * deterministic lock ordering, immediate session invalidation, share-link revocation,
 * and safe cancellation of active upload sessions (never holding DB tx across storage I/O).
 */
@Service
@PreAuthorize("hasRole('ADMIN')")
public class AdminUserManagementService {

    static final int MAX_BULK_APPROVE_SIZE = 100;
    static final int MAX_REASON_LENGTH = 500;
    static final int MAX_AUDIT_PAGE_SIZE = 100;

    private static final Set<String> VALID_AUDIT_ACTIONS = Set.of(
            "APPROVE", "REJECT", "SUSPEND", "REACTIVATE", "QUOTA_UPDATE", "BULK_APPROVE", "INCIDENT_UPDATE");

    private final JdbcTemplate jdbcTemplate;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final Clock clock;
    private final boolean emailVerificationRequired;

    AdminUserManagementService(JdbcTemplate jdbcTemplate,
                               QuotaService quotaService,
                               FileLifecycleService fileLifecycleService,
                               Clock clock) {
        this(jdbcTemplate, quotaService, fileLifecycleService, clock, false);
    }

    @Autowired
    AdminUserManagementService(JdbcTemplate jdbcTemplate,
                               QuotaService quotaService,
                               FileLifecycleService fileLifecycleService,
                               Clock clock,
                               @Value("${app.email-verification.required:true}") boolean emailVerificationRequired) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.clock = Objects.requireNonNull(clock);
        this.emailVerificationRequired = emailVerificationRequired;
    }

    public record UserActionResult(
            UUID userId,
            String email,
            String previousApprovalStatus,
            String approvalStatus,
            boolean changed,
            int sessionsInvalidated,
            int sharesRevoked,
            int uploadsCancelled
    ) {
    }

    public record BulkApproveItemFailure(UUID userId, String code, String message) {
    }

    public record BulkApproveResult(
            int requestedCount,
            int approvedCount,
            int skippedCount,
            List<BulkApproveItemFailure> failedItems
    ) {
    }

    public record PendingCountDto(long pendingCount) {
    }

    @Transactional(readOnly = true)
    public PendingCountDto getPendingApprovalCount() {
        long count = Objects.requireNonNullElse(
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM users WHERE approval_status = 'PENDING_APPROVAL'",
                        Long.class),
                0L);
        return new PendingCountDto(count);
    }

    @Transactional
    public UserActionResult approveUser(UUID actorUserId, UUID targetUserId, String rawReason) {
        return approveUser(actorUserId, targetUserId, rawReason, null);
    }

    @Transactional
    public UserActionResult approveUser(UUID actorUserId,
                                        UUID targetUserId,
                                        String rawReason,
                                        Long initialQuotaBytes) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        if (initialQuotaBytes != null && initialQuotaBytes <= 0L) {
            throw invalidParam("Initial storage quota must be positive.");
        }
        String reason = sanitizeReason(rawReason);
        Instant now = nowMicros();

        LockedUser target = lockUserOrThrow(targetUserId);
        if (!"ACTIVE".equals(target.accountStatus())) {
            throw conflict("ACCOUNT_NOT_ACTIVE", "Only active accounts can be approved.");
        }
        if ("APPROVED".equals(target.approvalStatus())) {
            return new UserActionResult(
                    target.userId(), target.email(), target.approvalStatus(), "APPROVED", false, 0, 0, 0);
        }
        if (!"PENDING_APPROVAL".equals(target.approvalStatus())) {
            throw conflict("INVALID_APPROVAL_TRANSITION",
                    "Only accounts pending approval can be approved. Current status: " + target.approvalStatus());
        }
        if (emailVerificationRequired && !target.emailVerified()) {
            throw conflict("EMAIL_NOT_VERIFIED",
                    "Cannot approve this account until the user verifies their email address.");
        }

        Long previousQuota = null;
        Long appliedQuota = null;
        if (initialQuotaBytes != null) {
            QuotaUpdateResult quotaRes = quotaService.updateUserQuota(targetUserId, initialQuotaBytes);
            previousQuota = quotaRes.previousQuotaBytes();
            appliedQuota = quotaRes.newQuotaBytes();
        }

        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE users
                SET approval_status = 'APPROVED',
                    approval_updated_at = GREATEST(created_at, ?),
                    updated_at = GREATEST(updated_at, ?)
                WHERE user_id = ?
                """, ts, ts, targetUserId);

        insertAudit(actorUserId, targetUserId, "APPROVE",
                target.approvalStatus(), "APPROVED", previousQuota, appliedQuota, reason, now);
        if (appliedQuota != null && !Objects.equals(previousQuota, appliedQuota)) {
            insertAudit(actorUserId, targetUserId, "QUOTA_UPDATE",
                    null, null, previousQuota, appliedQuota, reason, now);
        }

        return new UserActionResult(
                target.userId(), target.email(), target.approvalStatus(), "APPROVED", true, 0, 0, 0);
    }

    @Transactional
    public UserActionResult rejectUser(UUID actorUserId, UUID targetUserId, String rawReason) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        String reason = sanitizeReason(rawReason);
        Instant now = nowMicros();

        LockedUser target = lockUserOrThrow(targetUserId);
        if ("REJECTED".equals(target.approvalStatus())) {
            return new UserActionResult(
                    target.userId(), target.email(), target.approvalStatus(), "REJECTED", false, 0, 0, 0);
        }
        if (!"PENDING_APPROVAL".equals(target.approvalStatus())) {
            throw conflict("INVALID_APPROVAL_TRANSITION",
                    "Only accounts pending approval can be rejected. Current status: " + target.approvalStatus());
        }
        if ("ADMIN".equals(target.role())) {
            throw conflict("CANNOT_REJECT_ADMIN", "Administrator accounts cannot be rejected.");
        }

        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE users
                SET approval_status = 'REJECTED',
                    approval_updated_at = GREATEST(created_at, ?),
                    updated_at = GREATEST(updated_at, ?)
                WHERE user_id = ?
                """, ts, ts, targetUserId);

        jdbcTemplate.update("""
                UPDATE user_sessions
                SET revoked_at = GREATEST(created_at, ?), revocation_reason = 'ACCOUNT_REJECTED'
                WHERE user_id = ? AND revoked_at IS NULL
                """, ts, targetUserId);
        int sessionsInvalidated = invalidateAllSessionsForEmail(target.email());
        insertAudit(actorUserId, targetUserId, "REJECT",
                target.approvalStatus(), "REJECTED", null, null, reason, now);

        return new UserActionResult(
                target.userId(), target.email(), target.approvalStatus(), "REJECTED", true,
                sessionsInvalidated, 0, 0);
    }

    @Transactional
    public UserActionResult suspendUser(UUID actorUserId, UUID targetUserId, String rawReason) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        if (actorUserId.equals(targetUserId)) {
            throw conflict("CANNOT_SUSPEND_SELF", "You cannot suspend your own administrator account.");
        }
        String reason = sanitizeReason(rawReason);
        Instant now = nowMicros();

        // Always lock active approved admins in deterministic order BEFORE suspending an admin
        // so two admins cannot simultaneously suspend each other and leave zero active admins.
        List<UUID> activeAdminIds = jdbcTemplate.query("""
                SELECT user_id FROM users
                WHERE role = 'ADMIN'
                  AND account_status = 'ACTIVE'
                  AND approval_status = 'APPROVED'
                ORDER BY user_id ASC
                FOR UPDATE
                """, (rs, i) -> rs.getObject(1, UUID.class));

        LockedUser target = lockUserOrThrow(targetUserId);
        if (!"ACTIVE".equals(target.accountStatus())) {
            throw conflict("ACCOUNT_NOT_ACTIVE", "Only active accounts can be suspended.");
        }
        if ("SUSPENDED".equals(target.approvalStatus())) {
            int lingeringSessions = invalidateAllSessionsForEmail(target.email());
            return new UserActionResult(
                    target.userId(), target.email(), target.approvalStatus(), "SUSPENDED", false,
                    lingeringSessions, 0, 0);
        }
        if ("REJECTED".equals(target.approvalStatus())) {
            throw conflict("INVALID_APPROVAL_TRANSITION", "Rejected accounts cannot be suspended.");
        }
        if ("ADMIN".equals(target.role())
                && "APPROVED".equals(target.approvalStatus())
                && activeAdminIds.size() <= 1
                && activeAdminIds.contains(targetUserId)) {
            throw conflict("LAST_ADMIN_PROTECTION",
                    "Cannot suspend the last active approved administrator account.");
        }

        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE users
                SET approval_status = 'SUSPENDED',
                    approval_updated_at = GREATEST(created_at, ?),
                    updated_at = GREATEST(updated_at, ?)
                WHERE user_id = ?
                """, ts, ts, targetUserId);

        // 1. Immediately delete all server-side Spring Sessions, mark user_sessions revoked, and invalidate pending MFA challenges.
        jdbcTemplate.update("""
                UPDATE user_sessions
                SET revoked_at = GREATEST(created_at, ?), revocation_reason = 'ACCOUNT_SUSPENDED'
                WHERE user_id = ? AND revoked_at IS NULL
                """, ts, targetUserId);
        int sessionsInvalidated = invalidateAllSessionsForEmail(target.email());
        jdbcTemplate.update("""
                UPDATE mfa_challenges
                SET invalidated_at = GREATEST(created_at, ?)
                WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL
                """, ts, targetUserId);

        // 2. Revoke all active application-managed sharing links (preserved revoked on reactivation!).
        int sharesRevoked = jdbcTemplate.update("""
                UPDATE share_links
                SET revoked_at = GREATEST(created_at, ?)
                WHERE owner_user_id = ? AND revoked_at IS NULL
                """, ts, targetUserId);

        // 3. Cancel active upload sessions & bulk operations, fence off background finalization, and schedule cleanup.
        int uploadsCancelled = cancelActiveUploadsForSuspendedUser(targetUserId, ts);
        cancelActiveBulkOperationsForSuspendedUser(targetUserId, ts);

        insertAudit(actorUserId, targetUserId, "SUSPEND",
                target.approvalStatus(), "SUSPENDED", null, null, reason, now);

        return new UserActionResult(
                target.userId(), target.email(), target.approvalStatus(), "SUSPENDED", true,
                sessionsInvalidated, sharesRevoked, uploadsCancelled);
    }

    @Transactional
    public UserActionResult reactivateUser(UUID actorUserId, UUID targetUserId, String rawReason) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        String reason = sanitizeReason(rawReason);
        Instant now = nowMicros();

        LockedUser target = lockUserOrThrow(targetUserId);
        if (!"ACTIVE".equals(target.accountStatus())) {
            throw conflict("ACCOUNT_NOT_ACTIVE", "Only active accounts can be reactivated.");
        }
        if ("APPROVED".equals(target.approvalStatus())) {
            return new UserActionResult(
                    target.userId(), target.email(), target.approvalStatus(), "APPROVED", false, 0, 0, 0);
        }
        if (!"SUSPENDED".equals(target.approvalStatus())) {
            throw conflict("INVALID_APPROVAL_TRANSITION",
                    "Only suspended accounts can be reactivated. Current status: " + target.approvalStatus());
        }

        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE users
                SET approval_status = 'APPROVED',
                    approval_updated_at = GREATEST(created_at, ?),
                    updated_at = GREATEST(updated_at, ?)
                WHERE user_id = ?
                """, ts, ts, targetUserId);

        // Intentionally do NOT reactivate previously revoked share_links!
        insertAudit(actorUserId, targetUserId, "REACTIVATE",
                target.approvalStatus(), "APPROVED", null, null, reason, now);

        return new UserActionResult(
                target.userId(), target.email(), target.approvalStatus(), "APPROVED", true, 0, 0, 0);
    }

    @Transactional
    public QuotaUpdateResult updateUserQuota(UUID actorUserId,
                                             UUID targetUserId,
                                             long newMaxQuotaBytes,
                                             String rawReason) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        String reason = sanitizeReason(rawReason);

        LockedUser target = lockUserOrThrow(targetUserId);
        QuotaUpdateResult result = quotaService.updateUserQuota(targetUserId, newMaxQuotaBytes);

        if (result.previousQuotaBytes() != result.newQuotaBytes()) {
            insertAudit(
                    actorUserId,
                    targetUserId,
                    "QUOTA_UPDATE",
                    target.approvalStatus(),
                    target.approvalStatus(),
                    result.previousQuotaBytes(),
                    result.newQuotaBytes(),
                    reason,
                    nowMicros());
        }
        return result;
    }

    @Transactional
    public BulkApproveResult bulkApproveUsers(UUID actorUserId, List<UUID> requestedIds, String rawReason) {
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        if (requestedIds == null || requestedIds.isEmpty()) {
            throw invalidParam("Select at least one account to approve.");
        }
        if (requestedIds.size() > MAX_BULK_APPROVE_SIZE) {
            throw invalidParam("Bulk approval supports at most " + MAX_BULK_APPROVE_SIZE + " accounts per request.");
        }

        String reason = sanitizeReason(rawReason);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        // Deduplicate and sort ascending by UUID to guarantee deadlock-free lock order.
        Set<UUID> sortedIds = new TreeSet<>(Comparator.naturalOrder());
        for (UUID id : requestedIds) {
            if (id != null) {
                sortedIds.add(id);
            }
        }
        if (sortedIds.isEmpty()) {
            throw invalidParam("Select at least one valid account to approve.");
        }

        int approved = 0;
        int skipped = 0;
        List<BulkApproveItemFailure> failures = new ArrayList<>();

        for (UUID targetId : sortedIds) {
            List<LockedUser> rows = jdbcTemplate.query("""
                    SELECT user_id, email, account_status, approval_status, email_verified, role
                    FROM users
                    WHERE user_id = ?
                    FOR UPDATE
                    """,
                    (rs, i) -> new LockedUser(
                            rs.getObject("user_id", UUID.class),
                            rs.getString("email"),
                            rs.getString("account_status"),
                            rs.getString("approval_status"),
                            rs.getBoolean("email_verified"),
                            rs.getString("role")),
                    targetId);
            if (rows.isEmpty()) {
                failures.add(new BulkApproveItemFailure(targetId, "USER_NOT_FOUND", "Account not found."));
                continue;
            }
            LockedUser target = rows.get(0);
            if (!"ACTIVE".equals(target.accountStatus())) {
                failures.add(new BulkApproveItemFailure(targetId, "ACCOUNT_NOT_ACTIVE", "Account is not active."));
                continue;
            }
            if ("APPROVED".equals(target.approvalStatus())) {
                skipped++;
                continue;
            }
            if (!"PENDING_APPROVAL".equals(target.approvalStatus())) {
                failures.add(new BulkApproveItemFailure(
                        targetId,
                        "NOT_PENDING_APPROVAL",
                        "Account is " + target.approvalStatus() + " and cannot be bulk-approved."));
                continue;
            }
            if (emailVerificationRequired && !target.emailVerified()) {
                failures.add(new BulkApproveItemFailure(
                        targetId,
                        "EMAIL_NOT_VERIFIED",
                        "Account email address has not been verified yet."));
                continue;
            }

            jdbcTemplate.update("""
                    UPDATE users
                    SET approval_status = 'APPROVED',
                        approval_updated_at = GREATEST(created_at, ?),
                        updated_at = GREATEST(updated_at, ?)
                    WHERE user_id = ?
                    """, ts, ts, targetId);
            insertAudit(actorUserId, targetId, "BULK_APPROVE",
                    target.approvalStatus(), "APPROVED", null, null, reason, now);
            approved++;
        }

        return new BulkApproveResult(sortedIds.size(), approved, skipped, failures);
    }

    @Transactional(readOnly = true)
    public AdminAuditLogPageDto listAuditLogs(String actionType, int page, int size) {
        if (page < 1) {
            throw invalidParam("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_AUDIT_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_AUDIT_PAGE_SIZE + ".");
        }

        String normalizedAction = null;
        if (actionType != null && !actionType.isBlank() && !"ALL".equalsIgnoreCase(actionType.trim())) {
            normalizedAction = actionType.trim().toUpperCase(Locale.ROOT);
            if (!VALID_AUDIT_ACTIONS.contains(normalizedAction)) {
                throw invalidParam("Unsupported actionType filter.");
            }
        }

        String where = normalizedAction == null ? "" : "WHERE a.action_type = ? ";
        long total = normalizedAction == null
                ? Objects.requireNonNullElse(
                        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM admin_audit_logs", Long.class), 0L)
                : Objects.requireNonNullElse(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM admin_audit_logs a " + where,
                                Long.class, normalizedAction),
                        0L);

        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new AdminAuditLogPageDto(List.of(), page, size, total, totalPages);
        }

        List<Object> params = new ArrayList<>();
        if (normalizedAction != null) {
            params.add(normalizedAction);
        }
        params.add(size);
        params.add(offset);

        String sql = """
                SELECT
                    a.audit_id,
                    a.actor_user_id,
                    actor.email AS actor_email,
                    a.target_user_id,
                    target.email AS target_email,
                    a.action_type,
                    a.previous_state,
                    a.new_state,
                    a.previous_quota_bytes,
                    a.new_quota_bytes,
                    a.reason,
                    a.created_at
                FROM admin_audit_logs a
                JOIN users actor ON actor.user_id = a.actor_user_id
                JOIN users target ON target.user_id = a.target_user_id
                """ + where + """
                ORDER BY a.created_at DESC, a.audit_id ASC
                LIMIT ? OFFSET ?
                """;

        List<AdminAuditLogItemDto> items = jdbcTemplate.query(
                sql,
                (rs, i) -> new AdminAuditLogItemDto(
                        rs.getObject("audit_id", UUID.class),
                        rs.getObject("actor_user_id", UUID.class),
                        rs.getString("actor_email"),
                        rs.getObject("target_user_id", UUID.class),
                        rs.getString("target_email"),
                        rs.getString("action_type"),
                        rs.getString("previous_state"),
                        rs.getString("new_state"),
                        rs.getObject("previous_quota_bytes") != null ? rs.getLong("previous_quota_bytes") : null,
                        rs.getObject("new_quota_bytes") != null ? rs.getLong("new_quota_bytes") : null,
                        rs.getString("reason"),
                        rs.getTimestamp("created_at").toInstant()),
                params.toArray());

        return new AdminAuditLogPageDto(items, page, size, total, totalPages);
    }

    private int invalidateAllSessionsForEmail(String email) {
        // SPRING_SESSION.PRINCIPAL_NAME stores Authentication.getName() == lowercase email.
        return jdbcTemplate.update(
                "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?",
                email);
    }

    private void cancelActiveBulkOperationsForSuspendedUser(UUID userId, Timestamp ts) {
        List<UUID> opIds = jdbcTemplate.query("""
                SELECT operation_id FROM bulk_operations
                WHERE owner_user_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                """, (rs, i) -> rs.getObject(1, UUID.class), userId);
        for (UUID opId : opIds) {
            jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CANCELLED', lease_expires_at = NULL,
                        error_code = 'ACCOUNT_SUSPENDED', error_message = 'Account suspended.', updated_at = ?
                    WHERE operation_id = ? AND item_state = 'PENDING'
                    """, ts, opId);
            Integer claimed = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bulk_operation_items WHERE operation_id = ? AND item_state = 'CLAIMED'",
                    Integer.class, opId);
            String nextState = (claimed != null && claimed > 0) ? "CANCELLING" : "CANCELLED";
            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = ?,
                        error_summary = 'Stopped because account was suspended.',
                        updated_at = ?,
                        completed_at = CASE WHEN ? = 'CANCELLED' THEN COALESCE(completed_at, ?) ELSE completed_at END
                    WHERE operation_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                    """, nextState, ts, nextState, ts, opId);
            if ("CANCELLED".equals(nextState)) {
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ?
                        WHERE job_type = 'BULK_OPERATION' AND target_type = 'BULK_OPERATION'
                          AND target_id = ? AND job_state = 'PENDING'
                        """, ts, opId);
            }
        }
    }

    private int cancelActiveUploadsForSuspendedUser(UUID userId, Timestamp ts) {
        List<Map<String, Object>> activeSessions = jdbcTemplate.queryForList("""
                SELECT upload_id, target_file_id, target_version_id, expected_active_version_id
                FROM upload_sessions
                WHERE owner_user_id = ?
                  AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION')
                ORDER BY upload_id ASC
                FOR NO KEY UPDATE
                """, userId);

        int cancelled = 0;
        for (Map<String, Object> row : activeSessions) {
            UUID uploadId = (UUID) row.get("upload_id");
            UUID targetFileId = (UUID) row.get("target_file_id");
            UUID targetVersionId = (UUID) row.get("target_version_id");
            UUID expectedActiveVersionId = (UUID) row.get("expected_active_version_id");

            int updated = jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'CANCELLED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = NULL,
                        last_error_code = 'ACCOUNT_SUSPENDED',
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ?
                      AND owner_user_id = ?
                      AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION')
                    """, ts, uploadId, userId);
            if (updated != 1) {
                continue;
            }
            cancelled++;

            if (targetFileId != null && targetVersionId != null) {
                // Schedule safe durable cleanup so any late/partial object bytes are removed before quota releases.
                if (expectedActiveVersionId != null) {
                    fileLifecycleService.markReplacementVersionFailed(
                            userId, targetFileId, targetVersionId, true, "ACCOUNT_SUSPENDED");
                } else {
                    fileLifecycleService.markUploadFailed(
                            userId, targetFileId, targetVersionId, true, "ACCOUNT_SUSPENDED");
                }
                quotaService.holdReservationAsPendingCleanup(userId, uploadId);
            } else {
                quotaService.releaseUploadReservationIfHeld(userId, uploadId);
            }
        }
        return cancelled;
    }

    private void insertAudit(UUID actorUserId,
                             UUID targetUserId,
                             String actionType,
                             String previousState,
                             String newState,
                             Long previousQuotaBytes,
                             Long newQuotaBytes,
                             String reason,
                             Instant now) {
        jdbcTemplate.update("""
                INSERT INTO admin_audit_logs (
                    audit_id, actor_user_id, target_user_id, action_type,
                    previous_state, new_state, previous_quota_bytes, new_quota_bytes,
                    reason, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                actorUserId,
                targetUserId,
                actionType,
                previousState,
                newState,
                previousQuotaBytes,
                newQuotaBytes,
                reason,
                Timestamp.from(now));
    }

    private LockedUser lockUserOrThrow(UUID userId) {
        List<LockedUser> rows = jdbcTemplate.query("""
                SELECT user_id, email, account_status, approval_status, email_verified, role
                FROM users
                WHERE user_id = ?
                FOR UPDATE
                """,
                (rs, i) -> new LockedUser(
                        rs.getObject("user_id", UUID.class),
                        rs.getString("email"),
                        rs.getString("account_status"),
                        rs.getString("approval_status"),
                        rs.getBoolean("email_verified"),
                        rs.getString("role")),
                userId);
        if (rows.isEmpty()) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND, "user-not-found", "Account Not Found",
                    "The requested user account was not found.", "USER_NOT_FOUND");
        }
        return rows.get(0);
    }

    private record LockedUser(
            UUID userId,
            String email,
            String accountStatus,
            String approvalStatus,
            boolean emailVerified,
            String role
    ) {
    }

    private static String sanitizeReason(String rawReason) {
        if (rawReason == null) {
            return null;
        }
        String trimmed = rawReason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_REASON_LENGTH) {
            throw invalidParam("Administrative reason must not exceed " + MAX_REASON_LENGTH + " characters.");
        }
        return trimmed;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException conflict(String code, String detail) {
        return new ApiException(HttpStatus.CONFLICT, code.toLowerCase(Locale.ROOT), "Action Rejected", detail, code);
    }

    private static ApiException invalidParam(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
