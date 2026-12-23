package com.objectstorage;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.identity.MfaNotificationSender;
import com.objectstorage.identity.MfaService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.PasswordResetEmailSender;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, MfaIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=false",
        "app.email-verification.required=true",
        "app.email-verification.enabled=true",
        "app.email-verification.public-base-url=https://obstrix-mfa.example",
        "app.password-reset.enabled=true",
        "app.password-reset.resend-cooldown-seconds=60",
        "app.password-reset.max-requests-per-hour=5",
        "app.mfa.enabled=true",
        "app.mfa.issuer=OBSTRIX",
        "app.mfa.encryption-key-id=k1",
        "app.mfa.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.mfa.enrollment-ttl-minutes=10",
        "app.mfa.challenge-ttl-minutes=5",
        "app.mfa.challenge-max-attempts=5"
})
class MfaIntegrationTest {

    private static final String PW = "Strong-Mfa-Password-123!";
    private static final String NEW_PW = "Rotated-Mfa-Password-456!";
    private static final Duration TOTP_PERIOD = Duration.ofSeconds(30);
    private static final TimeBasedOneTimePasswordGenerator TOTP = createTotpGenerator();

    private static TimeBasedOneTimePasswordGenerator createTotpGenerator() {
        try {
            return new TimeBasedOneTimePasswordGenerator(TOTP_PERIOD, 6, "HmacSHA1");
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.now());
        }

        @Bean
        @Primary
        CapturingMfaNoticeSender capturingMfaNoticeSender() {
            return new CapturingMfaNoticeSender();
        }

        @Bean
        @Primary
        CapturingResetSender capturingResetSender() {
            return new CapturingResetSender();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void set(Instant instant) {
            current.set(instant);
        }

        void advance(Duration duration) {
            current.updateAndGet(i -> i.plus(duration));
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(current.get(), zone); }
        @Override public Instant instant() { return current.get(); }
    }

    static class CapturingMfaNoticeSender implements MfaNotificationSender {
        final Map<String, List<String>> notices = new ConcurrentHashMap<>();

        @Override
        public void sendMfaEventNotification(String recipientEmail, String eventSummary,
                                             String eventDetail, Instant occurredAt) {
            notices.computeIfAbsent(recipientEmail, k -> new CopyOnWriteArrayList<>()).add(eventSummary);
        }

        void clear() { notices.clear(); }

        void awaitNoticeCount(String email, int expected) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                if (notices.getOrDefault(email, List.of()).size() >= expected) return;
                Thread.sleep(50);
            }
            throw new AssertionError("Timed out waiting for " + expected + " MFA notice(s) for " + email);
        }
    }

    static class CapturingResetSender implements PasswordResetEmailSender {
        final Map<String, List<String>> resetUrls = new ConcurrentHashMap<>();

        @Override
        public void sendPasswordResetEmail(String recipientEmail, String resetUrl, Duration tokenTtl) {
            resetUrls.computeIfAbsent(recipientEmail, k -> new CopyOnWriteArrayList<>()).add(resetUrl);
        }

        @Override
        public void sendPasswordChangedNotification(String recipientEmail, Instant changedAt) {
        }

        void clear() { resetUrls.clear(); }

        String awaitLatestToken(String email) throws InterruptedException {
            for (int i = 0; i < 60; i++) {
                List<String> list = resetUrls.get(email);
                if (list != null && !list.isEmpty()) {
                    String url = list.get(list.size() - 1);
                    return URLDecoder.decode(url.substring(url.indexOf("#token=") + 7), StandardCharsets.UTF_8);
                }
                Thread.sleep(50);
            }
            throw new AssertionError("Timed out waiting for reset link for " + email);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PasswordHasher passwordHasher;
    @Autowired InMemoryRateLimiter rateLimiter;
    @Autowired ObjectMapper objectMapper;
    @Autowired MutableClock clock;
    @Autowired CapturingMfaNoticeSender mfaNotices;
    @Autowired CapturingResetSender resetSender;
    @Autowired MfaService mfaService;
    @Autowired CloudMaintenanceService maintenanceService;

    @BeforeEach
    void resetState() {
        rateLimiter.clearAll();
        mfaNotices.clear();
        resetSender.clear();
        clock.set(Instant.now());
    }

    @Test
    void fullEnrollmentEncryptionAtRestLoginReplayAndDisableFlow() throws Exception {
        String email = uniqueEmail("mfa-flow");
        UUID userId = createUser(email, PW, "USER", "APPROVED", true);

        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cm).build();
        String csrf = fetchCsrf(client);

        // Non-MFA user login succeeds immediately with mfaRequired=false.
        HttpResponse<String> initialLogin = postJson(client, "/api/v1/auth/login",
                loginBody(email, PW), csrf);
        assertEquals(200, initialLogin.statusCode());
        assertFalse(objectMapper.readTree(initialLogin.body()).get("mfaRequired").asBoolean());

        csrf = fetchCsrf(client);
        // Wrong password cannot start enrollment.
        assertEquals(401, postJson(client, "/api/v1/auth/mfa/enroll/start",
                "{\"password\":\"Wrong-Password-1!\"}", csrf).statusCode());

        // Start enrollment with fresh password confirmation.
        HttpResponse<String> start = postJson(client, "/api/v1/auth/mfa/enroll/start",
                "{\"password\":\"" + PW + "\"}", csrf);
        assertEquals(200, start.statusCode());
        JsonNode startJson = objectMapper.readTree(start.body());
        String manualKey = startJson.get("manualKey").asText();
        String otpauthUri = startJson.get("otpauthUri").asText();
        assertTrue(otpauthUri.startsWith("otpauth://totp/OBSTRIX:"));
        assertTrue(otpauthUri.contains("issuer=OBSTRIX"));
        byte[] secretBytes = decodeBase32(manualKey);
        assertEquals(20, secretBytes.length);

        // Verify AES-256-GCM ciphertext at rest differs from raw and Base32 secret.
        Map<String, Object> dbRow = jdbcTemplate.queryForMap(
                "SELECT status, encrypted_secret, nonce, encryption_key_id FROM user_mfa_totp WHERE user_id = ?",
                userId);
        assertEquals("PENDING", dbRow.get("status"));
        assertEquals("k1", dbRow.get("encryption_key_id"));
        byte[] ciphertext = (byte[]) dbRow.get("encrypted_secret");
        byte[] nonce = (byte[]) dbRow.get("nonce");
        assertEquals(12, nonce.length);
        assertFalse(Arrays.equals(secretBytes, ciphertext));
        assertFalse(new String(ciphertext, StandardCharsets.ISO_8859_1).contains(manualKey));

        // Wrong OTP rejected during confirmation.
        assertEquals(400, postJson(client, "/api/v1/auth/mfa/enroll/confirm",
                "{\"otpCode\":\"000000\"}", csrf).statusCode());

        // Confirm enrollment with valid TOTP code; 10 unique recovery codes returned once.
        String enrollOtp = totpAt(secretBytes, clock.instant());
        HttpResponse<String> confirm = postJson(client, "/api/v1/auth/mfa/enroll/confirm",
                "{\"otpCode\":\"" + enrollOtp + "\"}", csrf);
        assertEquals(200, confirm.statusCode());
        List<String> recoveryCodes = readCodes(confirm.body());
        assertEquals(10, recoveryCodes.size());
        assertEquals(10, new HashSet<>(recoveryCodes).size());
        mfaNotices.awaitNoticeCount(email, 1);

        // Status never exposes secret or recovery codes.
        String statusBody = get(client, "/api/v1/auth/mfa/status").body();
        assertTrue(statusBody.contains("\"enabled\":true"));
        assertFalse(statusBody.contains(manualKey));
        assertFalse(statusBody.contains(recoveryCodes.get(0)));
        assertFalse(statusBody.contains("otpauth://"));

        // Audit events never contain OTP, secret, or recovery codes.
        String auditBlob = jdbcTemplate.queryForList(
                "SELECT COALESCE(detail_code,'') FROM mfa_audit_events WHERE user_id = ?",
                String.class, userId).toString();
        assertFalse(auditBlob.contains(manualKey));
        assertFalse(auditBlob.contains(enrollOtp));
        assertFalse(auditBlob.contains(recoveryCodes.get(0)));

        // Sign out and attempt MFA login.
        assertEquals(204, postJson(client, "/api/v1/auth/logout", "{}", csrf).statusCode());

        CookieManager loginCm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient loginClient = HttpClient.newBuilder().cookieHandler(loginCm).build();
        String preCsrf = fetchCsrf(loginClient);
        HttpResponse<String> step1 = postJson(loginClient, "/api/v1/auth/login",
                loginBody(email, PW), preCsrf);
        assertEquals(200, step1.statusCode());
        JsonNode step1Json = objectMapper.readTree(step1.body());
        assertTrue(step1Json.get("mfaRequired").asBoolean());
        String challengeId = step1Json.get("challengeId").asText();
        String challengeSessionCookie = sessionCookieValue(loginCm);
        assertNotNull(challengeSessionCookie);

        // Protected APIs MUST be blocked until MFA challenge completes.
        assertEquals(401, get(loginClient, "/api/v1/auth/me").statusCode());
        assertEquals(401, get(loginClient, "/api/v1/files").statusCode());

        // Different browser session cannot redeem someone else's challenge.
        HttpClient attacker = newCookieClient();
        String attackerCsrf = fetchCsrf(attacker);
        clock.advance(Duration.ofSeconds(31));
        String freshOtp = totpAt(secretBytes, clock.instant());
        assertEquals(401, postJson(attacker, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + challengeId + "\",\"otpCode\":\"" + freshOtp + "\"}",
                attackerCsrf).statusCode());

        // Replaying the enrollment OTP in the same time step (wait: rollback clock -31s -> enrollment step) fails.
        clock.advance(Duration.ofSeconds(-31));
        String postChallengeCsrf = fetchCsrf(loginClient);
        HttpResponse<String> replay = postJson(loginClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + challengeId + "\",\"otpCode\":\"" + enrollOtp + "\"}",
                postChallengeCsrf);
        assertEquals(400, replay.statusCode());
        assertEquals("INVALID_OTP", objectMapper.readTree(replay.body()).get("errorCode").asText());

        // Expired step (beyond +/-1 step) fails.
        String expiredOtp = totpAt(secretBytes, clock.instant().minus(Duration.ofSeconds(90)));
        assertEquals(400, postJson(loginClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + challengeId + "\",\"otpCode\":\"" + expiredOtp + "\"}",
                postChallengeCsrf).statusCode());

        // Valid fresh OTP completes login AND rotates session ID.
        clock.advance(Duration.ofSeconds(31));
        HttpResponse<String> step2 = postJson(loginClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + challengeId + "\",\"otpCode\":\"" + freshOtp + "\"}",
                postChallengeCsrf);
        assertEquals(200, step2.statusCode());
        assertFalse(objectMapper.readTree(step2.body()).get("mfaRequired").asBoolean());
        String authedSessionCookie = sessionCookieValue(loginCm);
        assertNotEquals(challengeSessionCookie, authedSessionCookie, "Session ID must rotate after MFA");
        assertEquals(200, get(loginClient, "/api/v1/auth/me").statusCode());

        // Disable requires password + valid OTP or recovery code; disable via recovery code works.
        String authedCsrf = fetchCsrf(loginClient);
        assertEquals(400, postJson(loginClient, "/api/v1/auth/mfa/disable",
                "{\"password\":\"" + PW + "\"}", authedCsrf).statusCode());
        assertEquals(401, postJson(loginClient, "/api/v1/auth/mfa/disable",
                "{\"password\":\"Wrong!\",\"recoveryCode\":\"" + recoveryCodes.get(0) + "\"}",
                authedCsrf).statusCode());
        assertEquals(204, postJson(loginClient, "/api/v1/auth/mfa/disable",
                "{\"password\":\"" + PW + "\",\"recoveryCode\":\"" + recoveryCodes.get(0) + "\"}",
                authedCsrf).statusCode());
        mfaNotices.awaitNoticeCount(email, 2);

        // After disable, password-only login works again.
        HttpClient postDisable = newCookieClient();
        String pdCsrf = fetchCsrf(postDisable);
        HttpResponse<String> pdLogin = postJson(postDisable, "/api/v1/auth/login",
                loginBody(email, PW), pdCsrf);
        assertEquals(200, pdLogin.statusCode());
        assertFalse(objectMapper.readTree(pdLogin.body()).get("mfaRequired").asBoolean());
    }

    @Test
    void concurrentOtpConsumptionAllowsExactlyOneWinnerAndRecoveryRegenerationRevokesOldCodes() throws Exception {
        String email = uniqueEmail("mfa-race");
        UUID userId = createUser(email, PW, "USER", "APPROVED", true);
        EnrolledAccount enrolled = enrollViaApi(email, PW);

        // Advance past enrollment time step so next OTP is fresh.
        clock.advance(Duration.ofSeconds(35));
        String otp = totpAt(enrolled.secretBytes(), clock.instant());

        // Open two distinct challenge sessions for the same account.
        HttpClient c1 = newCookieClient();
        String csrf1 = fetchCsrf(c1);
        String ch1 = objectMapper.readTree(postJson(c1, "/api/v1/auth/login", loginBody(email, PW), csrf1).body())
                .get("challengeId").asText();

        HttpClient c2 = newCookieClient();
        String csrf2 = fetchCsrf(c2);
        String ch2 = objectMapper.readTree(postJson(c2, "/api/v1/auth/login", loginBody(email, PW), csrf2).body())
                .get("challengeId").asText();

        // Notice creating ch2 invalidated ch1 — test simultaneous verification against a single challenge too,
        // plus verify ch1 is invalidated!
        assertEquals(401, postJson(c1, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + ch1 + "\",\"otpCode\":\"" + otp + "\"}", csrf1).statusCode());

        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                gate.await();
                return postJson(c2, "/api/v1/auth/mfa/verify",
                        "{\"challengeId\":\"" + ch2 + "\",\"otpCode\":\"" + otp + "\"}", csrf2).statusCode();
            });
            Future<Integer> f2 = pool.submit(() -> {
                gate.await();
                return postJson(c2, "/api/v1/auth/mfa/verify",
                        "{\"challengeId\":\"" + ch2 + "\",\"otpCode\":\"" + otp + "\"}", csrf2).statusCode();
            });
            gate.countDown();
            List<Integer> statuses = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertEquals(1, statuses.stream().filter(s -> s == 200).count(),
                    "Exactly one concurrent MFA verification may succeed, got: " + statuses);
        } finally {
            pool.shutdownNow();
        }

        // Regenerate recovery codes; verify previous session is revoked and old codes fail.
        clock.advance(Duration.ofSeconds(35));
        String regenOtp = totpAt(enrolled.secretBytes(), clock.instant());
        String authedCsrf = fetchCsrf(c2);
        HttpResponse<String> regen = postJson(c2, "/api/v1/auth/mfa/recovery-codes/regenerate",
                "{\"password\":\"" + PW + "\",\"otpCode\":\"" + regenOtp + "\"}", authedCsrf);
        assertEquals(200, regen.statusCode());
        List<String> newCodes = readCodes(regen.body());
        assertEquals(10, newCodes.size());
        assertFalse(newCodes.contains(enrolled.recoveryCodes().get(0)));

        // Login with old recovery code fails; new recovery code succeeds once and cannot be replayed.
        HttpClient recClient = newCookieClient();
        String recCsrf = fetchCsrf(recClient);
        String recCh = objectMapper.readTree(postJson(recClient, "/api/v1/auth/login", loginBody(email, PW), recCsrf).body())
                .get("challengeId").asText();
        assertEquals(400, postJson(recClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + recCh + "\",\"recoveryCode\":\"" + enrolled.recoveryCodes().get(0) + "\"}",
                recCsrf).statusCode());
        assertEquals(200, postJson(recClient, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + recCh + "\",\"recoveryCode\":\"" + newCodes.get(0) + "\"}",
                recCsrf).statusCode());

        // Replaying the consumed recovery code must fail.
        HttpClient replayRec = newCookieClient();
        String rpCsrf = fetchCsrf(replayRec);
        String rpCh = objectMapper.readTree(postJson(replayRec, "/api/v1/auth/login", loginBody(email, PW), rpCsrf).body())
                .get("challengeId").asText();
        assertEquals(400, postJson(replayRec, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + rpCh + "\",\"recoveryCode\":\"" + newCodes.get(0) + "\"}",
                rpCsrf).statusCode());

        assertEquals(9, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mfa_recovery_codes WHERE user_id = ? AND consumed_at IS NULL",
                Integer.class, userId));
    }

    @Test
    void challengeExpiryLockoutPasswordResetPreservationAdminMfaAndCleanup() throws Exception {
        // Unverified account cannot enroll in MFA.
        String unvEmail = uniqueEmail("mfa-unv");
        createUser(unvEmail, PW, "USER", "APPROVED", false);
        HttpClient unvClient = newCookieClient();
        String unvCsrf = fetchCsrf(unvClient);
        assertEquals(200, postJson(unvClient, "/api/v1/auth/login", loginBody(unvEmail, PW), unvCsrf).statusCode());
        unvCsrf = fetchCsrf(unvClient);
        assertEquals(403, postJson(unvClient, "/api/v1/auth/mfa/enroll/start",
                "{\"password\":\"" + PW + "\"}", unvCsrf).statusCode());

        // Admin with MFA enabled must complete MFA before accessing /api/v1/admin/overview.
        String adminEmail = uniqueEmail("mfa-admin");
        UUID adminId = createUser(adminEmail, PW, "ADMIN", "APPROVED", true);
        EnrolledAccount admin = enrollViaApi(adminEmail, PW);
        HttpClient admLogin = newCookieClient();
        String admCsrf = fetchCsrf(admLogin);
        JsonNode admStep1 = objectMapper.readTree(
                postJson(admLogin, "/api/v1/auth/login", loginBody(adminEmail, PW), admCsrf).body());
        assertTrue(admStep1.get("mfaRequired").asBoolean());
        assertEquals(401, get(admLogin, "/api/v1/admin/overview").statusCode());

        // 5 failed attempts lock the challenge.
        String lockCh = admStep1.get("challengeId").asText();
        for (int i = 0; i < 4; i++) {
            assertEquals(400, postJson(admLogin, "/api/v1/auth/mfa/verify",
                    "{\"challengeId\":\"" + lockCh + "\",\"otpCode\":\"000000\"}", admCsrf).statusCode());
        }
        assertEquals(429, postJson(admLogin, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + lockCh + "\",\"otpCode\":\"000000\"}", admCsrf).statusCode());

        // Challenge expiry (5 minutes via mutable clock).
        JsonNode expStep1 = objectMapper.readTree(
                postJson(admLogin, "/api/v1/auth/login", loginBody(adminEmail, PW), admCsrf).body());
        String expCh = expStep1.get("challengeId").asText();
        clock.advance(Duration.ofMinutes(6));
        String lateOtp = totpAt(admin.secretBytes(), clock.instant());
        assertEquals(401, postJson(admLogin, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + expCh + "\",\"otpCode\":\"" + lateOtp + "\"}", admCsrf).statusCode());

        // Password reset invalidates pending challenges AND preserves MFA!
        JsonNode preResetStep1 = objectMapper.readTree(
                postJson(admLogin, "/api/v1/auth/login", loginBody(adminEmail, PW), admCsrf).body());
        String preResetCh = preResetStep1.get("challengeId").asText();
        assertEquals(202, postJson(admLogin, "/api/v1/auth/password-reset/request",
                "{\"email\":\"" + adminEmail + "\"}", admCsrf).statusCode());
        String resetToken = resetSender.awaitLatestToken(adminEmail);
        assertEquals(200, postJson(admLogin, "/api/v1/auth/password-reset/confirm",
                "{\"token\":\"" + resetToken + "\",\"password\":\"" + NEW_PW + "\"}", admCsrf).statusCode());

        // Challenge from before reset is invalidated, and new password still requires MFA.
        assertTrue(mfaService.isMfaEnabled(adminId));
        assertEquals(401, postJson(admLogin, "/api/v1/auth/mfa/verify",
                "{\"challengeId\":\"" + preResetCh + "\",\"otpCode\":\"" + lateOtp + "\"}", admCsrf).statusCode());
        HttpClient postReset = newCookieClient();
        String prCsrf = fetchCsrf(postReset);
        JsonNode prStep1 = objectMapper.readTree(
                postJson(postReset, "/api/v1/auth/login", loginBody(adminEmail, NEW_PW), prCsrf).body());
        assertTrue(prStep1.get("mfaRequired").asBoolean());

        // Bounded cleanup deletes old expired challenges (>2h) & expired pending enrollments.
        UUID oldUserId = createUser(uniqueEmail("mfa-clean"), PW, "USER", "APPROVED", true);
        jdbcTemplate.update("""
                INSERT INTO mfa_challenges (challenge_id, user_id, session_id, failed_attempts, max_attempts, expires_at, created_at)
                VALUES (?, ?, 'old-sess', 0, 5, ?, ?)
                """, UUID.randomUUID(), oldUserId,
                Timestamp.from(clock.instant().minus(Duration.ofHours(3))),
                Timestamp.from(clock.instant().minus(Duration.ofHours(4))));
        jdbcTemplate.update("""
                INSERT INTO user_mfa_totp (user_id, status, encrypted_secret, nonce, encryption_key_id,
                    enrollment_expires_at, created_at, updated_at)
                VALUES (?, 'PENDING', ?, ?, 'k1', ?, ?, ?)
                """, oldUserId, new byte[36], new byte[12],
                Timestamp.from(clock.instant().minus(Duration.ofMinutes(15))),
                Timestamp.from(clock.instant().minus(Duration.ofMinutes(25))),
                Timestamp.from(clock.instant().minus(Duration.ofMinutes(25))));

        var report = maintenanceService.runAll();
        assertTrue(report.expiredMfaRecordsDeleted() >= 2);
    }

    private record EnrolledAccount(byte[] secretBytes, List<String> recoveryCodes) {}

    private EnrolledAccount enrollViaApi(String email, String pw) throws Exception {
        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, "/api/v1/auth/login", loginBody(email, pw), csrf).statusCode());
        csrf = fetchCsrf(client);
        JsonNode start = objectMapper.readTree(
                postJson(client, "/api/v1/auth/mfa/enroll/start", "{\"password\":\"" + pw + "\"}", csrf).body());
        byte[] secret = decodeBase32(start.get("manualKey").asText());
        String otp = totpAt(secret, clock.instant());
        HttpResponse<String> confirm = postJson(client, "/api/v1/auth/mfa/enroll/confirm",
                "{\"otpCode\":\"" + otp + "\"}", csrf);
        assertEquals(200, confirm.statusCode());
        List<String> codes = readCodes(confirm.body());
        assertEquals(204, postJson(client, "/api/v1/auth/logout", "{}", csrf).statusCode());
        return new EnrolledAccount(secret, codes);
    }

    private UUID createUser(String email, String pw, String role, String approval, boolean verified) {
        UUID id = UUID.randomUUID();
        String hash = passwordHasher.encode(pw).value();
        Timestamp now = Timestamp.from(clock.instant());
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, account_status, role,
                    approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?)
                """, id, email, hash, role, approval, verified, verified ? now : null, now, now);
        jdbcTemplate.update("INSERT INTO storage_quotas (user_id) VALUES (?)", id);
        return id;
    }

    private List<String> readCodes(String json) throws Exception {
        JsonNode arr = objectMapper.readTree(json).get("recoveryCodes");
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return out;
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
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) b.header("X-XSRF-TOKEN", csrf);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String loginBody(String email, String pw) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}";
    }

    private static String sessionCookieValue(CookieManager cm) {
        for (HttpCookie c : cm.getCookieStore().getCookies()) {
            if ("SESSION".equalsIgnoreCase(c.getName()) || "JSESSIONID".equalsIgnoreCase(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    private static String totpAt(byte[] secret, Instant instant) throws Exception {
        return TOTP.generateOneTimePasswordString(new SecretKeySpec(secret, "HmacSHA1"), instant);
    }

    private static byte[] decodeBase32(String input) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (char c : input.trim().toUpperCase().toCharArray()) {
            if (c == '=') break;
            int val = alphabet.indexOf(c);
            if (val < 0) continue;
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out.write((buffer >> bitsLeft) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }
}
