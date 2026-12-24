package com.objectstorage.admin;

import com.objectstorage.admin.AdminAnalyticsDtos.AdminAuditLogPageDto;
import com.objectstorage.admin.AdminUserManagementService.BulkApproveResult;
import com.objectstorage.admin.AdminUserManagementService.PendingCountDto;
import com.objectstorage.admin.AdminUserManagementService.UserActionResult;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.quota.QuotaService.QuotaUpdateResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * CSRF-protected, {@code ROLE_ADMIN}-enforced user approval, suspension, quota management,
 * and read-only audit history endpoints under {@code /api/v1/admin/**}.
 *
 * Intentionally exposes NO unrestricted role promotion endpoint and NO access to private file contents.
 */
@RestController
@RequestMapping("/api/v1/admin")
@PreAuthorize("hasRole('ADMIN')")
class AdminUserManagementController {

    private static final int MAX_MUTATIONS_PER_MIN = 60;
    private static final Duration MUTATION_WINDOW = Duration.ofMinutes(1);

    private final AdminUserManagementService service;
    private final RateLimiter rateLimiter;

    AdminUserManagementController(AdminUserManagementService service, RateLimiter rateLimiter) {
        this.service = Objects.requireNonNull(service);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    private void enforceMutationLimit(AuthenticatedUser actor) {
        var limit = rateLimiter.tryConsumeTokenBucket(
                "admin:mutation:user:" + actor.userId(), MAX_MUTATIONS_PER_MIN, MUTATION_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
    }

    record ApproveRequest(
            @Size(max = AdminUserManagementService.MAX_REASON_LENGTH,
                    message = "Reason must not exceed 500 characters.")
            String reason,
            @Positive(message = "maxQuotaBytes must be positive.")
            Long maxQuotaBytes
    ) {
    }

    record UpdateQuotaRequest(
            @NotNull(message = "maxQuotaBytes is required.")
            @Positive(message = "maxQuotaBytes must be positive.")
            Long maxQuotaBytes,
            @Size(max = AdminUserManagementService.MAX_REASON_LENGTH,
                    message = "Reason must not exceed 500 characters.")
            String reason
    ) {
    }

    record BulkApproveRequest(
            @NotEmpty(message = "Select at least one account to approve.")
            @Size(max = AdminUserManagementService.MAX_BULK_APPROVE_SIZE,
                    message = "Bulk approval supports at most 100 accounts per request.")
            List<UUID> userIds,
            @Size(max = AdminUserManagementService.MAX_REASON_LENGTH,
                    message = "Reason must not exceed 500 characters.")
            String reason
    ) {
    }

    @GetMapping("/pending-count")
    ResponseEntity<PendingCountDto> pendingCount() {
        return ResponseEntity.ok(service.getPendingApprovalCount());
    }

    record ReasonRequest(
            @Size(max = AdminUserManagementService.MAX_REASON_LENGTH,
                    message = "Reason must not exceed 500 characters.")
            String reason
    ) {
    }

    @PostMapping("/users/{userId}/approve")
    ResponseEntity<UserActionResult> approve(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable("userId") UUID userId,
            @Valid @RequestBody(required = false) ApproveRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(service.approveUser(
                actor.userId(),
                userId,
                body != null ? body.reason() : null,
                body != null ? body.maxQuotaBytes() : null));
    }

    @PostMapping("/users/{userId}/reject")
    ResponseEntity<UserActionResult> reject(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable("userId") UUID userId,
            @Valid @RequestBody(required = false) ReasonRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(service.rejectUser(actor.userId(), userId, body != null ? body.reason() : null));
    }

    @PostMapping("/users/{userId}/suspend")
    ResponseEntity<UserActionResult> suspend(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable("userId") UUID userId,
            @Valid @RequestBody(required = false) ReasonRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(service.suspendUser(actor.userId(), userId, body != null ? body.reason() : null));
    }

    @PostMapping("/users/{userId}/reactivate")
    ResponseEntity<UserActionResult> reactivate(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable("userId") UUID userId,
            @Valid @RequestBody(required = false) ReasonRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(service.reactivateUser(actor.userId(), userId, body != null ? body.reason() : null));
    }

    @PatchMapping("/users/{userId}/quota")
    ResponseEntity<QuotaUpdateResult> updateQuota(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable("userId") UUID userId,
            @Valid @RequestBody UpdateQuotaRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(
                service.updateUserQuota(actor.userId(), userId, body.maxQuotaBytes(), body.reason()));
    }

    @PostMapping("/users/bulk-approve")
    ResponseEntity<BulkApproveResult> bulkApprove(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody BulkApproveRequest body) {
        enforceMutationLimit(actor);
        return ResponseEntity.ok(service.bulkApproveUsers(actor.userId(), body.userIds(), body.reason()));
    }

    @GetMapping("/audit-logs")
    ResponseEntity<AdminAuditLogPageDto> auditLogs(
            @RequestParam(value = "actionType", required = false) String actionType,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "25") int size) {
        return ResponseEntity.ok(service.listAuditLogs(actionType, page, size));
    }
}
