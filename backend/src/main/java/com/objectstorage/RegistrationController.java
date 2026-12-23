package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.InMemoryRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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
 * Uses explicit public DTOs (never binds {@link RegistrationCommand}, {@code EncodedPassword},
 * role, approval state, or quota), applies bounded IP rate limiting, pending-account queue cap,
 * and Bean Validation BEFORE Argon2id hashing, and does NOT automatically authenticate the caller.
 */
@RestController
@RequestMapping("/api/v1/auth")
class RegistrationController {

    static final int REGISTER_MAX_ATTEMPTS_PER_WINDOW = 10;
    static final Duration REGISTER_WINDOW = Duration.ofMinutes(15);
    static final long DEFAULT_MAX_PENDING_ACCOUNTS = 500L;

    private final RegistrationService registrationService;
    private final InMemoryRateLimiter rateLimiter;
    private final AuthService authService;
    private final boolean registrationEnabled;
    private final boolean approvalRequired;
    private final long maxPendingAccounts;

    RegistrationController(RegistrationService registrationService, InMemoryRateLimiter rateLimiter) {
        this(registrationService, rateLimiter, null, true, false, DEFAULT_MAX_PENDING_ACCOUNTS);
    }

    @Autowired
    RegistrationController(RegistrationService registrationService,
                           InMemoryRateLimiter rateLimiter,
                           AuthService authService,
                           @Value("${app.registration.enabled:true}") boolean registrationEnabled,
                           @Value("${app.registration.approval-required:false}") boolean approvalRequired,
                           @Value("${app.registration.max-pending-accounts:500}") long maxPendingAccounts) {
        this.registrationService = Objects.requireNonNull(
                registrationService, "registrationService must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.authService = authService;
        this.registrationEnabled = registrationEnabled;
        this.approvalRequired = approvalRequired;
        if (maxPendingAccounts <= 0L) {
            throw new IllegalArgumentException("app.registration.max-pending-accounts must be positive");
        }
        this.maxPendingAccounts = maxPendingAccounts;
    }

    /**
     * Conservative password policy (NIST SP 800-63B / OWASP aligned for password-only accounts):
     * 12..128 characters, preserving Unicode and leading/trailing spaces verbatim.
     */
    record RegisterRequest(
            @NotBlank(message = "Email is required.")
            @Email(message = "Must be a valid email address.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @NotNull(message = "Password is required.")
            @Size(min = 12, max = 128, message = "Password must be between 12 and 128 characters.")
            String password
    ) {
        public RegisterRequest {
            if (email != null) {
                email = email.trim().toLowerCase(Locale.ROOT);
            }
            // Password is intentionally preserved verbatim (never trimmed or lowercased).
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
            Instant createdAt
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
        // Use remoteAddr directly — never blindly trust client-supplied X-Forwarded-For headers.
        String rateKey = "register:ip:" + httpRequest.getRemoteAddr();
        InMemoryRateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(
                rateKey, REGISTER_MAX_ATTEMPTS_PER_WINDOW, REGISTER_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        // Prevent unbounded pending-account creation when administrator approval mode is enabled.
        if (approvalRequired && authService != null && authService.countPendingApprovals() >= maxPendingAccounts) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "registration-queue-full",
                    "Registration Temporarily Paused",
                    "The pending registration queue is currently full. Please try again later.",
                    "REGISTRATION_QUEUE_FULL");
        }

        RegistrationResult result = registrationService.register(
                new RegistrationRequest(request.email(), request.password()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new RegisterResponse(
                        result.userId(),
                        result.email(),
                        result.accountStatus(),
                        result.approvalStatus(),
                        result.createdAt()));
    }
}
