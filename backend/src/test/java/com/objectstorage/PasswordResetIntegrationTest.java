package com.objectstorage;

import com.objectstorage.identity.EmailVerificationEmailSender;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.PasswordResetEmailSender;
import com.objectstorage.identity.PasswordResetService;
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

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, PasswordResetIntegrationTest.CapturingMailConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=false",
        "app.email-verification.required=true",
        "app.email-verification.enabled=true",
        "app.email-verification.public-base-url=https://obstrix-reset.example",
        "app.password-reset.enabled=true",
        "app.password-reset.token-ttl-minutes=15",
        "app.password-reset.resend-cooldown-seconds=60",
        "app.password-reset.max-requests-per-hour=3",
        "app.password-reset.request-ip-max-per-hour=100",
        "app.password-reset.confirm-ip-max-per-15m=100"
})
class PasswordResetIntegrationTest {

    private static final String OLD_PW = "Initial-Strong-Password-11!";
    private static final String NEW_PW = "Updated-Strong-Password-99!";

    @TestConfiguration
    static class CapturingMailConfig {
        @Bean
        @Primary
        CapturingPasswordResetSender capturingPasswordResetSender() {
            return new CapturingPasswordResetSender();
        }

        @Bean
        @Primary
        CapturingVerifySender capturingVerifySender() {
            return new CapturingVerifySender();
        }
    }

    static class CapturingVerifySender implements EmailVerificationEmailSender {
        final Map<String, String> latestUrl = new ConcurrentHashMap<>();

        @Override
        public void sendVerificationEmail(String recipientEmail, String verificationUrl, Duration tokenTtl) {
            latestUrl.put(recipientEmail, verificationUrl);
        }

        String tokenFor(String email) {
            String url = latestUrl.get(email);
            assertNotNull(url);
            return URLDecoder.decode(url.substring(url.indexOf("#token=") + 7), StandardCharsets.UTF_8);
        }
    }

    static class CapturingPasswordResetSender implements PasswordResetEmailSender {
        final Map<String, List<String>> resetUrls = new ConcurrentHashMap<>();
        final Map<String, Integer> changedNotices = new ConcurrentHashMap<>();
        final AtomicBoolean failReset = new AtomicBoolean(false);
        final AtomicBoolean failNotice = new AtomicBoolean(false);

        @Override
        public void sendPasswordResetEmail(String recipientEmail, String resetUrl, Duration tokenTtl) {
            if (failReset.get()) {
                throw new RuntimeException("Simulated SMTP reset outage");
            }
            resetUrls.computeIfAbsent(recipientEmail, k -> new CopyOnWriteArrayList<>()).add(resetUrl);
        }

        @Override
        public void sendPasswordChangedNotification(String recipientEmail, Instant changedAt) {
            if (failNotice.get()) {
                throw new RuntimeException("Simulated SMTP notice outage");
            }
            changedNotices.merge(recipientEmail, 1, Integer::sum);
        }

        void reset() {
            resetUrls.clear();
            changedNotices.clear();
            failReset.set(false);
            failNotice.set(false);
        }

        String awaitLatestToken(String email, int expectedCount) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                List<String> list = resetUrls.get(email);
                if (list != null && list.size() >= expectedCount) {
                    String url = list.get(list.size() - 1);
                    assertTrue(url.startsWith("https://obstrix-reset.example/reset-password#token="),
                            "Must use trusted base URL and #token= fragment, got: " + url);
                    return URLDecoder.decode(url.substring(url.indexOf("#token=") + 7), StandardCharsets.UTF_8);
                }
                Thread.sleep(50);
            }
            throw new AssertionError("Timed out waiting for password reset email #" + expectedCount + " for " + email);
        }

        void awaitChangedNotice(String email, int expectedCount) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                if (changedNotices.getOrDefault(email, 0) >= expectedCount) return;
                Thread.sleep(50);
            }
            throw new AssertionError("Timed out waiting for password-changed notification for " + email);
        }

        int countResetEmails(String email) {
            return resetUrls.getOrDefault(email, List.of()).size();
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private CapturingVerifySender verifySender;

    @Autowired
    private CapturingPasswordResetSender resetSender;

    @Autowired
    private PasswordResetService passwordResetService;

    @Autowired
    private CloudMaintenanceService cloudMaintenanceService;

    @BeforeEach
    void resetState() {
        rateLimiter.clearAll();
        resetSender.reset();
    }

    @Test
    void fullRecoveryInvalidatesOldPasswordAndSessionsSendsNoticeAndPreservesState() throws Exception {
        String email = uniqueEmail("reset-ok");
        UUID userId = createVerifiedUser(email, OLD_PW);

        // Active session before reset.
        HttpClient existingSession = newCookieClient();
        String sCsrf = fetchCsrf(existingSession);
        assertEquals(200, postJson(existingSession, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + OLD_PW + "\"}", sCsrf).statusCode());
        assertEquals(200, get(existingSession, "/api/v1/auth/me").statusCode());

        // Request reset (spoofed X-Forwarded-Host must be ignored).
        HttpClient anon = newCookieClient();
        String aCsrf = fetchCsrf(anon);
        HttpResponse<String> reqResp = postJsonWithHeader(
                anon, "/api/v1/auth/password-reset/request",
                "{\"email\":\"" + email + "\"}", aCsrf, "X-Forwarded-Host", "evil.example");
        assertEquals(202, reqResp.statusCode());
        assertEquals("no-referrer", reqResp.headers().firstValue("Referrer-Policy").orElse(""));

        String rawToken = resetSender.awaitLatestToken(email, 1);
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM password_reset_tokens WHERE token_hash = ?", Integer.class, rawToken));

        // CSRF required on confirm.
        assertEquals(403, postJson(newCookieClient(), "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + NEW_PW + "\"}", null).statusCode());

        // Confirm reset -> returns 200 without auto-login!
        HttpResponse<String> confirmResp = postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + NEW_PW + "\"}", aCsrf);
        assertEquals(200, confirmResp.statusCode());
        assertEquals(401, get(anon, "/api/v1/auth/me").statusCode(), "Must never auto-authenticate after reset");
        resetSender.awaitChangedNotice(email, 1);

        // Old session dead (401); old password rejected (401); new password works (200).
        assertEquals(401, get(existingSession, "/api/v1/auth/me").statusCode());
        assertEquals(401, postJson(anon, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + OLD_PW + "\"}", aCsrf).statusCode());
        HttpClient newClient = newCookieClient();
        String nCsrf = fetchCsrf(newClient);
        assertEquals(200, postJson(newClient, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + NEW_PW + "\"}", nCsrf).statusCode());

        // Replay must fail and never echo token.
        HttpResponse<String> replay = postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + OLD_PW + "\"}", aCsrf);
        assertEquals(400, replay.statusCode());
        assertEquals("INVALID_OR_EXPIRED_TOKEN", objectMapper.readTree(replay.body()).get("errorCode").asText());
        assertFalse(replay.body().contains(rawToken));

        // Verify role/approval/verified flags untouched.
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT role, approval_status, email_verified FROM users WHERE user_id = ?", userId);
        assertEquals("USER", row.get("role"));
        assertEquals("APPROVED", row.get("approval_status"));
        assertEquals(Boolean.TRUE, row.get("email_verified"));
    }

    @Test
    void unknownUnverifiedSuspendedRejectedAndCrossPurposeTokensAreBlocked() throws Exception {
        HttpClient anon = newCookieClient();
        String csrf = fetchCsrf(anon);

        // Unknown email -> identical generic 202.
        String unknown = uniqueEmail("unknown");
        HttpResponse<String> rUnknown = postJson(anon, "/api/v1/auth/password-reset/request",
                "{\"email\":\"" + unknown + "\"}", csrf);
        assertEquals(202, rUnknown.statusCode());
        String genericMsg = objectMapper.readTree(rUnknown.body()).get("message").asText();

        // Unverified email -> identical generic 202, zero reset emails.
        String unvEmail = uniqueEmail("unverified");
        postJson(anon, "/api/v1/auth/register", "{\"email\":\"" + unvEmail + "\"}", csrf);
        String verifyToken = verifySender.tokenFor(unvEmail);
        HttpResponse<String> rUnv = postJson(anon, "/api/v1/auth/password-reset/request",
                "{\"email\":\"" + unvEmail + "\"}", csrf);
        assertEquals(202, rUnv.statusCode());
        assertEquals(genericMsg, objectMapper.readTree(rUnv.body()).get("message").asText());
        assertEquals(0, resetSender.countResetEmails(unvEmail));

        // Cross-purpose: email verification token MUST NOT work on password-reset confirm.
        assertEquals(400, postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + verifyToken + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());

        // Cross-purpose: account-deletion recovery_tokens row MUST NOT work on password-reset confirm.
        String verifiedEmail = uniqueEmail("del-rec");
        UUID verifiedId = createVerifiedUser(verifiedEmail, OLD_PW);
        String rawDelToken = "D".repeat(44);
        String delHash = sha256Hex(rawDelToken);
        jdbcTemplate.update("""
                INSERT INTO recovery_tokens (token_id, user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, now(), now() + interval '15 minutes')
                """, UUID.randomUUID(), verifiedId, delHash);
        assertEquals(400, postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + rawDelToken + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM recovery_tokens WHERE token_hash = ? AND consumed_at IS NULL",
                Integer.class, delHash));

        // Suspended account cannot request or redeem reset token (even if suspended AFTER token issued).
        String suspEmail = uniqueEmail("suspended");
        UUID suspId = createVerifiedUser(suspEmail, OLD_PW);
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + suspEmail + "\"}", csrf);
        String suspToken = resetSender.awaitLatestToken(suspEmail, 1);
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", suspId);
        assertEquals(400, postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + suspToken + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());
        // Password-reset token must not work on email-verification confirm either.
        assertEquals(400, postJson(anon, "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + suspToken + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());
    }

    @Test
    void concurrentResetsAllowOneWinnerCooldownHourlyCapAndSmtpFailureAreSafe() throws Exception {
        String email = uniqueEmail("race-reset");
        UUID userId = createVerifiedUser(email, OLD_PW);
        HttpClient anon = newCookieClient();
        String csrf = fetchCsrf(anon);

        // Request #1 -> token 1.
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        String t1 = resetSender.awaitLatestToken(email, 1);

        // Immediate repeat inside 60s cooldown -> silently ignored (still 1 email).
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        Thread.sleep(150);
        assertEquals(1, resetSender.countResetEmails(email));

        // Backdate past cooldown -> reissue #2 invalidates t1, emits t2.
        jdbcTemplate.update("""
                UPDATE password_reset_tokens SET created_at = now() - interval '2 minutes',
                    expires_at = now() + interval '13 minutes' WHERE user_id = ?
                """, userId);
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        String t2 = resetSender.awaitLatestToken(email, 2);
        assertNotEquals(t1, t2);
        assertEquals(400, postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + t1 + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());

        // Reissue #3 reaches max-requests-per-hour=3; #4 is silently blocked.
        jdbcTemplate.update("UPDATE password_reset_tokens SET created_at = created_at - interval '2 minutes' WHERE user_id = ?", userId);
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        String t3 = resetSender.awaitLatestToken(email, 3);
        jdbcTemplate.update("UPDATE password_reset_tokens SET created_at = created_at - interval '2 minutes' WHERE user_id = ?", userId);
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        Thread.sleep(150);
        assertEquals(3, resetSender.countResetEmails(email));

        // Simulate SMTP notice failure: password reset STILL succeeds atomically.
        resetSender.failNotice.set(true);

        // Concurrent 8-thread race on t3 -> strictly 1 succeeds, 7 fail.
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            HttpClient c = newCookieClient();
            String tc = fetchCsrf(c);
            String pw = "Concurrent-Reset-" + i + "-Pass!";
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return postJson(c, "/api/v1/auth/password-reset/confirm",
                        "{\"token\":\"" + t3 + "\",\"password\":\"" + pw + "\"}", tc).statusCode();
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        int ok = 0, fail = 0;
        for (Future<Integer> f : futures) {
            int code = f.get(10, TimeUnit.SECONDS);
            if (code == 200) ok++;
            else if (code == 400) fail++;
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(threads - 1, fail);
    }

    @Test
    void expiredTokenRejectedAndBoundedCleanupPreservesValidAndRecentTokens() throws Exception {
        String email = uniqueEmail("cleanup-reset");
        UUID userId = createVerifiedUser(email, OLD_PW);

        // Expired token rejected.
        HttpClient anon = newCookieClient();
        String csrf = fetchCsrf(anon);
        postJson(anon, "/api/v1/auth/password-reset/request", "{\"email\":\"" + email + "\"}", csrf);
        String expTok = resetSender.awaitLatestToken(email, 1);
        jdbcTemplate.update("""
                UPDATE password_reset_tokens SET created_at = now() - interval '3 hours',
                    expires_at = now() - interval '2 hours 45 minutes' WHERE user_id = ?
                """, userId);
        assertEquals(400, postJson(anon, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + expTok + "\",\"password\":\"" + NEW_PW + "\"}", csrf).statusCode());

        // Cleanup preserves still-valid & recent (<1h) rows, removes old (>2h) expired row.
        String hValid = "a".repeat(64);
        String hRecent = "b".repeat(64);
        jdbcTemplate.update("""
                INSERT INTO password_reset_tokens (token_id, user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, now() - interval '3 hours', now() + interval '10 minutes')
                """, UUID.randomUUID(), userId, hValid);
        jdbcTemplate.update("""
                INSERT INTO password_reset_tokens (token_id, user_id, token_hash, created_at, expires_at, consumed_at)
                VALUES (?, ?, ?, now() - interval '20 minutes', now() + interval '10 minutes', now() - interval '15 minutes')
                """, UUID.randomUUID(), userId, hRecent);

        var report = cloudMaintenanceService.runAll();
        assertTrue(report.expiredPasswordResetTokensDeleted() >= 1);
        List<String> remaining = jdbcTemplate.queryForList(
                "SELECT token_hash FROM password_reset_tokens WHERE user_id = ? ORDER BY token_hash",
                String.class, userId);
        assertEquals(List.of(hValid, hRecent), remaining);
        assertEquals(0, passwordResetService.cleanupExpiredTokensBatch());
    }

    private UUID createVerifiedUser(String email, String pw) {
        UUID userId = UUID.randomUUID();
        String hash = passwordHasher.encode(pw).value();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, account_status, role,
                    approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 'USER', 'APPROVED', TRUE, ?, ?, ?)
                """, userId, email, hash, now, now, now);
        jdbcTemplate.update("INSERT INTO storage_quotas (user_id) VALUES (?)", userId);
        return userId;
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> resp = get(client, "/api/v1/auth/csrf");
        assertEquals(200, resp.statusCode());
        return objectMapper.readTree(resp.body()).get("token").asText();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String body, String csrf) throws Exception {
        return postJsonWithHeader(client, path, body, csrf, null, null);
    }

    private HttpResponse<String> postJsonWithHeader(HttpClient client, String path, String body,
                                                    String csrf, String header, String val) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) b.header("X-XSRF-TOKEN", csrf);
        if (header != null && val != null) b.header(header, val);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String sha256Hex(String raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }
}
