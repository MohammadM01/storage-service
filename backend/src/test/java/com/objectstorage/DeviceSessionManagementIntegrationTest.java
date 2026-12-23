package com.objectstorage;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import com.objectstorage.admin.AdminUserManagementService;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.identity.MfaNotificationSender;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.PasswordResetEmailSender;
import com.objectstorage.identity.SessionNotificationSender;
import com.objectstorage.identity.UserSessionService;
import com.objectstorage.maintenance.CloudMaintenanceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, DeviceSessionManagementIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=false",
        "app.email-verification.required=true",
        "app.email-verification.enabled=true",
        "app.email-verification.public-base-url=https://obstrix-sessions.example",
        "app.password-reset.enabled=true",
        "app.password-reset.resend-cooldown-seconds=60",
        "app.mfa.enabled=true",
        "app.mfa.issuer=OBSTRIX",
        "app.mfa.encryption-key-id=k1",
        "app.mfa.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.sessions.trusted-proxies=",
        "app.sessions.activity-update-interval-seconds=300",
        "app.sessions.login-history-retention-days=30",
        "app.sessions.signin-notice-dedup-minutes=15",
        "app.sessions.signin-notice-max-per-hour=5",
        "app.sessions.notifications-enabled=true"
})
class DeviceSessionManagementIntegrationTest {

    private static final String PW = "Strong-Session-Password-123!";
    private static final String NEW_PW = "Reset-Session-Password-456!";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36";
    private static final String MOBILE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) Version/18.1 Mobile/15E148 Safari/604.1";
    private static final TimeBasedOneTimePasswordGenerator TOTP = createTotp();

    private static TimeBasedOneTimePasswordGenerator createTotp() {
        try {
            return new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(30), 6, "HmacSHA1");
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @TestConfiguration
    static class TestConfig {
        @Bean @Primary MutableClock mutableClock() { return new MutableClock(Instant.now()); }
        @Bean @Primary CapturingSessionNotices capturingSessionNotices() { return new CapturingSessionNotices(); }
        @Bean @Primary CapturingMfaNotices capturingMfaNotices() { return new CapturingMfaNotices(); }
        @Bean @Primary CapturingResetSender capturingResetSender() { return new CapturingResetSender(); }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;
        MutableClock(Instant initial) { this(initial, ZoneOffset.UTC); }
        MutableClock(Instant initial, ZoneId zone) { this.current = new AtomicReference<>(initial); this.zone = zone; }
        void set(Instant instant) { current.set(instant); }
        void advance(Duration d) { current.updateAndGet(i -> i.plus(d)); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId z) { return new MutableClock(current.get(), z); }
        @Override public Instant instant() { return current.get(); }
    }

    static class CapturingSessionNotices implements SessionNotificationSender {
        final Map<String, List<String>> signIns = new ConcurrentHashMap<>();
        final Map<String, List<String>> bulkRevokes = new ConcurrentHashMap<>();
        final AtomicBoolean failSmtp = new AtomicBoolean(false);

        @Override
        public void sendNewSignInAlert(String recipientEmail, String deviceLabel,
                                       String authMethodLabel, String maskedIp, Instant occurredAt) {
            if (failSmtp.get()) throw new RuntimeException("Simulated SMTP outage");
            signIns.computeIfAbsent(recipientEmail, k -> new CopyOnWriteArrayList<>())
                    .add(deviceLabel + "|" + authMethodLabel + "|" + maskedIp);
        }

        @Override
        public void sendBulkRevocationAlert(String recipientEmail, String actionSummary,
                                            int revokedCount, String maskedIp, Instant occurredAt) {
            if (failSmtp.get()) throw new RuntimeException("Simulated SMTP outage");
            bulkRevokes.computeIfAbsent(recipientEmail, k -> new CopyOnWriteArrayList<>())
                    .add(actionSummary + "|" + revokedCount);
        }

        void reset() { signIns.clear(); bulkRevokes.clear(); failSmtp.set(false); }

        void awaitSignIns(String email, int count) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                if (signIns.getOrDefault(email, List.of()).size() >= count) return;
                Thread.sleep(50);
            }
            throw new AssertionError("Expected " + count + " sign-in notices for " + email);
        }

        void awaitBulk(String email, int count) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                if (bulkRevokes.getOrDefault(email, List.of()).size() >= count) return;
                Thread.sleep(50);
            }
            throw new AssertionError("Expected " + count + " bulk notices for " + email);
        }
    }

    static class CapturingMfaNotices implements MfaNotificationSender {
        @Override public void sendMfaEventNotification(String e, String s, String d, Instant t) {}
    }

    static class CapturingResetSender implements PasswordResetEmailSender {
        final Map<String, List<String>> urls = new ConcurrentHashMap<>();
        @Override public void sendPasswordResetEmail(String e, String u, Duration ttl) {
            urls.computeIfAbsent(e, k -> new CopyOnWriteArrayList<>()).add(u);
        }
        @Override public void sendPasswordChangedNotification(String e, Instant t) {}
        void reset() { urls.clear(); }
        String awaitToken(String email) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                var list = urls.get(email);
                if (list != null && !list.isEmpty()) {
                    String u = list.get(list.size() - 1);
                    return URLDecoder.decode(u.substring(u.indexOf("#token=") + 7), StandardCharsets.UTF_8);
                }
                Thread.sleep(50);
            }
            throw new AssertionError("No reset email arrived");
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PasswordHasher passwordHasher;
    @Autowired InMemoryRateLimiter rateLimiter;
    @Autowired ObjectMapper objectMapper;
    @Autowired MutableClock clock;
    @Autowired CapturingSessionNotices notices;
    @Autowired CapturingResetSender resetSender;
    @Autowired AdminUserManagementService adminService;
    @Autowired UserSessionService userSessionService;
    @Autowired CloudMaintenanceService maintenanceService;

    @BeforeEach
    void reset() {
        rateLimiter.clearAll();
        notices.reset();
        resetSender.reset();
        clock.set(Instant.now());
    }

    @Test
    void multiSessionLifecycleAntiIdorRemoteRevokeIdempotencyBulkAndSmtpResilience() throws Exception {
        String aliceEmail = uniqueEmail("alice-sess");
        String bobEmail = uniqueEmail("bob-sess");
        UUID aliceId = createUser(aliceEmail, PW, "USER");
        createUser(bobEmail, PW, "USER");

        // Device A (Desktop) + spoofed X-Forwarded-For ignored because trusted-proxies is empty!
        CookieManager cmA = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient devA = HttpClient.newBuilder().cookieHandler(cmA).build();
        String csrfA = fetchCsrf(devA);
        HttpResponse<String> loginA = postJson(devA, "/api/v1/auth/login", loginBody(aliceEmail, PW), csrfA, DESKTOP_UA, "1.2.3.4");
        assertEquals(200, loginA.statusCode());
        csrfA = fetchCsrf(devA);

        // Device B (Mobile)
        CookieManager cmB = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient devB = HttpClient.newBuilder().cookieHandler(cmB).build();
        String csrfB = fetchCsrf(devB);
        assertEquals(200, postJson(devB, "/api/v1/auth/login", loginBody(aliceEmail, PW), csrfB, MOBILE_UA, null).statusCode());
        csrfB = fetchCsrf(devB);

        // Failed login records LOGIN_FAILED without leaking password.
        HttpClient bad = newCookieClient();
        String badCsrf = fetchCsrf(bad);
        assertEquals(401, postJson(bad, "/api/v1/auth/login", loginBody(aliceEmail, "Wrong-PW!"), badCsrf, DESKTOP_UA, null).statusCode());

        // Bob logs in with his own session.
        HttpClient bob = newCookieClient();
        String bobCsrf = fetchCsrf(bob);
        assertEquals(200, postJson(bob, "/api/v1/auth/login", loginBody(bobEmail, PW), bobCsrf, DESKTOP_UA, null).statusCode());
        bobCsrf = fetchCsrf(bob);

        // Device A sees 2 sessions, marks A current, masks IP to 127.0.0.0/24 (spoofed 1.2.3.4 ignored),
        // and never exposes raw Spring Session ID or cookies or password.
        String listABody = get(devA, "/api/v1/auth/sessions").body();
        JsonNode listA = objectMapper.readTree(listABody);
        assertEquals(2, listA.get("activeCount").asInt());
        String rawSpringA = sessionCookieValue(cmA);
        String rawSpringB = sessionCookieValue(cmB);
        assertNotNull(rawSpringA);
        assertFalse(listABody.contains(rawSpringA));
        assertFalse(listABody.contains(rawSpringB));
        assertFalse(listABody.contains(PW));
        assertFalse(listABody.contains("1.2.3.4"));
        assertTrue(listABody.contains("127.0.0.0/24"));

        String idA = null, idB = null;
        for (JsonNode s : listA.get("sessions")) {
            if (s.get("current").asBoolean()) idA = s.get("sessionId").asText();
            else idB = s.get("sessionId").asText();
        }
        assertNotNull(idA);
        assertNotNull(idB);
        assertNotEquals(idA, idB);

        // Bob cannot revoke Alice's session (404 anti-IDOR).
        assertEquals(404, delete(bob, "/api/v1/auth/sessions/" + idB, bobCsrf).statusCode());

        // Alice cannot remotely revoke her own current session (409 USE_NORMAL_LOGOUT).
        assertEquals(409, delete(devA, "/api/v1/auth/sessions/" + idA, csrfA).statusCode());

        // Concurrent revocation of Device B succeeds cleanly and idempotently (both 204).
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            String targetId = idB;
            String tokenA = csrfA;
            Future<Integer> f1 = pool.submit(() -> { gate.await(); return delete(devA, "/api/v1/auth/sessions/" + targetId, tokenA).statusCode(); });
            Future<Integer> f2 = pool.submit(() -> { gate.await(); return delete(devA, "/api/v1/auth/sessions/" + targetId, tokenA).statusCode(); });
            gate.countDown();
            assertEquals(204, f1.get(15, TimeUnit.SECONDS));
            assertEquals(204, f2.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        // Device B immediately loses protected API access (no resurrection) while A stays active!
        assertEquals(401, get(devB, "/api/v1/auth/me").statusCode());
        assertEquals(200, get(devA, "/api/v1/auth/me").statusCode());
        // Even if someone manually re-inserts the old SPRING_SESSION row, user_sessions.revoked_at blocks resurrection!
        assertTrue(userSessionService.validateAndTouch(aliceId, UUID.fromString(idB), "fake-revived").allowed() == false);

        // SMTP outage must NOT block sign-in!
        notices.failSmtp.set(true);
        HttpClient devC = newCookieClient();
        String csrfC = fetchCsrf(devC);
        assertEquals(200, postJson(devC, "/api/v1/auth/login", loginBody(aliceEmail, PW), csrfC, "<script>bad</script>" + "X".repeat(900), null).statusCode());
        notices.failSmtp.set(false);

        // Bulk revoke-others requires fresh password; wrong password fails 401; correct keeps A and kills C.
        assertEquals(401, postJson(devA, "/api/v1/auth/sessions/revoke-others",
                "{\"password\":\"wrong\"}", csrfA, DESKTOP_UA, null).statusCode());
        HttpResponse<String> ro = postJson(devA, "/api/v1/auth/sessions/revoke-others",
                "{\"password\":\"" + PW + "\"}", csrfA, DESKTOP_UA, null);
        assertEquals(200, ro.statusCode());
        assertEquals(200, get(devA, "/api/v1/auth/me").statusCode());
        assertEquals(401, get(devC, "/api/v1/auth/me").statusCode());
        notices.awaitBulk(aliceEmail, 1);

        // Sign out everywhere revokes A too!
        assertEquals(200, postJson(devA, "/api/v1/auth/sessions/revoke-all",
                "{\"password\":\"" + PW + "\"}", csrfA, DESKTOP_UA, null).statusCode());
        assertEquals(401, get(devA, "/api/v1/auth/me").statusCode());
        notices.awaitBulk(aliceEmail, 2);

        // Login history pagination returns safe non-leaking records.
        HttpClient histClient = newCookieClient();
        String hCsrf = fetchCsrf(histClient);
        assertEquals(200, postJson(histClient, "/api/v1/auth/login", loginBody(aliceEmail, PW), hCsrf, DESKTOP_UA, null).statusCode());
        String histBody = get(histClient, "/api/v1/auth/sessions/history?page=1&size=3").body();
        JsonNode hist = objectMapper.readTree(histBody);
        assertEquals(3, hist.get("items").size());
        assertTrue(hist.get("totalItems").asLong() >= 5);
        assertFalse(histBody.contains(PW));
        assertFalse(histBody.contains("Wrong-PW!"));
    }

    @Test
    void mfaChallengeExcludedRotationNoDuplicatesBulkRequiresMfaResetSuspendAndCleanup() throws Exception {
        String email = uniqueEmail("mfa-sess");
        UUID userId = createUser(email, PW, "USER");
        String adminEmail = uniqueEmail("adm-sess");
        UUID adminId = createUser(adminEmail, PW, "ADMIN");

        // Enroll MFA on user.
        HttpClient c = newCookieClient();
        String csrf = fetchCsrf(c);
        assertEquals(200, postJson(c, "/api/v1/auth/login", loginBody(email, PW), csrf, DESKTOP_UA, null).statusCode());
        csrf = fetchCsrf(c);
        JsonNode start = objectMapper.readTree(
                postJson(c, "/api/v1/auth/mfa/enroll/start", "{\"password\":\"" + PW + "\"}", csrf, DESKTOP_UA, null).body());
        byte[] secret = decodeBase32(start.get("manualKey").asText());
        String enrollOtp = totpAt(secret, clock.instant());
        assertEquals(200, postJson(c, "/api/v1/auth/mfa/enroll/confirm",
                "{\"otpCode\":\"" + enrollOtp + "\"}", csrf, DESKTOP_UA, null).statusCode());
        assertEquals(204, postJson(c, "/api/v1/auth/logout", "{}", csrf, DESKTOP_UA, null).statusCode());

        // Step 1 password login creates MFA challenge — MUST NOT appear in user_sessions!
        HttpClient mfaClient = newCookieClient();
        String mCsrf = fetchCsrf(mfaClient);
        String challengeId = objectMapper.readTree(
                postJson(mfaClient, "/api/v1/auth/login", loginBody(email, PW), mCsrf, DESKTOP_UA, null).body())
                .get("challengeId").asText();
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_sessions WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, userId));

        // Step 2 completes MFA with rotation — creates EXACTLY 1 session with authMethod=MFA_TOTP!
        clock.advance(Duration.ofSeconds(35));
        String otp1 = totpAt(secret, clock.instant());
        assertEquals(200, postJson(mfaClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + challengeId + "\",\"otpCode\":\"" + otp1 + "\"}",
                mCsrf, DESKTOP_UA, null).statusCode());
        mCsrf = fetchCsrf(mfaClient);
        JsonNode active = objectMapper.readTree(get(mfaClient, "/api/v1/auth/sessions").body());
        assertEquals(1, active.get("activeCount").asInt());
        assertEquals("MFA_TOTP", active.get("sessions").get(0).get("authMethod").asText());

        // Bulk revoke-others requires MFA second factor when MFA is enabled!
        assertEquals(400, postJson(mfaClient, "/api/v1/auth/sessions/revoke-others",
                "{\"password\":\"" + PW + "\"}", mCsrf, DESKTOP_UA, null).statusCode());
        clock.advance(Duration.ofSeconds(35));
        String otp2 = totpAt(secret, clock.instant());
        assertEquals(200, postJson(mfaClient, "/api/v1/auth/sessions/revoke-others",
                "{\"password\":\"" + PW + "\",\"otpCode\":\"" + otp2 + "\"}", mCsrf, DESKTOP_UA, null).statusCode());

        // Password reset marks user_sessions revoked AND logs PASSWORD_RESET_INVALIDATION.
        assertEquals(202, postJson(mfaClient, "/api/v1/auth/password-reset/request",
                "{\"email\":\"" + email + "\"}", mCsrf, DESKTOP_UA, null).statusCode());
        String tok = resetSender.awaitToken(email);
        assertEquals(200, postJson(mfaClient, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + tok + "\",\"password\":\"" + NEW_PW + "\"}", mCsrf, DESKTOP_UA, null).statusCode());
        assertEquals(401, get(mfaClient, "/api/v1/auth/me").statusCode());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_sessions WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, userId));

        // Suspension immediately invalidates active session & metadata.
        HttpClient sClient = newCookieClient();
        String sCsrf = fetchCsrf(sClient);
        String chS = objectMapper.readTree(
                postJson(sClient, "/api/v1/auth/login", loginBody(email, NEW_PW), sCsrf, MOBILE_UA, null).body())
                .get("challengeId").asText();
        clock.advance(Duration.ofSeconds(35));
        assertEquals(200, postJson(sClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + chS + "\",\"otpCode\":\"" + totpAt(secret, clock.instant()) + "\"}",
                sCsrf, MOBILE_UA, null).statusCode());
        assertEquals(200, get(sClient, "/api/v1/auth/me").statusCode());
        HttpClient adminClient = newCookieClient();
        String admCsrf = fetchCsrf(adminClient);
        assertEquals(200, postJson(adminClient, "/api/v1/auth/login", loginBody(adminEmail, PW), admCsrf, DESKTOP_UA, null).statusCode());
        admCsrf = fetchCsrf(adminClient);
        assertEquals(200, postJson(adminClient, "/api/v1/admin/users/" + userId + "/suspend",
                "{\"reason\":\"test suspend\"}", admCsrf, DESKTOP_UA, null).statusCode());
        assertEquals(401, get(sClient, "/api/v1/auth/me").statusCode());

        // Retention cleanup removes aged (>30d) login history & (>7d) revoked user_sessions.
        jdbcTemplate.update("""
                INSERT INTO login_history_events (event_id, user_id, event_type, outcome, browser_name, os_name, device_category, masked_ip, occurred_at)
                VALUES (?, ?, 'LOGIN_SUCCEEDED', 'SUCCESS', 'Old', 'Old', 'DESKTOP', '127.0.0.0/24', ?)
                """, UUID.randomUUID(), userId, Timestamp.from(clock.instant().minus(Duration.ofDays(45))));
        jdbcTemplate.update("""
                INSERT INTO user_sessions (public_session_id, user_id, spring_session_id, auth_method, browser_name, os_name, device_category, masked_ip, created_at, last_activity_at, expires_at, revoked_at, revocation_reason)
                VALUES (?, ?, ?, 'PASSWORD', 'Old', 'Old', 'DESKTOP', '127.0.0.0/24', ?, ?, ?, ?, 'USER_LOGOUT')
                """, UUID.randomUUID(), userId, "old-spring-" + UUID.randomUUID(),
                Timestamp.from(clock.instant().minus(Duration.ofDays(20))),
                Timestamp.from(clock.instant().minus(Duration.ofDays(20))),
                Timestamp.from(clock.instant().minus(Duration.ofDays(13))),
                Timestamp.from(clock.instant().minus(Duration.ofDays(15))));

        var report = maintenanceService.runAll();
        assertTrue(report.expiredLoginHistoryDeleted() >= 1);
        assertTrue(report.expiredSessionMetadataDeleted() >= 1);
    }

    private UUID createUser(String email, String pw, String role) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(clock.instant());
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, account_status, role,
                    approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', ?, 'APPROVED', TRUE, ?, ?, ?)
                """, id, email, passwordHasher.encode(pw).value(), role, now, now, now);
        jdbcTemplate.update("INSERT INTO storage_quotas (user_id) VALUES (?)", id);
        return id;
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> r = get(client, "/api/v1/auth/csrf");
        assertEquals(200, r.statusCode());
        return objectMapper.readTree(r.body()).get("token").asText();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String body, String csrf,
                                          String ua, String xff) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) b.header("X-XSRF-TOKEN", csrf);
        if (ua != null) b.header("User-Agent", ua);
        if (xff != null) b.header("X-Forwarded-For", xff);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String path, String csrf) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).DELETE();
        if (csrf != null) b.header("X-XSRF-TOKEN", csrf);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String loginBody(String email, String pw) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}";
    }

    private static String sessionCookieValue(CookieManager cm) {
        for (HttpCookie c : cm.getCookieStore().getCookies()) {
            if ("SESSION".equalsIgnoreCase(c.getName())) return c.getValue();
        }
        return null;
    }

    private static String totpAt(byte[] secret, Instant instant) throws Exception {
        return TOTP.generateOneTimePasswordString(new SecretKeySpec(secret, "HmacSHA1"), instant);
    }

    private static byte[] decodeBase32(String input) {
        String alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (char c : input.trim().toUpperCase().toCharArray()) {
            int val = alpha.indexOf(c);
            if (val < 0) continue;
            buf = (buf << 5) | val;
            bits += 5;
            if (bits >= 8) { bits -= 8; out.write((buf >> bits) & 0xFF); }
        }
        return out.toByteArray();
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }
}
