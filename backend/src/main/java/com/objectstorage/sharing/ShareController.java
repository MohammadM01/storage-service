package com.objectstorage.sharing;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ShareService.CreateShareResult;
import com.objectstorage.sharing.ShareService.ShareLinkPageDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated, CSRF-protected sharing link management endpoints ({@code /api/v1/shares}).
 */
@RestController
@RequestMapping("/api/v1/shares")
class ShareController {

    private static final int MAX_CREATES_PER_MIN = 10;
    private static final Duration CREATE_WINDOW = Duration.ofMinutes(1);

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
            @NotBlank(message = "expiresIn is required (1h, 24h, or 7d).")
            String expiresIn
    ) {
    }

    @PostMapping
    ResponseEntity<CreateShareResult> createShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody CreateShareRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "share:create:user:" + principal.userId(), MAX_CREATES_PER_MIN, CREATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        CreateShareResult created = shareService.createShare(
                principal.userId(), request.fileId(), request.versionId(), request.expiresIn());
        if (securityEventService != null) {
            securityEventService.evaluateSharingSpike(principal.userId(), null);
        }
        // Never cache one-time raw sharing URL responses.
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @GetMapping
    ResponseEntity<ShareLinkPageDto> listShares(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(shareService.listShares(principal.userId(), page, size));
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
