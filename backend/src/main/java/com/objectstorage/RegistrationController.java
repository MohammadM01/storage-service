package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.EmailVerificationProperties;
import com.objectstorage.identity.IpAddressMasker;
import com.objectstorage.identity.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Public user registration REST endpoint ({@code POST /api/v1/auth/register}).
 *
 * When {@code app.email-verification.required=true} (default):
 * - Email-first flow: no usable password is ever accepted or stored prior to mailbox ownership.
 * - Returns neutral {@code 202 Accepted} for new, existing-unverified (re-issued), and
 *   existing-verified (untouched) email addresses to prevent account enumeration and takeover.
 *
 * When {@code app.email-verification.required=false} (isolated legacy test profiles only):
 * - Preserves direct {@code 201 Created} password registration compatibility.
 */
@RestController
@RequestMapping("/api/v1/auth")
class RegistrationController {

    static final int REGISTER_MAX_ATTEMPTS_PER_WINDOW = 10;
    static final Duration REGISTER_WINDOW = Duration.ofMinutes(15);
    static final long DEFAULT_MAX_PENDING_ACCOUNTS = 500L;
    private static final String NEUTRAL_PENDING_MESSAGE =
            "If this email address is eligible for registration, we have sent a link to verify your email and set your password.";

    private final RegistrationService registrationService;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;
    private final AuthService authService;
    private final boolean registrationEnabled;
    private final boolean approvalRequired;
    private final boolean emailVerificationRequired;
    private final long maxPendingAccounts;

    RegistrationController(RegistrationService registrationService, RateLimiter rateLimiter) {
        this(registrationService, rateLimiter, null, null, null, true, false, DEFAULT_MAX_PENDING_ACCOUNTS);
    }

    @Autowired
    RegistrationController(RegistrationService registrationService,
                           RateLimiter rateLimiter,
                           IpAddressMasker ipAddressMasker,
                           AuthService authService,
                           EmailVerificationProperties emailVerificationProperties,
                           @Value("${app.registration.enabled:true}") boolean registrationEnabled,
                           @Value("${app.registration.approval-required:false}") boolean approvalRequired,
                           @Value("${app.registration.max-pending-accounts:500}") long maxPendingAccounts) {
        this.registrationService = Objects.requireNonNull(
                registrationService, "registrationService must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.ipAddressMasker = ipAddressMasker;
        this.authService = authService;
        this.registrationEnabled = registrationEnabled;
        this.approvalRequired = approvalRequired;
        this.emailVerificationRequired =
                emailVerificationProperties != null && emailVerificationProperties.isRequired();
        if (maxPendingAccounts <= 0L) {
            throw new IllegalArgumentException("app.registration.max-pending-accounts must be positive");
        }
        this.maxPendingAccounts = maxPendingAccounts;
    }

    record RegisterRequest(
            @NotBlank(message = "Email is required.")
            @Email(message = "Must be a valid email address.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            // Optional in email-first mode (strictly ignored when emailVerificationRequired=true).
            // Required only in legacy non-verification test profiles.
            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String password
    ) {
        public RegisterRequest {
            if (email != null) {
                email = email.trim().toLowerCase(Locale.ROOT);
            }
        }

        @Override
        public String toString() {
            return "RegisterRequest{email='[REDACTED]', password=[REDACTED]}";
        }
    }

    record RegisterResponse(
            UUID userId,
            String email,
            String accountStatus,
            String approvalStatus,
            boolean emailVerified,
            boolean verificationEmailSent,
            Instant createdAt,
            String message
    ) {
    }

    @PostMapping("/register")
    ResponseEntity<RegisterResponse> register(@Valid @RequestBody RegisterRequest request,
                                              HttpServletRequest httpRequest) {
        if (!registrationEnabled) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "registration-disabled",
                    "Registration Disabled",
                    "Public registration is disabled in this environment.",
                    "REGISTRATION_DISABLED");
        }
        String clientIp = ipAddressMasker != null
                ? ipAddressMasker.resolveEffectiveIp(httpRequest)
                : httpRequest.getRemoteAddr();
        String rateKey = "register:ip:" + clientIp;
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                rateKey, REGISTER_MAX_ATTEMPTS_PER_WINDOW, REGISTER_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        if (approvalRequired && authService != null && authService.countPendingApprovals() >= maxPendingAccounts) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "registration-queue-full",
                    "Registration Temporarily Paused",
                    "The pending registration queue is currently full. Please try again later.",
                    "REGISTRATION_QUEUE_FULL");
        }

        if (emailVerificationRequired) {
            // Never accept or store a caller-supplied password prior to mailbox ownership proof.
            RegistrationResult result = registrationService.registerPendingVerification(request.email());
            boolean showEmailSent = result.userId() != null ? result.verificationEmailSent() : true;
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(new RegisterResponse(
                            null,
                            request.email(),
                            null,
                            null,
                            false,
                            showEmailSent,
                            null,
                            NEUTRAL_PENDING_MESSAGE));
        }

        // Legacy compatibility path strictly when app.email-verification.required=false (test profiles).
        if (request.password() == null || request.password().length() < 12) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "validation-failed",
                    "Validation Failed",
                    "Password must be between 12 and 128 characters.",
                    "VALIDATION_FAILED");
        }

        RegistrationResult result = registrationService.register(
                new RegistrationRequest(request.email(), request.password()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new RegisterResponse(
                        result.userId(),
                        result.email(),
                        result.accountStatus(),
                        result.approvalStatus(),
                        result.emailVerified(),
                        result.verificationEmailSent(),
                        result.createdAt(),
                        null));
    }
}
