package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Deterministic Clock-based unit tests verifying that the 7-day absolute session lifetime
 * cannot be extended by ordinary request activity and that disabled accounts are rejected immediately.
 */
class SessionValidationFilterTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldEnforceSevenDayAbsoluteLifetimeRegardlessOfActivity() throws Exception {
        Instant loginTime = Instant.parse("2026-12-20T06:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(loginTime);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        UUID userId = UUID.randomUUID();
        AuthService authService = mock(AuthService.class);
        when(authService.findSessionUserState(userId))
                .thenReturn(Optional.of(new SessionUserState(AccountStatus.ACTIVE, ApprovalStatus.APPROVED, UserRole.USER)));

        ProblemDetailFactory factory = new ProblemDetailFactory(new ObjectMapper());
        SessionValidationFilter filter = new SessionValidationFilter(authService, mutableClock, factory);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(
                SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR,
                loginTime.plus(Duration.ofDays(7)));

        // Repeated activity across days 1..6 (and 1 second before deadline) stays valid
        for (Duration elapsed : List.of(
                Duration.ofHours(12),
                Duration.ofDays(3),
                Duration.ofDays(6).plusHours(23).plusMinutes(59).plusSeconds(59))) {
            now.set(loginTime.plus(elapsed));
            setAuth(userId);
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/auth/me");
            req.setSession(session);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicInteger chainCalled = new AtomicInteger();
            FilterChain chain = (r, s) -> chainCalled.incrementAndGet();

            filter.doFilter(req, res, chain);
            assertEquals(1, chainCalled.get(), "Expected valid session at elapsed=" + elapsed);
        }

        // Exactly at 7 days -> rejected with 401 SESSION_EXPIRED and session invalidated
        now.set(loginTime.plus(Duration.ofDays(7)));
        setAuth(userId);
        MockHttpServletRequest expiredReq = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        expiredReq.setSession(session);
        MockHttpServletResponse expiredRes = new MockHttpServletResponse();
        AtomicInteger expiredChainCalled = new AtomicInteger();

        filter.doFilter(expiredReq, expiredRes, (r, s) -> expiredChainCalled.incrementAndGet());

        assertEquals(0, expiredChainCalled.get());
        assertEquals(401, expiredRes.getStatus());
        assertTrue(expiredRes.getContentAsString().contains("SESSION_EXPIRED"));
        assertTrue(session.isInvalid());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void shouldFailClosedWhenSessionMetadataIsMissingMalformedOrAccountDisabled() throws Exception {
        UUID userId = UUID.randomUUID();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-20T06:00:00Z"), ZoneOffset.UTC);
        AuthService authService = mock(AuthService.class);
        when(authService.findSessionUserState(userId))
                .thenReturn(Optional.of(new SessionUserState(AccountStatus.ACTIVE, ApprovalStatus.APPROVED, UserRole.USER)));
        SessionValidationFilter filter = new SessionValidationFilter(
                authService, fixedClock, new ProblemDetailFactory(new ObjectMapper()));

        // Missing absolute expiry attribute -> fail closed (401 SESSION_EXPIRED)
        MockHttpSession missingAttrSession = new MockHttpSession();
        setAuth(userId);
        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        req1.setSession(missingAttrSession);
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(req1, res1, (r, s) -> {
            throw new AssertionError("Filter chain must not proceed when expiry attribute is missing");
        });
        assertEquals(401, res1.getStatus());
        assertTrue(res1.getContentAsString().contains("SESSION_EXPIRED"));
        assertTrue(missingAttrSession.isInvalid());

        // Malformed expiry attribute type -> fail closed (401 SESSION_EXPIRED)
        MockHttpSession badTypeSession = new MockHttpSession();
        badTypeSession.setAttribute(SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR, "not-an-instant");
        setAuth(userId);
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        req2.setSession(badTypeSession);
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, (r, s) -> {
            throw new AssertionError("Filter chain must not proceed when expiry attribute is malformed");
        });
        assertEquals(401, res2.getStatus());
        assertTrue(badTypeSession.isInvalid());

        // Account disabled mid-session -> fail closed (401 UNAUTHORIZED)
        when(authService.findSessionUserState(userId)).thenReturn(Optional.empty());
        MockHttpSession disabledSession = new MockHttpSession();
        disabledSession.setAttribute(
                SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR,
                fixedClock.instant().plus(Duration.ofDays(7)));
        setAuth(userId);
        MockHttpServletRequest req3 = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        req3.setSession(disabledSession);
        MockHttpServletResponse res3 = new MockHttpServletResponse();
        filter.doFilter(req3, res3, (r, s) -> {
            throw new AssertionError("Filter chain must not proceed for disabled user");
        });
        assertEquals(401, res3.getStatus());
        assertTrue(res3.getContentAsString().contains("UNAUTHORIZED"));
        assertTrue(disabledSession.isInvalid());

        // Role downgraded mid-session (ADMIN -> USER) -> fail closed (401 UNAUTHORIZED)
        when(authService.findSessionUserState(userId))
                .thenReturn(Optional.of(new SessionUserState(AccountStatus.ACTIVE, ApprovalStatus.APPROVED, UserRole.USER)));
        MockHttpSession downgradedSession = new MockHttpSession();
        downgradedSession.setAttribute(
                SessionValidationFilter.ABSOLUTE_EXPIRES_AT_ATTR,
                fixedClock.instant().plus(Duration.ofDays(7)));
        AuthenticatedUser adminPrincipal = new AuthenticatedUser(userId, "admin@example.com", UserRole.ADMIN);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(adminPrincipal, null, adminPrincipal.getAuthorities()));
        MockHttpServletRequest req4 = new MockHttpServletRequest("GET", "/api/v1/admin/overview");
        req4.setSession(downgradedSession);
        MockHttpServletResponse res4 = new MockHttpServletResponse();
        filter.doFilter(req4, res4, (r, s) -> {
            throw new AssertionError("Filter chain must not proceed when role changed");
        });
        assertEquals(401, res4.getStatus());
        assertTrue(downgradedSession.isInvalid());
    }

    private static void setAuth(UUID userId) {
        AuthenticatedUser principal = new AuthenticatedUser(userId, "user@example.com");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }
}
