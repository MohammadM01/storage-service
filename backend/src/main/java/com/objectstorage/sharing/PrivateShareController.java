package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.sharing.PrivateShareService.BatchShareResultDto;
import com.objectstorage.sharing.PrivateShareService.CollaboratorDto;
import com.objectstorage.sharing.PrivateShareService.ResourceCollaboratorsDto;
import com.objectstorage.sharing.PrivateShareService.RevokeShareResultDto;
import com.objectstorage.sharing.ResourceAccessService.ResourceType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-only, CSRF-protected REST endpoints for managing private user-to-user collaboration grants.
 */
@RestController
@RequestMapping("/api/v1/private-shares")
class PrivateShareController {

    private static final int MAX_GRANTS_PER_MIN = 30;
    private static final int MAX_UPDATES_PER_MIN = 60;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    private final PrivateShareService privateShareService;
    private final RateLimiter rateLimiter;

    PrivateShareController(PrivateShareService privateShareService, RateLimiter rateLimiter) {
        this.privateShareService = Objects.requireNonNull(privateShareService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    record GrantAccessRequest(
            @NotBlank(message = "resourceType is required.")
            String resourceType,
            @NotNull(message = "resourceId is required.")
            UUID resourceId,
            @NotEmpty(message = "At least one recipient email is required.")
            @Size(max = PrivateShareService.MAX_RECIPIENTS_PER_REQUEST, message = "Too many recipients.")
            List<String> emails,
            @NotBlank(message = "permission is required.")
            String permission,
            @Size(max = PrivateShareService.MAX_MESSAGE_LENGTH, message = "Message exceeds maximum length.")
            String message
    ) {
        @Override
        public String toString() {
            return "GrantAccessRequest{resourceType=" + resourceType + ", resourceId=" + resourceId
                    + ", recipientCount=" + (emails != null ? emails.size() : 0)
                    + ", permission=" + permission + "}";
        }
    }

    record UpdatePermissionRequest(
            @NotBlank(message = "permission is required.")
            String permission
    ) {
    }

    @PostMapping
    ResponseEntity<BatchShareResultDto> grantAccess(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody GrantAccessRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("pshare:grant:user:" + principal.userId(), MAX_GRANTS_PER_MIN);
        ResourceType type = parseResourceType(request.resourceType());
        BatchShareResultDto result = privateShareService.grantAccess(
                principal.userId(), type, request.resourceId(),
                request.emails(), request.permission(), request.message());
        return ResponseEntity.status(HttpStatus.OK)
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    @GetMapping("/resource/{resourceType}/{resourceId}")
    ResponseEntity<ResourceCollaboratorsDto> listCollaborators(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("resourceType") String rawType,
            @PathVariable("resourceId") UUID resourceId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        ResourceType type = parseResourceType(rawType);
        ResourceCollaboratorsDto result = privateShareService.listCollaborators(
                principal.userId(), type, resourceId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    @PatchMapping("/{shareId}")
    ResponseEntity<CollaboratorDto> updatePermission(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareId") UUID shareId,
            @Valid @RequestBody UpdatePermissionRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("pshare:update:user:" + principal.userId(), MAX_UPDATES_PER_MIN);
        CollaboratorDto updated = privateShareService.updatePermission(
                principal.userId(), shareId, request.permission());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(updated);
    }

    @DeleteMapping("/{shareId}")
    ResponseEntity<RevokeShareResultDto> revokeShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareId") UUID shareId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("pshare:revoke:user:" + principal.userId(), MAX_UPDATES_PER_MIN);
        RevokeShareResultDto result = privateShareService.revokeByOwner(principal.userId(), shareId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    private void enforceRateLimit(String key, int maxRequests) {
        var decision = rateLimiter.tryConsumeTokenBucket(key, maxRequests, RATE_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }

    private static ResourceType parseResourceType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-resource-type",
                    "Invalid Resource Type", "resourceType must be FILE or FOLDER.", "INVALID_RESOURCE_TYPE");
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "FILE" -> ResourceType.FILE;
            case "FOLDER" -> ResourceType.FOLDER;
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-resource-type",
                    "Invalid Resource Type", "resourceType must be FILE or FOLDER.", "INVALID_RESOURCE_TYPE");
        };
    }
}
