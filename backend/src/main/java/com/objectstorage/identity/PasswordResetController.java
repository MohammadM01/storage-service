package com.objectstorage.identity;

import com.objectstorage.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * Forgot-password and password-reset endpoints under {@code /api/v1/auth/password-reset/**}.
 * Both endpoints are CSRF-protected and IP rate-limited.
 */
@RestController
@RequestMapping("/api/v1/auth/password-reset")
class PasswordResetController {

    private final PasswordResetService resetService;
    private final PasswordResetProperties properties;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;

    PasswordResetController(PasswordResetService resetService,
                            PasswordResetProperties properties,
                            RateLimiter rateLimiter,
                            IpAddressMasker ipAddressMasker) {
        this.resetService = Objects.requireNonNull(resetService);
        this.properties = Objects.requireNonNull(properties);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
    }

    record ResetRequestDto(
            @NotBlank(message = "Email is required.")
            @Email(message = "Must be a valid email address.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email
    ) {
        public ResetRequestDto {
            if (email != null) {
                email = email.trim().toLowerCase(Locale.ROOT);
            }
        }

        @Override
        public String toString() {
            return "ResetRequestDto{email='[REDACTED]'}";
        }
    }

    record ResetConfirmDto(
            @NotBlank(message = "Reset token is required.")
            @Size(max = 256, message = "Invalid reset token.")
            String token,

            @NotBlank(message = "Password is required.")
            @Size(min = 12, max = 128, message = "Password must be between 12 and 128 characters.")
            String password
    ) {
        @Override
        public String toString() {
            return "ResetConfirmDto{token=[REDACTED], password=[REDACTED]}";
        }
    }

    record ResetRequestResponse(String message) {
    }

    record ResetConfirmResponse(boolean reset, String message) {
    }

    @PostMapping("/request")
    ResponseEntity<ResetRequestResponse> request(@Valid @RequestBody ResetRequestDto body,
                                                 HttpServletRequest httpRequest) {
        String ipKey = "pwd-reset:request:ip:" + ipAddressMasker.resolveEffectiveIp(httpRequest);
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                ipKey, properties.getRequestIpMaxPerHour(), Duration.ofHours(1));
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        PasswordResetService.RequestResult res = resetService.requestReset(body.email());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new ResetRequestResponse(res.message()));
    }

    @PostMapping("/confirm")
    ResponseEntity<ResetConfirmResponse> confirm(@Valid @RequestBody ResetConfirmDto body,
                                                 HttpServletRequest httpRequest) {
        String ipKey = "pwd-reset:confirm:ip:" + ipAddressMasker.resolveEffectiveIp(httpRequest);
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                ipKey, properties.getConfirmIpMaxPer15m(), Duration.ofMinutes(15));
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        PasswordResetService.ConfirmResult res = resetService.confirmReset(body.token(), body.password());
        return ResponseEntity.ok(new ResetConfirmResponse(res.reset(), res.message()));
    }
}
