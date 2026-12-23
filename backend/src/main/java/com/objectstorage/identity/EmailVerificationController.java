package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import com.objectstorage.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * Email ownership verification endpoints under {@code /api/v1/auth/email-verification/**}.
 *
 * - {@code POST /confirm}: CSRF-protected single-use token consumption (GET never mutates state).
 * - {@code POST /resend}: CSRF-protected resend with IP + account rate limits and enumeration safety.
 */
@RestController
@RequestMapping("/api/v1/auth/email-verification")
class EmailVerificationController {

    private final EmailVerificationService verificationService;
    private final EmailVerificationProperties properties;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;
    private final ProblemDetailFactory problemDetailFactory;

    EmailVerificationController(EmailVerificationService verificationService,
                                EmailVerificationProperties properties,
                                RateLimiter rateLimiter,
                                IpAddressMasker ipAddressMasker,
                                ProblemDetailFactory problemDetailFactory) {
        this.verificationService = Objects.requireNonNull(verificationService);
        this.properties = Objects.requireNonNull(properties);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.problemDetailFactory = Objects.requireNonNull(problemDetailFactory);
    }

    record ConfirmRequest(
            @NotBlank(message = "Verification token is required.")
            @Size(max = 256, message = "Invalid verification token.")
            String token,

            @NotBlank(message = "Password is required.")
            @Size(min = 12, max = 128, message = "Password must be between 12 and 128 characters.")
            String password
    ) {
        // Password intentionally preserved verbatim (never trimmed or lowercased).
        @Override
        public String toString() {
            return "ConfirmRequest{token=[REDACTED], password=[REDACTED]}";
        }
    }

    record ConfirmResponse(boolean verified, boolean alreadyVerified, String approvalStatus, String message) {
    }

    record ResendRequest(
            @Email(message = "Must be a valid email address.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email
    ) {
        public ResendRequest {
            if (email != null) {
                email = email.trim().toLowerCase(Locale.ROOT);
            }
        }

        @Override
        public String toString() {
            return "ResendRequest{email='[REDACTED]'}";
        }
    }

    record ResendResponse(boolean emailSent, boolean alreadyVerified, int cooldownSeconds, String message) {
    }

    @PostMapping("/confirm")
    ResponseEntity<ConfirmResponse> confirm(@Valid @RequestBody ConfirmRequest request,
                                            HttpServletRequest httpRequest) {
        String ipKey = "email-verify:confirm:ip:" + ipAddressMasker.resolveEffectiveIp(httpRequest);
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                ipKey, properties.getConfirmIpMaxPer15m(), Duration.ofMinutes(15));
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        EmailVerificationService.ConfirmResult result =
                verificationService.confirmTokenAndSetPassword(request.token(), request.password());
        String msg = "PENDING_APPROVAL".equals(result.approvalStatus())
                ? "Your email is verified and your password is set. Your account is now awaiting administrator approval."
                : "Your email is verified and your password is set. You can now sign in to OBSTRIX.";
        return ResponseEntity.ok(new ConfirmResponse(
                result.verified(), result.alreadyVerified(), result.approvalStatus(), msg));
    }

    @PostMapping("/resend")
    ResponseEntity<?> resend(@AuthenticationPrincipal AuthenticatedUser principal,
                             @Valid @RequestBody(required = false) ResendRequest body,
                             HttpServletRequest httpRequest,
                             HttpServletResponse httpResponse) throws Exception {
        String ipKey = "email-verify:resend:ip:" + ipAddressMasker.resolveEffectiveIp(httpRequest);
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                ipKey, properties.getResendIpMaxPerHour(), Duration.ofHours(1));
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        EmailVerificationService.ResendResult result;
        if (principal != null) {
            result = verificationService.resendForAuthenticatedUser(principal.userId());
        } else {
            String email = body != null ? body.email() : null;
            result = verificationService.resendForAnonymousEmail(email);
        }
        if (result.errorCode() != null) {
            httpResponse.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, result.cooldownSeconds())));
            String slug = "RESEND_COOLDOWN".equals(result.errorCode()) ? "resend-cooldown" : "resend-limit-exceeded";
            String title = "RESEND_COOLDOWN".equals(result.errorCode())
                    ? "Please Wait Before Resending" : "Hourly Limit Reached";
            problemDetailFactory.writeResponse(
                    httpRequest, httpResponse, HttpStatus.TOO_MANY_REQUESTS,
                    slug, title, result.message(), result.errorCode());
            return null;
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new ResendResponse(
                        result.emailSent(),
                        result.alreadyVerified(),
                        result.cooldownSeconds(),
                        result.message()));
    }
}
