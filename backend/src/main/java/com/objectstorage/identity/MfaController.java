package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import com.objectstorage.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * TOTP Two-Factor Authentication REST endpoints under {@code /api/v1/auth/mfa/**}.
 * Never logs OTPs, secrets, QR payloads, passwords, or recovery codes.
 */
@RestController
@RequestMapping("/api/v1/auth/mfa")
class MfaController {

    private final MfaService mfaService;
    private final AuthService authService;
    private final UserSessionService userSessionService;
    private final IpAddressMasker ipAddressMasker;
    private final SecurityContextRepository securityContextRepository;
    private final SessionAuthenticationStrategy sessionAuthenticationStrategy;
    private final RateLimiter rateLimiter;
    private final ProblemDetailFactory problemDetailFactory;
    private final Clock clock;

    MfaController(MfaService mfaService,
                  AuthService authService,
                  UserSessionService userSessionService,
                  IpAddressMasker ipAddressMasker,
                  SecurityContextRepository securityContextRepository,
                  SessionAuthenticationStrategy sessionAuthenticationStrategy,
                  RateLimiter rateLimiter,
                  ProblemDetailFactory problemDetailFactory,
                  Clock clock) {
        this.mfaService = Objects.requireNonNull(mfaService);
        this.authService = Objects.requireNonNull(authService);
        this.userSessionService = Objects.requireNonNull(userSessionService);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.securityContextRepository = Objects.requireNonNull(securityContextRepository);
        this.sessionAuthenticationStrategy = Objects.requireNonNull(sessionAuthenticationStrategy);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.problemDetailFactory = Objects.requireNonNull(problemDetailFactory);
        this.clock = Objects.requireNonNull(clock);
    }

    record PasswordConfirmRequest(@NotBlank @Size(max = 128) String password) {
        @Override public String toString() { return "PasswordConfirmRequest{password=[REDACTED]}"; }
    }

    record OtpRequest(@NotBlank @Size(max = 12) String otpCode) {
        @Override public String toString() { return "OtpRequest{otpCode=[REDACTED]}"; }
    }

    record RegenerateRequest(@NotBlank @Size(max = 128) String password,
                             @NotBlank @Size(max = 12) String otpCode) {
        @Override public String toString() { return "RegenerateRequest{password=[REDACTED], otpCode=[REDACTED]}"; }
    }

    record DisableRequest(@NotBlank @Size(max = 128) String password,
                          @Size(max = 12) String otpCode,
                          @Size(max = 32) String recoveryCode) {
        @Override public String toString() { return "DisableRequest{password=[REDACTED], secondFactor=[REDACTED]}"; }
    }

    record ChallengeVerifyRequest(@NotNull UUID challengeId,
                                  @Size(max = 12) String otpCode,
                                  @Size(max = 32) String recoveryCode) {
        @Override public String toString() { return "ChallengeVerifyRequest{challengeId=" + challengeId + ", code=[REDACTED]}"; }
    }

    @GetMapping("/status")
    ResponseEntity<MfaService.MfaStatusDto> status(@AuthenticationPrincipal AuthenticatedUser user) {
        return ResponseEntity.ok(mfaService.getStatus(user.userId()));
    }

    @PostMapping("/enroll/start")
    ResponseEntity<MfaService.EnrollmentStartDto> startEnrollment(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody PasswordConfirmRequest body) {
        enforceRate("mfa:enroll:" + user.userId(), 10, Duration.ofMinutes(15));
        return ResponseEntity.ok(mfaService.startEnrollment(user.userId(), body.password()));
    }

    @PostMapping("/enroll/confirm")
    ResponseEntity<MfaService.RecoveryCodesDto> confirmEnrollment(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody OtpRequest body,
            HttpServletRequest request) {
        enforceRate("mfa:enroll-confirm:" + user.userId(), 10, Duration.ofMinutes(15));
        String sessionId = request.getSession(false) != null ? request.getSession(false).getId() : null;
        return ResponseEntity.ok(mfaService.confirmEnrollment(user.userId(), body.otpCode(), sessionId));
    }

    @PostMapping("/recovery-codes/regenerate")
    ResponseEntity<MfaService.RecoveryCodesDto> regenerate(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody RegenerateRequest body,
            HttpServletRequest request) {
        enforceRate("mfa:regen:" + user.userId(), 5, Duration.ofMinutes(15));
        String sessionId = request.getSession(false) != null ? request.getSession(false).getId() : null;
        return ResponseEntity.ok(
                mfaService.regenerateRecoveryCodes(user.userId(), body.password(), body.otpCode(), sessionId));
    }

    @PostMapping("/disable")
    ResponseEntity<Void> disable(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody DisableRequest body,
            HttpServletRequest request) {
        enforceRate("mfa:disable:" + user.userId(), 5, Duration.ofMinutes(15));
        String sessionId = request.getSession(false) != null ? request.getSession(false).getId() : null;
        mfaService.disableMfa(user.userId(), body.password(), body.otpCode(), body.recoveryCode(), sessionId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/verify")
    ResponseEntity<?> verifyChallenge(@Valid @RequestBody ChallengeVerifyRequest body,
                                      HttpServletRequest httpRequest,
                                      HttpServletResponse httpResponse) throws Exception {
        enforceRate("mfa:verify:ip:" + ipAddressMasker.resolveEffectiveIp(httpRequest), 20, Duration.ofMinutes(15));
        HttpSession existingSession = httpRequest.getSession(false);
        if (existingSession == null) {
            problemDetailFactory.writeResponse(
                    httpRequest, httpResponse, HttpStatus.UNAUTHORIZED,
                    "invalid-mfa-challenge", "Challenge Expired or Invalid",
                    "Your sign-in verification challenge expired. Please sign in again.",
                    "INVALID_MFA_CHALLENGE");
            return null;
        }

        UUID userId = mfaService.verifyLoginChallenge(
                body.challengeId(), existingSession.getId(), body.otpCode(), body.recoveryCode());

        // Re-check live account state (suspension/rejection/verification/approval) before creating session.
        var summaryOpt = authService.findSessionUserSummary(userId);
        if (summaryOpt.isEmpty()) {
            problemDetailFactory.writeResponse(
                    httpRequest, httpResponse, HttpStatus.UNAUTHORIZED,
                    "unauthorized", "Unauthorized",
                    "Your account is no longer eligible to sign in.", "UNAUTHORIZED");
            return null;
        }
        RegisteredUser u = summaryOpt.get();
        if ("REJECTED".equals(u.approvalStatus())) {
            problemDetailFactory.writeResponse(
                    httpRequest, httpResponse, HttpStatus.FORBIDDEN,
                    "account-rejected", "Access Denied",
                    "Your registration request was not approved by an administrator.",
                    "ACCOUNT_REJECTED");
            return null;
        }
        if ("SUSPENDED".equals(u.approvalStatus())) {
            problemDetailFactory.writeResponse(
                    httpRequest, httpResponse, HttpStatus.FORBIDDEN,
                    "account-suspended", "Account Suspended",
                    "Your account has been suspended by an administrator. Access is currently restricted.",
                    "ACCOUNT_SUSPENDED");
            return null;
        }
        UserRole role = UserRole.valueOf(u.role());
        AuthenticatedUser safePrincipal = new AuthenticatedUser(u.userId(), u.email(), role);
        Authentication sessionAuth = UsernamePasswordAuthenticationToken.authenticated(
                safePrincipal, null, safePrincipal.getAuthorities());

        // Rotate session ID and invalidate pre-auth CSRF token after full MFA authentication.
        sessionAuthenticationStrategy.onAuthentication(sessionAuth, httpRequest, httpResponse);

        HttpSession newSession = httpRequest.getSession(true);
        Instant absoluteExpiresAt = clock.instant().plus(AuthController.ABSOLUTE_SESSION_LIFETIME);
        newSession.setAttribute(SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR, absoluteExpiresAt);
        UserSessionService.AuthMethod authMethod = body.recoveryCode() != null && !body.recoveryCode().isBlank()
                ? UserSessionService.AuthMethod.MFA_RECOVERY_CODE
                : UserSessionService.AuthMethod.MFA_TOTP;
        UUID publicSessionId = userSessionService.registerAuthenticatedSession(
                u.userId(),
                u.email(),
                newSession.getId(),
                authMethod,
                absoluteExpiresAt,
                httpRequest.getHeader("User-Agent"),
                ipAddressMasker.resolveAndMask(httpRequest));
        newSession.setAttribute(UserSessionService.PUBLIC_SESSION_ID_ATTR, publicSessionId);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(sessionAuth);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);

        return ResponseEntity.ok(new AuthController.LoginResponse(
                u.userId(), u.email(), u.accountStatus(), u.approvalStatus(),
                u.role(), u.emailVerified(), u.emailVerifiedAt(), u.createdAt(), false, null, null));
    }

    private void enforceRate(String key, int max, Duration window) {
        RateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(key, max, window);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }
}
