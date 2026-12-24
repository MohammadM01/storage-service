package com.objectstorage.identity;

import com.objectstorage.common.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Objects;

/**
 * REST endpoints for Phase 11 secure account deletion and 7-day recovery.
 */
@RestController
public class AccountDeletionController {

    private final AccountDeletionService deletionService;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;

    public AccountDeletionController(AccountDeletionService deletionService,
                                     RateLimiter rateLimiter,
                                     IpAddressMasker ipAddressMasker) {
        this.deletionService = Objects.requireNonNull(deletionService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
    }

    public record DeleteAccountRequest(
            String password,
            String otpCode,
            String recoveryCode,
            String confirmation
    ) {}

    public record RecoveryRequestBody(String email) {}

    public record RecoveryConfirmBody(
            String token,
            String password,
            String otpCode,
            String recoveryCode
    ) {}

    @PostMapping("/api/v1/account/delete")
    public ResponseEntity<AccountDeletionService.DeletionScheduledResult> requestDeletion(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestBody DeleteAccountRequest request,
            HttpServletRequest httpRequest) {
        String ip = ipAddressMasker.resolveEffectiveIp(httpRequest);
        enforceRateLimit("account-delete:ip:" + ip, 10, Duration.ofMinutes(15));
        enforceRateLimit("account-delete:user:" + user.userId(), 5, Duration.ofMinutes(15));

        var result = deletionService.requestDeletion(
                user.userId(),
                request != null ? request.password() : null,
                request != null ? request.otpCode() : null,
                request != null ? request.recoveryCode() : null,
                request != null ? request.confirmation() : null);

        // Clear current HTTP session immediately after deletion is scheduled.
        HttpSession session = httpRequest.getSession(false);
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException ignored) {
            }
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.ok(result);
    }

    @PostMapping("/api/v1/auth/account-recovery/request")
    public ResponseEntity<AccountDeletionService.RecoveryRequestResult> requestRecovery(
            @RequestBody RecoveryRequestBody request,
            HttpServletRequest httpRequest) {
        String ip = ipAddressMasker.resolveEffectiveIp(httpRequest);
        enforceRateLimit("account-recovery-req:ip:" + ip, 10, Duration.ofMinutes(15));
        var result = deletionService.requestRecovery(request != null ? request.email() : null);
        return ResponseEntity.ok(result);
    }

    @PostMapping("/api/v1/auth/account-recovery/confirm")
    public ResponseEntity<AccountDeletionService.RecoveryConfirmResult> confirmRecovery(
            @RequestBody RecoveryConfirmBody request,
            HttpServletRequest httpRequest) {
        String ip = ipAddressMasker.resolveEffectiveIp(httpRequest);
        enforceRateLimit("account-recovery-confirm:ip:" + ip, 10, Duration.ofMinutes(15));
        var result = deletionService.confirmRecovery(
                request != null ? request.token() : null,
                request != null ? request.password() : null,
                request != null ? request.otpCode() : null,
                request != null ? request.recoveryCode() : null);
        return ResponseEntity.ok(result);
    }

    private void enforceRateLimit(String key, int maxAttempts, Duration window) {
        var decision = rateLimiter.tryConsume(key, maxAttempts, window);
        if (!decision.allowed()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate-limited",
                    "Too Many Requests",
                    "Too many requests. Please try again in " + Math.max(1, decision.retryAfterSeconds()) + " seconds.",
                    "RATE_LIMITED");
        }
    }
}
