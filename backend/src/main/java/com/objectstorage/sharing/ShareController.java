package com.objectstorage.sharing;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ShareService.CreateShareCommand;
import com.objectstorage.sharing.ShareService.CreateShareResult;
import com.objectstorage.sharing.ShareService.ShareLinkItemDto;
import com.objectstorage.sharing.ShareService.ShareLinkPageDto;
import com.objectstorage.sharing.ShareService.UpdateShareCommand;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated, CSRF-protected sharing link management endpoints ({@code /api/v1/shares}).
 */
@RestController
@RequestMapping("/api/v1/shares")
class ShareController {

    private static final int MAX_CREATES_PER_MIN = 10;
    private static final int MAX_UPDATES_PER_MIN = 30;
    private static final int MAX_REGENS_PER_MIN = 10;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    private final ShareService shareService;
    private final RateLimiter rateLimiter;
    private SecurityEventService securityEventService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    ShareController(ShareService shareService, RateLimiter rateLimiter) {
        this.shareService = Objects.requireNonNull(shareService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    record CreateShareRequest(
            @NotNull(message = "fileId is required.")
            UUID fileId,
            UUID versionId,
            String expiresIn,
            String expiresAt,
            String accessMode,
            Integer maxDownloads,
            @Size(max = ShareService.MAX_PASSWORD_LENGTH, message = "Password exceeds maximum length.")
            String password,
            @Size(max = ShareService.MAX_PASSWORD_LENGTH, message = "Password confirmation exceeds maximum length.")
            String confirmPassword
    ) {
        @Override
        public String toString() {
            return "CreateShareRequest{fileId=" + fileId + ", accessMode=" + accessMode
                    + ", maxDownloads=" + maxDownloads + ", password=[REDACTED]}";
        }
    }

    record UpdateShareRequest(
            String expiresIn,
            String expiresAt,
            String accessMode,
            Boolean updateMaxDownloads,
            Integer maxDownloads,
            @Size(max = ShareService.MAX_PASSWORD_LENGTH, message = "Password exceeds maximum length.")
            String newPassword,
            @Size(max = ShareService.MAX_PASSWORD_LENGTH, message = "Password confirmation exceeds maximum length.")
            String confirmPassword,
            Boolean removePassword
    ) {
        @Override
        public String toString() {
            return "UpdateShareRequest{accessMode=" + accessMode + ", password=[REDACTED]}";
        }
    }

    @PostMapping
    ResponseEntity<CreateShareResult> createShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody CreateShareRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "share:create:user:" + principal.userId(), MAX_CREATES_PER_MIN, RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        Instant customExpiresAt = ShareService.parseOptionalInstant(request.expiresAt());
        CreateShareResult created = shareService.createShare(new CreateShareCommand(
                principal.userId(),
                request.fileId(),
                request.versionId(),
                request.expiresIn(),
                customExpiresAt,
                request.accessMode(),
                request.maxDownloads(),
                request.password(),
                request.confirmPassword()));
        if (securityEventService != null) {
            securityEventService.evaluateSharingSpike(principal.userId(), null);
        }
        // Never cache one-time raw sharing URL responses.
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .body(created);
    }

    @GetMapping
    ResponseEntity<ShareLinkPageDto> listShares(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "status", defaultValue = "ALL") String status,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "sort", defaultValue = "NEWEST") String sort) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(shareService.listShares(principal.userId(), page, size, status, q, sort));
    }

    @PatchMapping("/{shareLinkId}")
    ResponseEntity<ShareLinkItemDto> updateShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareLinkId") UUID shareLinkId,
            @Valid @RequestBody UpdateShareRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "share:update:user:" + principal.userId(), MAX_UPDATES_PER_MIN, RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        Instant customExpiresAt = ShareService.parseOptionalInstant(request.expiresAt());
        boolean updateMax = Boolean.TRUE.equals(request.updateMaxDownloads());
        boolean removePw = Boolean.TRUE.equals(request.removePassword());
        ShareLinkItemDto updated = shareService.updateShareSettings(new UpdateShareCommand(
                principal.userId(),
                shareLinkId,
                request.expiresIn(),
                customExpiresAt,
                request.accessMode(),
                updateMax,
                request.maxDownloads(),
                request.newPassword(),
                request.confirmPassword(),
                removePw));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(updated);
    }

    @PostMapping("/{shareLinkId}/regenerate")
    ResponseEntity<CreateShareResult> regenerateShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareLinkId") UUID shareLinkId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "share:regen:user:" + principal.userId(), MAX_REGENS_PER_MIN, RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        CreateShareResult regenerated = shareService.regenerateShareLink(principal.userId(), shareLinkId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .body(regenerated);
    }

    @DeleteMapping("/{shareLinkId}")
    ResponseEntity<Void> revokeShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareLinkId") UUID shareLinkId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        shareService.revokeShare(principal.userId(), shareLinkId);
        return ResponseEntity.noContent().build();
    }
}
