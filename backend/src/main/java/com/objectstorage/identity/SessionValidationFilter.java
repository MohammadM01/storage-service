package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Enforces two server-side session invariants on every authenticated request:
 * 1. Independent 7-day absolute session lifetime (anchored to login, never extended by activity).
 * 2. Live account status check so disabling/purging a user immediately invalidates existing sessions.
 */
class SessionValidationFilter extends OncePerRequestFilter {

    static final String ABSOLUTE_EXPIRES_AT_ATTR = "objectstorage.session.absoluteExpiresAt";
    static final String REQUEST_USER_STATE_ATTR = "objectstorage.request.sessionUserState";
    static final String REQUEST_USER_STATE_OWNER_ATTR = "objectstorage.request.sessionUserStateOwner";
    static final String REQUEST_USER_SUMMARY_ATTR = "objectstorage.request.userSummary";

    private final AuthService authService;
    private final UserSessionService userSessionService;
    private final IpAddressMasker ipAddressMasker;
    private final Clock clock;
    private final ProblemDetailFactory problemDetailFactory;
    private final boolean emailVerificationRequired;

    SessionValidationFilter(AuthService authService,
                            Clock clock,
                            ProblemDetailFactory problemDetailFactory) {
        this(authService, null, null, clock, problemDetailFactory, false);
    }

    SessionValidationFilter(AuthService authService,
                            UserSessionService userSessionService,
                            IpAddressMasker ipAddressMasker,
                            Clock clock,
                            ProblemDetailFactory problemDetailFactory,
                            boolean emailVerificationRequired) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.userSessionService = userSessionService;
        this.ipAddressMasker = ipAddressMasker;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.problemDetailFactory = Objects.requireNonNull(
                problemDetailFactory, "problemDetailFactory must not be null");
        this.emailVerificationRequired = emailVerificationRequired;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedUser user) {
            HttpSession session = request.getSession(false);
            if (isAbsoluteExpired(session)) {
                if (userSessionService != null && session != null) {
                    java.util.UUID pubId = session.getAttribute(UserSessionService.PUBLIC_SESSION_ID_ATTR) instanceof java.util.UUID u ? u : null;
                    String maskedIp = ipAddressMasker != null ? ipAddressMasker.resolveAndMask(request) : "unknown";
                    userSessionService.recordSessionExpired(user.userId(), pubId, session.getId(), request.getHeader("User-Agent"), maskedIp);
                }
                invalidateAndClear(session);
                if (!isPublicAuthEntry(request)) {
                    problemDetailFactory.writeResponse(
                            request,
                            response,
                            HttpStatus.UNAUTHORIZED,
                            "session-expired",
                            "Session Expired",
                            "Your session has expired. Please sign in again.",
                            "SESSION_EXPIRED");
                    return;
                }
            } else {
                // Combined single-round-trip revocation + live account-state check (strictly per-request).
                SessionUserState state;
                if (userSessionService != null && session != null) {
                    java.util.UUID pubId = session.getAttribute(UserSessionService.PUBLIC_SESSION_ID_ATTR) instanceof java.util.UUID u ? u : null;
                    var snapshot = userSessionService.validateAndTouchWithUserState(user.userId(), pubId, session.getId());
                    if (!snapshot.allowed()) {
                        invalidateAndClear(session);
                        if (!isPublicAuthEntry(request)) {
                            problemDetailFactory.writeResponse(
                                    request,
                                    response,
                                    HttpStatus.UNAUTHORIZED,
                                    "session-revoked",
                                    "Session Revoked",
                                    "This device session has been signed out. Please sign in again.",
                                    "SESSION_REVOKED");
                            return;
                        }
                        state = null;
                    } else {
                        state = snapshot.userState();
                        if (snapshot.userSummary() != null) {
                            request.setAttribute(REQUEST_USER_SUMMARY_ATTR, snapshot.userSummary());
                        }
                    }
                } else {
                    state = authService.findSessionUserState(user.userId()).orElse(null);
                }

                if (state == null) {
                    invalidateAndClear(session);
                    if (!isPublicAuthEntry(request)) {
                        problemDetailFactory.writeResponse(
                                request,
                                response,
                                HttpStatus.UNAUTHORIZED,
                                "unauthorized",
                                "Unauthorized",
                                "Your session is no longer valid. Please sign in again.",
                                "UNAUTHORIZED");
                        return;
                    }
                } else {
                    request.setAttribute(REQUEST_USER_STATE_OWNER_ATTR, user.userId());
                    request.setAttribute(REQUEST_USER_STATE_ATTR, state);
                    if (state.accountStatus() != AccountStatus.ACTIVE || state.role() != user.role()) {
                        invalidateAndClear(session);
                        if (!isPublicAuthEntry(request)) {
                            problemDetailFactory.writeResponse(
                                    request,
                                    response,
                                    HttpStatus.UNAUTHORIZED,
                                    "unauthorized",
                                    "Unauthorized",
                                    "Your session is no longer valid. Please sign in again.",
                                    "UNAUTHORIZED");
                            return;
                        }
                    } else if (state.approvalStatus() == ApprovalStatus.SUSPENDED) {
                        invalidateAndClear(session);
                        if (!isPublicAuthEntry(request)) {
                            problemDetailFactory.writeResponse(
                                    request,
                                    response,
                                    HttpStatus.UNAUTHORIZED,
                                    "account-suspended",
                                    "Account Suspended",
                                    "Your account has been suspended by an administrator. Access is currently restricted.",
                                    "ACCOUNT_SUSPENDED");
                            return;
                        }
                    } else if (state.approvalStatus() == ApprovalStatus.REJECTED) {
                        invalidateAndClear(session);
                        if (!isPublicAuthEntry(request)) {
                            problemDetailFactory.writeResponse(
                                    request,
                                    response,
                                    HttpStatus.UNAUTHORIZED,
                                    "account-rejected",
                                    "Access Denied",
                                    "Your registration request was not approved by an administrator.",
                                    "ACCOUNT_REJECTED");
                            return;
                        }
                    } else if (emailVerificationRequired
                            && !state.emailVerified()
                            && !isAllowedForUnverifiedUser(request)) {
                        problemDetailFactory.writeResponse(
                                request,
                                response,
                                HttpStatus.FORBIDDEN,
                                "email-not-verified",
                                "Email Verification Required",
                                "Please verify your email address before accessing OBSTRIX.",
                                "EMAIL_NOT_VERIFIED");
                        return;
                    } else if (state.approvalStatus() == ApprovalStatus.PENDING_APPROVAL
                            && !isAllowedForPendingUser(request)) {
                        problemDetailFactory.writeResponse(
                                request,
                                response,
                                HttpStatus.FORBIDDEN,
                                "account-pending-approval",
                                "Account Pending Approval",
                                "Your account is under review. An administrator must approve your account before you can access OBSTRIX.",
                                "ACCOUNT_PENDING_APPROVAL");
                        return;
                    }
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    private static boolean isPublicAuthEntry(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "/api/v1/auth/csrf".equals(path)
                || "/api/v1/auth/login".equals(path)
                || "/api/v1/auth/register".equals(path)
                || "/api/v1/auth/email-verification/confirm".equals(path)
                || "/api/v1/auth/email-verification/resend".equals(path)
                || "/api/v1/auth/password-reset/request".equals(path)
                || "/api/v1/auth/password-reset/confirm".equals(path)
                || "/api/v1/auth/mfa/verify".equals(path)
                || "/actuator/health".equals(path);
    }

    private static boolean isAllowedForUnverifiedUser(HttpServletRequest request) {
        // Privileged /api/v1/admin/** and storage routes both require verified email.
        // Only minimal self-recovery, session inspection, CSRF, logout, and health stay open.
        return isAllowedForPendingUser(request);
    }

    private static boolean isAllowedForPendingUser(HttpServletRequest request) {
        String path = request.getRequestURI();
        String method = request.getMethod();
        return ("GET".equalsIgnoreCase(method) && "/api/v1/auth/me".equals(path))
                || ("GET".equalsIgnoreCase(method) && "/api/v1/auth/csrf".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/logout".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/login".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/email-verification/confirm".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/email-verification/resend".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/password-reset/request".equals(path))
                || ("POST".equalsIgnoreCase(method) && "/api/v1/auth/password-reset/confirm".equals(path))
                || ("GET".equalsIgnoreCase(method) && "/actuator/health".equals(path));
    }

    private boolean isAbsoluteExpired(HttpSession session) {
        if (session == null) {
            return true;
        }
        Object attr = session.getAttribute(ABSOLUTE_EXPIRES_AT_ATTR);
        if (!(attr instanceof Instant absoluteExpiresAt)) {
            return true;
        }
        return !clock.instant().isBefore(absoluteExpiresAt);
    }

    private static void invalidateAndClear(HttpSession session) {
        SecurityContextHolder.clearContext();
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException ignored) {
                // Session was already invalidated concurrently.
            }
        }
    }
}
