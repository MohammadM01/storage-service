package com.objectstorage;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.objectstorage.identity.EmailVerificationEmailSender;
import com.objectstorage.identity.EmailVerificationService;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.maintenance.CloudMaintenanceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, EmailVerificationIntegrationTest.CapturingMailConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=true",
        "app.email-verification.required=true",
        "app.email-verification.enabled=true",
        "app.email-verification.token-ttl-minutes=30",
        "app.email-verification.resend-cooldown-seconds=60",
        "app.email-verification.max-resends-per-hour=3",
        "app.email-verification.resend-ip-max-per-hour=50",
        "app.email-verification.confirm-ip-max-per-15m=50",
        "app.email-verification.public-base-url=https://obstrix-trusted.example"
})
class EmailVerificationIntegrationTest {

    private static final String ATTACKER_PW = "Attacker-Old-Password-99!";
    private static final String OWNER_PW = "Real-Owner-Strong-Pass-42!";

    @TestConfiguration
    static class CapturingMailConfig {
        @Bean
        @Primary
        CapturingEmailSender capturingEmailSender() {
            return new CapturingEmailSender();
        }
    }

    static class CapturingEmailSender implements EmailVerificationEmailSender {
        final Map<String, List<String>> sentUrlsByEmail = new ConcurrentHashMap<>();
        final AtomicBoolean failNext = new AtomicBoolean(false);

        @Override
        public void sendVerificationEmail(String recipientEmail, String verificationUrl, Duration tokenTtl) {
            if (failNext.get()) {
                throw new RuntimeException("Simulated SMTP outage");
            }
            sentUrlsByEmail.computeIfAbsent(recipientEmail, k -> new ArrayList<>()).add(verificationUrl);
        }

        void reset() {
            sentUrlsByEmail.clear();
            failNext.set(false);
        }

        int countFor(String email) {
            List<String> urls = sentUrlsByEmail.get(email);
            return urls == null ? 0 : urls.size();
        }

        String latestTokenFor(String email) {
            List<String> urls = sentUrlsByEmail.get(email);
            assertNotNull(urls, "Expected verification email for " + email);
            assertFalse(urls.isEmpty());
            String lastUrl = urls.get(urls.size() - 1);
            // Must use trusted configured public-base-url AND URL fragment (#token=...), never query param.
            assertTrue(lastUrl.startsWith("https://obstrix-trusted.example/verify-email#token="),
                    "URL must use trusted public-base-url with #token= fragment, got: " + lastUrl);
            String raw = lastUrl.substring(lastUrl.indexOf("#token=") + 7);
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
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
    private CapturingEmailSender mailSender;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private EmailVerificationService emailVerificationService;

    @Autowired
    private CloudMaintenanceService cloudMaintenanceService;

    @BeforeEach
    void resetState() {
        rateLimiter.clearAll();
        mailSender.reset();
    }

    @Test
    void emailFirstRegistrationIgnoresSuppliedPasswordAndCompletesWithOwnerPasswordAndApproval() throws Exception {
        String email = uniqueEmail("email-first");
        HttpClient anon = newCookieClient();
        String csrf = fetchCsrf(anon);

        // Even if caller supplies a password during registration, it must be IGNORED (never usable).
        HttpResponse<String> regResp = postJsonWithExtraHeader(
                anon, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}",
                csrf, "X-Forwarded-Host", "evil.example");
        assertEquals(202, regResp.statusCode());
        JsonNode regJson = objectMapper.readTree(regResp.body());
        assertFalse(regJson.get("emailVerified").asBoolean());
        assertTrue(regJson.get("verificationEmailSent").asBoolean());
        assertTrue(regJson.get("userId").isNull(), "Neutral 202 must not expose userId");

        // Stored hash must be unusable sentinel, raw token must never be stored.
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM users WHERE email = ?", UUID.class, email);
        String storedHash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE user_id = ?", String.class, userId);
        assertEquals("!UNSET!", storedHash);

        String rawToken = mailSender.latestTokenFor(email);
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM email_verification_tokens WHERE token_hash = ?", Integer.class, rawToken));

        // Login with attacker-supplied password MUST fail (401).
        assertEquals(401, postJson(anon, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf).statusCode());

        // Admin cannot approve unverified account (409 EMAIL_NOT_VERIFIED).
        HttpClient adminClient = createVerifiedApprovedAdmin(uniqueEmail("admin-gate"));
        String adminCsrf = fetchCsrf(adminClient);
        HttpResponse<String> prematureApprove = postJson(
                adminClient, "/api/v1/admin/users/" + userId + "/approve", "{}", adminCsrf);
        assertEquals(409, prematureApprove.statusCode());
        assertEquals("EMAIL_NOT_VERIFIED", objectMapper.readTree(prematureApprove.body()).get("errorCode").asText());

        // Confirm requires CSRF.
        assertEquals(403, postJson(newCookieClient(), "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + OWNER_PW + "\"}", null).statusCode());

        // Owner claims account and establishes their password.
        HttpResponse<String> confirmResp = postJson(
                anon, "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + OWNER_PW + "\"}", csrf);
        assertEquals(200, confirmResp.statusCode());
        assertEquals("PENDING_APPROVAL", objectMapper.readTree(confirmResp.body()).get("approvalStatus").asText());
        assertEquals("no-referrer", confirmResp.headers().firstValue("Referrer-Policy").orElse(""));

        // Replay must fail and never leak raw token.
        HttpResponse<String> replayResp = postJson(
                anon, "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + rawToken + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf);
        assertEquals(400, replayResp.statusCode());
        assertEquals("INVALID_OR_EXPIRED_TOKEN", objectMapper.readTree(replayResp.body()).get("errorCode").asText());
        assertFalse(replayResp.body().contains(rawToken));

        // Attacker password still rejected; owner password succeeds and stays PENDING_APPROVAL.
        assertEquals(401, postJson(anon, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf).statusCode());
        HttpClient ownerClient = newCookieClient();
        String ownerCsrf = fetchCsrf(ownerClient);
        HttpResponse<String> loginResp = postJson(ownerClient, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + OWNER_PW + "\"}", ownerCsrf);
        assertEquals(200, loginResp.statusCode());
        assertTrue(objectMapper.readTree(loginResp.body()).get("emailVerified").asBoolean());
        assertEquals(403, get(ownerClient, "/api/v1/files").statusCode());

        // Duplicate registration on ALREADY-VERIFIED account must NOT reset password or send email.
        int countBefore = mailSender.countFor(email);
        String hashBefore = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE user_id = ?", String.class, userId);
        HttpResponse<String> dupVerified = postJson(anon, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf);
        assertEquals(202, dupVerified.statusCode());
        assertEquals(countBefore, mailSender.countFor(email), "Verified account must not receive claim email");
        assertEquals(hashBefore, jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE user_id = ?", String.class, userId));

        // Admin approves -> owner can now access storage.
        assertEquals(200, postJson(adminClient, "/api/v1/admin/users/" + userId + "/approve", "{}", adminCsrf).statusCode());
        assertEquals(200, get(ownerClient, "/api/v1/quota").statusCode());

        // Zero token leakage into activity/audit tables.
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity_events WHERE COALESCE(display_name,'') LIKE ? OR COALESCE(error_code,'') LIKE ?",
                Integer.class, "%" + rawToken + "%", "%" + rawToken + "%"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_logs WHERE COALESCE(reason,'') LIKE ?",
                Integer.class, "%" + rawToken + "%"));
    }

    @Test
    void legacyPreRegisteredAttackerCannotSignInOrKeepSessionAfterOwnerClaimsAccount() throws Exception {
        String email = uniqueEmail("prereg-victim");
        registerEmailOnly(email);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM users WHERE email = ?", UUID.class, email);

        // Simulate legacy pre-Phase-05.2 pre-registered unverified account WITH attacker password + active session.
        String attackerHash = passwordHasher.encode(ATTACKER_PW).value();
        jdbcTemplate.update("UPDATE users SET password_hash = ? WHERE user_id = ?", attackerHash, userId);

        HttpClient attackerClient = newCookieClient();
        String aCsrf = fetchCsrf(attackerClient);
        assertEquals(200, postJson(attackerClient, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", aCsrf).statusCode());
        assertEquals(403, get(attackerClient, "/api/v1/files").statusCode());

        // Victim claims account via fresh verification link and sets owner password.
        String token = mailSender.latestTokenFor(email);
        HttpClient victimClient = newCookieClient();
        String vCsrf = fetchCsrf(victimClient);
        assertEquals(200, postJson(victimClient, "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + token + "\",\"password\":\"" + OWNER_PW + "\"}", vCsrf).statusCode());

        // 1. Attacker's existing session is DEAD immediately (401).
        assertEquals(401, get(attackerClient, "/api/v1/auth/me").statusCode());
        // 2. Attacker CANNOT sign in again with old attacker password (401).
        String aCsrf2 = fetchCsrf(attackerClient);
        assertEquals(401, postJson(attackerClient, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", aCsrf2).statusCode());
        // 3. Victim signs in cleanly with their chosen password (200).
        assertEquals(200, postJson(victimClient, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + OWNER_PW + "\"}", vCsrf).statusCode());
    }

    @Test
    void expiredTokenAndConcurrentClaimsAllowStrictlyOneWinner() throws Exception {
        // 1. Expired token rejected.
        String expEmail = uniqueEmail("expired");
        registerEmailOnly(expEmail);
        String expToken = mailSender.latestTokenFor(expEmail);
        jdbcTemplate.update("""
                UPDATE email_verification_tokens
                SET created_at = now() - interval '60 minutes',
                    expires_at = now() - interval '30 minutes'
                WHERE user_id = (SELECT user_id FROM users WHERE email = ?)
                """, expEmail);

        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);
        assertEquals(400, postJson(client, "/api/v1/auth/email-verification/confirm",
                "{\"token\":\"" + expToken + "\",\"password\":\"" + OWNER_PW + "\"}", csrf).statusCode());

        // 2. Duplicate registration on existing unverified email reissues fresh token & invalidates old one.
        jdbcTemplate.update("""
                UPDATE email_verification_tokens
                SET created_at = now() - interval '2 minutes',
                    expires_at = now() + interval '28 minutes'
                WHERE user_id = (SELECT user_id FROM users WHERE email = ?)
                """, expEmail);
        assertEquals(202, postJson(client, "/api/v1/auth/register", "{\"email\":\"" + expEmail + "\"}", csrf).statusCode());
        String freshToken = mailSender.latestTokenFor(expEmail);
        assertNotEquals(expToken, freshToken);

        // 3. Concurrent claims: 8 threads race on freshToken -> strictly 1 returns 200, 7 return 400.
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            HttpClient c = newCookieClient();
            String tc = fetchCsrf(c);
            String pw = "Owner-Concurrent-" + i + "-Pass!";
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return postJson(c, "/api/v1/auth/email-verification/confirm",
                        "{\"token\":\"" + freshToken + "\",\"password\":\"" + pw + "\"}", tc).statusCode();
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        int ok = 0;
        int rejected = 0;
        for (Future<Integer> f : futures) {
            int code = f.get(10, TimeUnit.SECONDS);
            if (code == 200) ok++;
            else if (code == 400) rejected++;
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(threads - 1, rejected);
    }

    @Test
    void resendCooldownHourlyCapAntiEnumerationSmtpFailureAndAdminGate() throws Exception {
        // 1. SMTP failure does not rollback account creation; resend recovers later.
        String smtpEmail = uniqueEmail("smtp-down");
        mailSender.failNext.set(true);
        HttpClient c = newCookieClient();
        String csrf = fetchCsrf(c);
        HttpResponse<String> regResp = postJson(c, "/api/v1/auth/register",
                "{\"email\":\"" + smtpEmail + "\"}", csrf);
        assertEquals(202, regResp.statusCode());
        assertFalse(objectMapper.readTree(regResp.body()).get("verificationEmailSent").asBoolean());

        // Anonymous resend returns identical neutral 202 for unknown and existing emails.
        HttpResponse<String> anonUnknown = postJson(c, "/api/v1/auth/email-verification/resend",
                "{\"email\":\"" + uniqueEmail("nobody") + "\"}", csrf);
        HttpResponse<String> anonExisting = postJson(c, "/api/v1/auth/email-verification/resend",
                "{\"email\":\"" + smtpEmail + "\"}", csrf);
        assertEquals(202, anonUnknown.statusCode());
        assertEquals(202, anonExisting.statusCode());
        assertEquals(
                objectMapper.readTree(anonUnknown.body()).get("message").asText(),
                objectMapper.readTree(anonExisting.body()).get("message").asText());

        // 2. Unverified ADMIN blocked from both /api/v1/admin/overview and /api/v1/files (403 EMAIL_NOT_VERIFIED).
        String adminEmail = uniqueEmail("unv-admin");
        registerEmailOnly(adminEmail);
        String adminHash = passwordHasher.encode(OWNER_PW).value();
        jdbcTemplate.update("""
                UPDATE users SET role = 'ADMIN', approval_status = 'APPROVED',
                    password_hash = ?, email_verified = FALSE, email_verified_at = NULL
                WHERE email = ?
                """, adminHash, adminEmail);
        HttpClient adminClient = newCookieClient();
        String ac = fetchCsrf(adminClient);
        assertEquals(200, postJson(adminClient, "/api/v1/auth/login",
                "{\"email\":\"" + adminEmail + "\",\"password\":\"" + OWNER_PW + "\"}", ac).statusCode());
        HttpResponse<String> adminOv = get(adminClient, "/api/v1/admin/overview");
        assertEquals(403, adminOv.statusCode());
        assertEquals("EMAIL_NOT_VERIFIED", objectMapper.readTree(adminOv.body()).get("errorCode").asText());
        assertEquals(403, get(adminClient, "/api/v1/files").statusCode());
        assertEquals(200, get(adminClient, "/api/v1/auth/me").statusCode());

        // Authenticated resend enforces 60s cooldown (429 RESEND_COOLDOWN + Retry-After).
        String ac2 = fetchCsrf(adminClient);
        HttpResponse<String> cdResp = postJson(adminClient, "/api/v1/auth/email-verification/resend", "{}", ac2);
        assertEquals(429, cdResp.statusCode());
        assertEquals("RESEND_COOLDOWN", objectMapper.readTree(cdResp.body()).get("errorCode").asText());
        assertTrue(cdResp.headers().firstValue("Retry-After").isPresent());
    }

    @Test
    void boundedCleanupNeverDeletesValidOrRecentRateLimitTokens() throws Exception {
        String email = uniqueEmail("cleanup");
        registerEmailOnly(email);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM users WHERE email = ?", UUID.class, email);
        jdbcTemplate.update("DELETE FROM email_verification_tokens WHERE user_id = ?", userId);

        String hOldExpired = "1".repeat(64);
        String hOldConsumed = "2".repeat(64);
        String hStillValid = "3".repeat(64);
        String hRecentConsumed = "4".repeat(64);

        jdbcTemplate.update("""
                INSERT INTO email_verification_tokens (token_id, user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, now() - interval '3 hours', now() - interval '2 hours 30 minutes')
                """, UUID.randomUUID(), userId, hOldExpired);
        jdbcTemplate.update("""
                INSERT INTO email_verification_tokens (token_id, user_id, token_hash, created_at, expires_at, consumed_at)
                VALUES (?, ?, ?, now() - interval '3 hours', now() - interval '2 hours 30 minutes', now() - interval '2 hours 45 minutes')
                """, UUID.randomUUID(), userId, hOldConsumed);
        // Still-valid token created >2h ago (e.g., long TTL) MUST NEVER be deleted!
        jdbcTemplate.update("""
                INSERT INTO email_verification_tokens (token_id, user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, now() - interval '3 hours', now() + interval '20 minutes')
                """, UUID.randomUUID(), userId, hStillValid);
        // Recent consumed token (<1h) MUST be preserved for cooldown/hourly limits!
        jdbcTemplate.update("""
                INSERT INTO email_verification_tokens (token_id, user_id, token_hash, created_at, expires_at, consumed_at)
                VALUES (?, ?, ?, now() - interval '20 minutes', now() + interval '10 minutes', now() - interval '15 minutes')
                """, UUID.randomUUID(), userId, hRecentConsumed);

        var report = cloudMaintenanceService.runAll();
        assertTrue(report.expiredVerificationTokensDeleted() >= 2);

        List<String> remaining = jdbcTemplate.queryForList(
                "SELECT token_hash FROM email_verification_tokens WHERE user_id = ? ORDER BY token_hash",
                String.class, userId);
        assertEquals(List.of(hStillValid, hRecentConsumed), remaining);
        assertEquals(0, emailVerificationService.cleanupExpiredTokensBatch());
    }

    @Test
    void duplicateRegistrationDoesNotLogEmailsRespectsCooldownAndHourlyCapAndUnsetLoginReturnsGeneric401() throws Exception {
        String email = uniqueEmail("no-leak");
        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);

        // Attach Logback appender to Hibernate JDBC error logger to prove zero email leakage on duplicate/concurrent signup.
        Logger jdbcErrorLogger = (Logger) LoggerFactory.getLogger("org.hibernate.orm.jdbc.error");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        jdbcErrorLogger.addAppender(appender);
        try {
            // Concurrent 6-thread registration for the exact same email -> strictly 1 user, 1 email, ZERO duplicate-key logs.
            int threads = 6;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                HttpClient c = newCookieClient();
                String tc = fetchCsrf(c);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return postJson(c, "/api/v1/auth/register", "{\"email\":\"" + email + "\"}", tc).statusCode();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Integer> f : futures) {
                assertEquals(202, f.get(10, TimeUnit.SECONDS));
            }
            pool.shutdownNow();

            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM users WHERE email = ?", Integer.class, email));
            assertEquals(1, mailSender.countFor(email),
                    "Concurrent duplicate registration must not bypass 60s cooldown");

            // Repeated sequential registrations inside 60s cooldown send ZERO extra emails.
            assertEquals(202, postJson(client, "/api/v1/auth/register", "{\"email\":\"" + email + "\"}", csrf).statusCode());
            assertEquals(202, postJson(client, "/api/v1/auth/register", "{\"email\":\"" + email + "\"}", csrf).statusCode());
            assertEquals(1, mailSender.countFor(email), "Repeated registration must respect 60s cooldown");

            // Verify zero Hibernate/PostgreSQL log entries mention the email or 23505.
            boolean leaked = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(msg -> msg.contains(email) || msg.contains("uq_users_email") || msg.contains("23505"));
            assertFalse(leaked, "Duplicate registration must never leak email or 23505 in Hibernate JDBC logs");
        } finally {
            jdbcErrorLogger.detachAppender(appender);
            appender.stop();
        }

        // Clear IP rate-limiter window so we isolate and verify the per-account hourly cap (3/hr).
        rateLimiter.clearAll();
        // Backdate past cooldown to consume hourly cap (max-resends-per-hour=3) via repeated POST /register.
        for (int expectedCount = 2; expectedCount <= 3; expectedCount++) {
            jdbcTemplate.update("""
                    UPDATE email_verification_tokens
                    SET created_at = created_at - interval '2 minutes'
                    WHERE user_id = (SELECT user_id FROM users WHERE email = ?)
                    """, email);
            assertEquals(202, postJson(client, "/api/v1/auth/register", "{\"email\":\"" + email + "\"}", csrf).statusCode());
            assertEquals(expectedCount, mailSender.countFor(email));
        }
        // Call #4 past cooldown MUST be blocked silently by hourly cap (zero extra emails sent).
        jdbcTemplate.update("""
                UPDATE email_verification_tokens
                SET created_at = created_at - interval '2 minutes'
                WHERE user_id = (SELECT user_id FROM users WHERE email = ?)
                """, email);
        assertEquals(202, postJson(client, "/api/v1/auth/register", "{\"email\":\"" + email + "\"}", csrf).statusCode());
        assertEquals(3, mailSender.countFor(email), "Repeated registration must not bypass hourly resend limit");

        // Login against !UNSET! account must match unknown-email generic 401 response (no 500, no enumeration).
        HttpResponse<String> unsetLogin = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf);
        HttpResponse<String> unknownLogin = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + uniqueEmail("unknown") + "\",\"password\":\"" + ATTACKER_PW + "\"}", csrf);
        assertEquals(401, unsetLogin.statusCode());
        assertEquals(401, unknownLogin.statusCode());
        JsonNode u1 = objectMapper.readTree(unsetLogin.body());
        JsonNode u2 = objectMapper.readTree(unknownLogin.body());
        assertEquals("INVALID_CREDENTIALS", u1.get("errorCode").asText());
        assertEquals(u2.get("errorCode").asText(), u1.get("errorCode").asText());
        assertEquals(u2.get("detail").asText(), u1.get("detail").asText());
        assertFalse(unsetLogin.body().contains("UNSET"));
    }

    private HttpClient createVerifiedApprovedAdmin(String email) throws Exception {
        registerEmailOnly(email);
        String hash = passwordHasher.encode(OWNER_PW).value();
        jdbcTemplate.update("""
                UPDATE users
                SET role = 'ADMIN', approval_status = 'APPROVED', password_hash = ?,
                    email_verified = TRUE, email_verified_at = GREATEST(created_at, ?)
                WHERE email = ?
                """, hash, Timestamp.from(Instant.now()), email);
        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + OWNER_PW + "\"}", csrf).statusCode());
        return client;
    }

    private void registerEmailOnly(String email) throws Exception {
        HttpClient c = newCookieClient();
        String csrf = fetchCsrf(c);
        HttpResponse<String> resp = postJson(c, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\"}", csrf);
        assertEquals(202, resp.statusCode(), "Registration failed: " + resp.body());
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
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String body, String csrf) throws Exception {
        return postJsonWithExtraHeader(client, path, body, csrf, null, null);
    }

    private HttpResponse<String> postJsonWithExtraHeader(HttpClient client, String path, String body,
                                                         String csrf, String headerName, String headerValue) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) b.header("X-XSRF-TOKEN", csrf);
        if (headerName != null && headerValue != null) b.header(headerName, headerValue);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }
}
