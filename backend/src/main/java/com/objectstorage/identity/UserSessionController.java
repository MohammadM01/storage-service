package com.objectstorage.identity;

import com.objectstorage.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated device & session management REST endpoints under {@code /api/v1/auth/sessions/**}.
 * Never exposes raw Spring Session IDs, cookies, tokens, passwords, or OTPs.
 */
@RestController
@RequestMapping("/api/v1/auth/sessions")
class UserSessionController {

    private final UserSessionService sessionService;
    private final IpAddressMasker ipAddressMasker;
    private final InMemoryRateLimiter rateLimiter;
    private final String sessionCookieName;
    private final boolean sessionCookieSecure;
    private final String sessionCookiePath;
    private final String sessionCookieSameSite;

    UserSessionController(UserSessionService sessionService,
                          IpAddressMasker ipAddressMasker,
                          InMemoryRateLimiter rateLimiter,
                          @Value("${server.servlet.session.cookie.name:SESSION}") String sessionCookieName,
                          @Value("${server.servlet.session.cookie.secure:true}") boolean sessionCookieSecure,
                          @Value("${server.servlet.session.cookie.path:/}") String sessionCookiePath,
                          @Value("${server.servlet.session.cookie.same-site:lax}") String sessionCookieSameSite) {
        this.sessionService = Objects.requireNonNull(sessionService);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.sessionCookieName = sessionCookieName;
        this.sessionCookieSecure = sessionCookieSecure;
        this.sessionCookiePath = sessionCookiePath;
        this.sessionCookieSameSite = normalizeSameSite(sessionCookieSameSite);
    }

    record ReauthBulkRequest(@NotBlank @Size(max = 128) String password,
                             @Size(max = 12) String otpCode,
                             @Size(max = 32) String recoveryCode) {
        @Override
        public String toString() {
            return "ReauthBulkRequest{password=[REDACTED], secondFactor=[REDACTED]}";
        }
    }

    @GetMapping
    ResponseEntity<UserSessionService.ActiveSessionsDto> listSessions(
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String currentId = session != null ? session.getId() : null;
        return ResponseEntity.ok(sessionService.listActiveSessions(user.userId(), currentId));
    }

    @GetMapping("/history")
    ResponseEntity<UserSessionService.LoginHistoryPageDto> loginHistory(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "15") int size) {
        return ResponseEntity.ok(sessionService.listLoginHistory(user.userId(), page, size));
    }

    @DeleteMapping("/{publicSessionId}")
    ResponseEntity<Void> revokeOne(
            @AuthenticationPrincipal AuthenticatedUser user,
            @PathVariable UUID publicSessionId,
            HttpServletRequest request) {
        enforceRate("sessions:revoke:" + user.userId(), 30, Duration.ofMinutes(15));
        HttpSession session = request.getSession(false);
        String currentId = session != null ? session.getId() : null;
        sessionService.revokeSessionByPublicId(
                user.userId(),
                publicSessionId,
                currentId,
                request.getHeader("User-Agent"),
                ipAddressMasker.resolveAndMask(request));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/revoke-others")
    ResponseEntity<UserSessionService.BulkRevokeResultDto> revokeOthers(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody ReauthBulkRequest body,
            HttpServletRequest request) {
        enforceRate("sessions:revoke-others:" + user.userId(), 10, Duration.ofMinutes(15));
        HttpSession session = request.getSession(false);
        String currentId = session != null ? session.getId() : null;
        return ResponseEntity.ok(sessionService.revokeOtherSessionsWithReauth(
                user.userId(),
                currentId,
                body.password(),
                body.otpCode(),
                body.recoveryCode(),
                request.getHeader("User-Agent"),
                ipAddressMasker.resolveAndMask(request)));
    }

    @PostMapping("/revoke-all")
    ResponseEntity<UserSessionService.BulkRevokeResultDto> revokeAll(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody ReauthBulkRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        enforceRate("sessions:revoke-all:" + user.userId(), 10, Duration.ofMinutes(15));
        UserSessionService.BulkRevokeResultDto result = sessionService.revokeAllSessionsWithReauth(
                user.userId(),
                body.password(),
                body.otpCode(),
                body.recoveryCode(),
                request.getHeader("User-Agent"),
                ipAddressMasker.resolveAndMask(request));

        // Clear local security context, invalidate current session, and clear SESSION cookie.
        SecurityContextLogoutHandler logoutHandler = new SecurityContextLogoutHandler();
        logoutHandler.setInvalidateHttpSession(true);
        logoutHandler.setClearAuthentication(true);
        logoutHandler.logout(request, response, SecurityContextHolder.getContext().getAuthentication());

        ResponseCookie cleared = ResponseCookie.from(sessionCookieName, "")
                .httpOnly(true)
                .secure(sessionCookieSecure)
                .sameSite(sessionCookieSameSite)
                .path(sessionCookiePath)
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
        return ResponseEntity.ok(result);
    }

    private void enforceRate(String key, int max, Duration window) {
        InMemoryRateLimiter.RateLimitDecision decision = rateLimiter.tryConsume(key, max, window);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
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
