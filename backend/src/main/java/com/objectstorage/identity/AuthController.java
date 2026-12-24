package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import com.objectstorage.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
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
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-side session authentication REST endpoints:
 * - {@code POST /api/v1/auth/login} (CSRF-protected, rate-limited 5 failed attempts / 15 min)
 * - {@code POST /api/v1/auth/logout} (CSRF-protected, invalidates DB session & clears cookie)
 * - {@code GET /api/v1/auth/me} (authenticated safe user summary)
 */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    static final int LOGIN_MAX_FAILURES_PER_WINDOW = 5;
    static final Duration LOGIN_WINDOW = Duration.ofMinutes(15);
    static final Duration ABSOLUTE_SESSION_LIFETIME = Duration.ofDays(7);

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final SessionAuthenticationStrategy sessionAuthenticationStrategy;
    private final AuthService authService;
    private final MfaService mfaService;
    private final UserSessionService userSessionService;
    private final IpAddressMasker ipAddressMasker;
    private final RateLimiter rateLimiter;
    private final Clock clock;
    private final ProblemDetailFactory problemDetailFactory;
    private final String sessionCookieName;
    private final boolean sessionCookieSecure;
    private final String sessionCookiePath;
    private final String sessionCookieSameSite;

    AuthController(AuthenticationManager authenticationManager,
                   SecurityContextRepository securityContextRepository,
                   SessionAuthenticationStrategy sessionAuthenticationStrategy,
                   AuthService authService,
                   MfaService mfaService,
                   UserSessionService userSessionService,
                   IpAddressMasker ipAddressMasker,
                   RateLimiter rateLimiter,
                   Clock clock,
                   ProblemDetailFactory problemDetailFactory,
                   @Value("${server.servlet.session.cookie.name:SESSION}") String sessionCookieName,
                   @Value("${server.servlet.session.cookie.secure:true}") boolean sessionCookieSecure,
                   @Value("${server.servlet.session.cookie.path:/}") String sessionCookiePath,
                   @Value("${server.servlet.session.cookie.same-site:lax}") String sessionCookieSameSite) {
        this.authenticationManager = Objects.requireNonNull(authenticationManager);
        this.securityContextRepository = Objects.requireNonNull(securityContextRepository);
        this.sessionAuthenticationStrategy = Objects.requireNonNull(sessionAuthenticationStrategy);
        this.authService = Objects.requireNonNull(authService);
        this.mfaService = Objects.requireNonNull(mfaService);
        this.userSessionService = Objects.requireNonNull(userSessionService);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.clock = Objects.requireNonNull(clock);
        this.problemDetailFactory = Objects.requireNonNull(problemDetailFactory);
        this.sessionCookieName = sessionCookieName;
        this.sessionCookieSecure = sessionCookieSecure;
        this.sessionCookiePath = sessionCookiePath;
        this.sessionCookieSameSite = normalizeSameSite(sessionCookieSameSite);
    }

    record LoginRequest(
            @NotBlank(message = "Email is required.")
            @Email(message = "Must be a valid email address.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @NotNull(message = "Password is required.")
            @Size(min = 1, max = 128, message = "Password must not exceed 128 characters.")
            String password
    ) {
        public LoginRequest {
            if (email != null) {
                email = email.trim().toLowerCase(Locale.ROOT);
            }
            // Password is intentionally preserved verbatim (never trimmed or lowercased).
        }

        @Override
        public String toString() {
            return "LoginRequest{email='[REDACTED]', password=[REDACTED]}";
        }
    }

    record LoginResponse(UUID userId,
                         String email,
                         String accountStatus,
                         String approvalStatus,
                         String role,
                         boolean emailVerified,
                         Instant emailVerifiedAt,
                         Instant createdAt,
                         boolean mfaRequired,
                         UUID challengeId,
                         Instant challengeExpiresAt) {
    }

    record CurrentUserResponse(UUID userId,
                               String email,
                               String accountStatus,
                               String approvalStatus,
                               String role,
                               boolean emailVerified,
                               Instant emailVerifiedAt,
                               Instant createdAt) {
    }

    @PostMapping("/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest request,
                            HttpServletRequest httpRequest,
                            HttpServletResponse httpResponse) throws Exception {
        String clientIp = ipAddressMasker.resolveEffectiveIp(httpRequest);
        String ipKey = "login:fail:ip:" + clientIp;
        String emailKey = "login:fail:email:" + request.email();

        // Atomically reserve admission permits BEFORE Argon2id hashing so simultaneous requests
        // cannot bypass the 5-attempt window via a check-then-act race (zero lock held during hashing).
        RateLimiter.Permit ipPermit =
                rateLimiter.tryAcquire(ipKey, LOGIN_MAX_FAILURES_PER_WINDOW, LOGIN_WINDOW);
        if (!ipPermit.allowed()) {
            throw new RateLimitExceededException(ipPermit.retryAfterSeconds());
        }
        RateLimiter.Permit emailPermit =
                rateLimiter.tryAcquire(emailKey, LOGIN_MAX_FAILURES_PER_WINDOW, LOGIN_WINDOW);
        if (!emailPermit.allowed()) {
            rateLimiter.release(ipPermit);
            throw new RateLimitExceededException(emailPermit.retryAfterSeconds());
        }

        String maskedIp = ipAddressMasker.resolveAndMask(httpRequest);
        String userAgent = httpRequest.getHeader("User-Agent");
        Authentication authenticated;
        try {
            authenticated = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(request.email(), request.password()));
        } catch (AuthenticationException ex) {
            rateLimiter.completeFailure(ipPermit);
            rateLimiter.completeFailure(emailPermit);
            userSessionService.recordFailedLogin(request.email(), userAgent, maskedIp, "INVALID_CREDENTIALS");
            problemDetailFactory.writeResponse(
                    httpRequest,
                    httpResponse,
                    HttpStatus.UNAUTHORIZED,
                    "invalid-credentials",
                    "Authentication Failed",
                    "Invalid email or password.",
                    "INVALID_CREDENTIALS");
            return null;
        } catch (RuntimeException ex) {
            // Release permits without counting infrastructure failures as wrong credentials.
            rateLimiter.release(ipPermit);
            rateLimiter.release(emailPermit);
            throw ex;
        }

        rateLimiter.completeSuccess(ipPermit, false);
        rateLimiter.completeSuccess(emailPermit, true);

        DatabaseUserDetailsService.DatabaseUserDetails details =
                (DatabaseUserDetailsService.DatabaseUserDetails) authenticated.getPrincipal();

        // Only reveal approval/suspension state strictly AFTER successful Argon2id credential verification.
        if (details.approvalStatus() == ApprovalStatus.REJECTED) {
            userSessionService.recordFailedLoginForUser(details.userId(), userAgent, maskedIp, "ACCOUNT_REJECTED");
            problemDetailFactory.writeResponse(
                    httpRequest,
                    httpResponse,
                    HttpStatus.FORBIDDEN,
                    "account-rejected",
                    "Access Denied",
                    "Your registration request was not approved by an administrator.",
                    "ACCOUNT_REJECTED");
            return null;
        }
        if (details.approvalStatus() == ApprovalStatus.SUSPENDED) {
            userSessionService.recordFailedLoginForUser(details.userId(), userAgent, maskedIp, "ACCOUNT_SUSPENDED");
            problemDetailFactory.writeResponse(
                    httpRequest,
                    httpResponse,
                    HttpStatus.FORBIDDEN,
                    "account-suspended",
                    "Account Suspended",
                    "Your account has been suspended by an administrator. Access is currently restricted.",
                    "ACCOUNT_SUSPENDED");
            return null;
        }

        // MFA gate: password alone NEVER creates an authenticated session for MFA-enabled accounts.
        if (mfaService.isMfaEnabled(details.userId())) {
            RateLimiter.RateLimitDecision challengeDecision = rateLimiter.tryConsume(
                    "mfa:challenge:user:" + details.userId(), 10, LOGIN_WINDOW);
            if (!challengeDecision.allowed()) {
                throw new RateLimitExceededException(challengeDecision.retryAfterSeconds());
            }
            httpRequest.getSession(true);
            String challengeSessionId = httpRequest.changeSessionId();
            MfaService.ChallengeDto challenge = mfaService.createLoginChallenge(
                    details.userId(), challengeSessionId);
            return ResponseEntity.ok(new LoginResponse(
                    null, null, null, null, null, false, null, null,
                    true, challenge.challengeId(), challenge.expiresAt()));
        }

        // Store only the minimal safe principal with null credentials inside Spring Session JDBC.
        AuthenticatedUser safePrincipal = new AuthenticatedUser(details.userId(), details.email(), details.role());
        Authentication sessionAuth = UsernamePasswordAuthenticationToken.authenticated(
                safePrincipal, null, safePrincipal.getAuthorities());

        // Rotate session ID (session fixation guard) and invalidate pre-login CSRF token.
        sessionAuthenticationStrategy.onAuthentication(sessionAuth, httpRequest, httpResponse);

        HttpSession session = httpRequest.getSession(true);
        Instant absoluteExpiresAt = clock.instant().plus(ABSOLUTE_SESSION_LIFETIME);
        session.setAttribute(SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR, absoluteExpiresAt);
        UUID publicSessionId = userSessionService.registerAuthenticatedSession(
                details.userId(),
                details.email(),
                session.getId(),
                UserSessionService.AuthMethod.PASSWORD,
                absoluteExpiresAt,
                userAgent,
                maskedIp);
        session.setAttribute(UserSessionService.PUBLIC_SESSION_ID_ATTR, publicSessionId);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(sessionAuth);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);

        return ResponseEntity.ok(new LoginResponse(
                details.userId(),
                details.email(),
                AccountStatus.ACTIVE.name(),
                details.approvalStatus().name(),
                details.role().name(),
                details.emailVerified(),
                details.emailVerifiedAt(),
                details.createdAt(),
                false, null, null));
    }

    @GetMapping("/me")
    ResponseEntity<?> me(@AuthenticationPrincipal AuthenticatedUser principal,
                         HttpServletRequest httpRequest,
                         HttpServletResponse httpResponse) throws Exception {
        if (principal == null) {
            problemDetailFactory.writeResponse(
                    httpRequest,
                    httpResponse,
                    HttpStatus.UNAUTHORIZED,
                    "unauthorized",
                    "Unauthorized",
                    "Authentication is required.",
                    "UNAUTHORIZED");
            return null;
        }
        Object reqSummary = httpRequest.getAttribute(SessionValidationFilter.REQUEST_USER_SUMMARY_ATTR);
        if (reqSummary instanceof RegisteredUser u && principal.userId().equals(u.userId())
                && AccountStatus.ACTIVE.name().equals(u.accountStatus())
                && (ApprovalStatus.APPROVED.name().equals(u.approvalStatus())
                        || ApprovalStatus.PENDING_APPROVAL.name().equals(u.approvalStatus()))) {
            return ResponseEntity.ok(new CurrentUserResponse(
                    u.userId(), u.email(), u.accountStatus(), u.approvalStatus(),
                    u.role(), u.emailVerified(), u.emailVerifiedAt(), u.createdAt()));
        }
        var summary = authService.findSessionUserSummary(principal.userId());
        if (summary.isEmpty()) {
            SecurityContextHolder.clearContext();
            HttpSession session = httpRequest.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            problemDetailFactory.writeResponse(
                    httpRequest,
                    httpResponse,
                    HttpStatus.UNAUTHORIZED,
                    "unauthorized",
                    "Unauthorized",
                    "Your session is no longer valid. Please sign in again.",
                    "UNAUTHORIZED");
            return null;
        }
        RegisteredUser u = summary.get();
        return ResponseEntity.ok(new CurrentUserResponse(
                u.userId(), u.email(), u.accountStatus(), u.approvalStatus(),
                u.role(), u.emailVerified(), u.emailVerifiedAt(), u.createdAt()));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(Authentication authentication,
                                HttpServletRequest httpRequest,
                                HttpServletResponse httpResponse) {
        HttpSession existingSession = httpRequest.getSession(false);
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedUser user
                && existingSession != null) {
            userSessionService.recordLogout(
                    user.userId(),
                    existingSession.getId(),
                    httpRequest.getHeader("User-Agent"),
                    ipAddressMasker.resolveAndMask(httpRequest));
        }
        SecurityContextLogoutHandler logoutHandler = new SecurityContextLogoutHandler();
        logoutHandler.setInvalidateHttpSession(true);
        logoutHandler.setClearAuthentication(true);
        logoutHandler.logout(httpRequest, httpResponse, authentication);

        ResponseCookie cleared = ResponseCookie.from(sessionCookieName, "")
                .httpOnly(true)
                .secure(sessionCookieSecure)
                .sameSite(sessionCookieSameSite)
                .path(sessionCookiePath)
                .maxAge(0)
                .build();
        httpResponse.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
        return ResponseEntity.noContent().build();
    }

    private static String normalizeSameSite(String sameSite) {
        if (sameSite == null) {
            return "Lax";
        }
        return switch (sameSite.toLowerCase(Locale.ROOT)) {
            case "strict" -> "Strict";
            case "none" -> "None";
            default -> "Lax";
        };
    }
}
