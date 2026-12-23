package com.objectstorage;

import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.maintenance.CloudMaintenanceService;
import com.objectstorage.security.SecurityAlertEmailSender;
import com.objectstorage.security.SecurityEventService;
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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, SecurityMonitoringIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.security-monitoring.worker-enabled=false",
        "app.security-monitoring.failed-login-threshold=3",
        "app.security-monitoring.failed-mfa-threshold=2",
        "app.security-monitoring.event-retention-days=90"
})
class SecurityMonitoringIntegrationTest {

    private static final String PW = "Strong-Security-Test-123!";

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        CapturingAlertSender capturingAlertSender() {
            return new CapturingAlertSender();
        }
    }

    static class CapturingAlertSender implements SecurityAlertEmailSender {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final AtomicBoolean failNext = new AtomicBoolean(false);

        @Override
        public void sendSecurityAlert(String email, String subject, String severity, String summary, Instant at) {
            if (failNext.get()) throw new RuntimeException("Simulated SMTP outage");
            sent.add(email + "|" + severity + "|" + subject);
        }

        void reset() {
            sent.clear();
            failNext.set(false);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;
    @Autowired SecurityEventService securityEventService;
    @Autowired CapturingAlertSender alertSender;
    @Autowired CloudMaintenanceService maintenanceService;
    @Autowired ObjectMapper objectMapper;

    @BeforeEach
    void setup() {
        rateLimiter.clearAll();
        alertSender.reset();
    }

    @Test
    void deduplicationOutboxRetryMandatoryPreferencesMalwareQuotaAndRetention() throws Exception {
        String email = uniqueEmail("sec-user");
        UUID userId = createUser(email, PW, "USER");

        // Concurrent alert deduplication produces 1 event, 1 notification, 1 outbox email.
        String dedupKey = "dedup-race:" + userId;
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<UUID>> fs = List.of(
                    pool.submit(() -> { gate.await(); return securityEventService.recordInternal("FAILED_LOGIN_THRESHOLD", "MEDIUM", "SUSPICIOUS", userId, "Chrome", "127.0.0.0/24", "corr-1", "<script>xss</script> test", dedupKey, true, "Title", "Body", "/settings/security", true, false, "Alert", "Summary"); }),
                    pool.submit(() -> { gate.await(); return securityEventService.recordInternal("FAILED_LOGIN_THRESHOLD", "MEDIUM", "SUSPICIOUS", userId, "Chrome", "127.0.0.0/24", "corr-1", "<script>xss</script> test", dedupKey, true, "Title", "Body", "/settings/security", true, false, "Alert", "Summary"); }),
                    pool.submit(() -> { gate.await(); return securityEventService.recordInternal("FAILED_LOGIN_THRESHOLD", "MEDIUM", "SUSPICIOUS", userId, "Chrome", "127.0.0.0/24", "corr-1", "<script>xss</script> test", dedupKey, true, "Title", "Body", "/settings/security", true, false, "Alert", "Summary"); })
            );
            gate.countDown();
            for (Future<UUID> f : fs) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_events WHERE dedup_key = ?", Integer.class, dedupKey));
        assertEquals(3, jdbcTemplate.queryForObject("SELECT occurrence_count FROM security_events WHERE dedup_key = ?", Integer.class, dedupKey));
        String storedDesc = jdbcTemplate.queryForObject("SELECT description FROM security_events WHERE dedup_key = ?", String.class, dedupKey);
        assertFalse(storedDesc.contains("<script>"));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_notifications WHERE user_id = ?", Integer.class, userId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_email_outbox WHERE user_id = ?", Integer.class, userId));

        // Optional prefs suppress optional emails, but mandatory CRITICAL malware email is always queued!
        securityEventService.updatePreferences(userId, false, false);
        securityEventService.checkQuotaThresholds(userId, 85, 100); // 80% notification created, NO email queued
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_email_outbox WHERE user_id = ?", Integer.class, userId));

        securityEventService.recordMalwareDetected(userId, "Eicar-Test-Signature", "corr-av");
        assertEquals(2, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_email_outbox WHERE user_id = ?", Integer.class, userId));

        // SMTP outage retries safely without losing pending outbox row; recovers cleanly next sweep.
        alertSender.failNext.set(true);
        var failedPass = securityEventService.processOutboxBatch();
        assertTrue(failedPass.retried() >= 2);
        alertSender.failNext.set(false);
        jdbcTemplate.update("UPDATE security_email_outbox SET next_attempt_at = now() - interval '1 second' WHERE delivery_state = 'PENDING'");
        var sentPass = securityEventService.processOutboxBatch();
        assertTrue(sentPass.sent() >= 2);

        // Retention preserves OPEN/INVESTIGATING incidents and deletes old RESOLVED ones.
        UUID oldOpen = UUID.randomUUID();
        UUID oldResolved = UUID.randomUUID();
        Timestamp aged = Timestamp.from(Instant.now().minus(Duration.ofDays(120)));
        jdbcTemplate.update("""
                INSERT INTO security_events (event_id, event_type, severity, category, description, incident_status, occurred_at, last_seen_at)
                VALUES (?, 'FAILED_LOGIN_THRESHOLD', 'HIGH', 'SUSPICIOUS', 'Keep open', 'OPEN', ?, ?),
                       (?, 'FAILED_LOGIN_THRESHOLD', 'LOW', 'SUSPICIOUS', 'Delete resolved', 'RESOLVED', ?, ?)
                """, oldOpen, aged, aged, oldResolved, aged, aged);
        maintenanceService.runAll();
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_events WHERE event_id = ?", Integer.class, oldOpen));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM security_events WHERE event_id = ?", Integer.class, oldResolved));
    }

    @Test
    void notificationIsolationMarkReadAdminAuthorizationAndIncidentAuditTrail() throws Exception {
        String aliceEmail = uniqueEmail("notif-alice");
        String bobEmail = uniqueEmail("notif-bob");
        String adminEmail = uniqueEmail("notif-admin");
        UUID aliceId = createUser(aliceEmail, PW, "USER");
        createUser(bobEmail, PW, "USER");
        createUser(adminEmail, PW, "ADMIN");

        HttpClient alice = newClient();
        String aliceCsrf = csrf(alice);
        assertEquals(200, post(alice, "/api/v1/auth/login", "{\"email\":\"" + aliceEmail + "\",\"password\":\"" + PW + "\"}", aliceCsrf).statusCode());
        aliceCsrf = csrf(alice);

        HttpClient bob = newClient();
        String bobCsrf = csrf(bob);
        assertEquals(200, post(bob, "/api/v1/auth/login", "{\"email\":\"" + bobEmail + "\",\"password\":\"" + PW + "\"}", bobCsrf).statusCode());
        bobCsrf = csrf(bob);

        HttpClient admin = newClient();
        String adminCsrf = csrf(admin);
        assertEquals(200, post(admin, "/api/v1/auth/login", "{\"email\":\"" + adminEmail + "\",\"password\":\"" + PW + "\"}", adminCsrf).statusCode());
        adminCsrf = csrf(admin);

        // Alice sees her login notification; Bob cannot mark Alice's notification read (404).
        JsonNode aliceNotifs = objectMapper.readTree(get(alice, "/api/v1/notifications").body());
        assertTrue(aliceNotifs.get("unreadCount").asLong() >= 1);
        String aliceNotifId = aliceNotifs.get("items").get(0).get("notificationId").asText();
        assertEquals(404, post(bob, "/api/v1/notifications/" + aliceNotifId + "/read", "{}", bobCsrf).statusCode());
        assertEquals(204, post(alice, "/api/v1/notifications/" + aliceNotifId + "/read", "{}", aliceCsrf).statusCode());
        assertEquals(200, post(alice, "/api/v1/notifications/read-all", "{}", aliceCsrf).statusCode());
        assertEquals(0, objectMapper.readTree(get(alice, "/api/v1/notifications/unread-count").body()).get("unreadCount").asLong());

        // Ordinary user cannot access admin security dashboard (403).
        assertEquals(403, get(alice, "/api/v1/admin/security/summary").statusCode());
        assertEquals(403, get(alice, "/api/v1/admin/security/events").statusCode());

        // Admin inspects summary, events, and resolves an incident (recorded in admin_audit_logs!).
        JsonNode summary = objectMapper.readTree(get(admin, "/api/v1/admin/security/summary").body());
        assertTrue(summary.get("eventsLast24h").asLong() >= 1);

        UUID eventId = securityEventService.recordInternal(
                "SHARING_ACTIVITY_SPIKE", "MEDIUM", "SUSPICIOUS", aliceId,
                null, "127.0.0.0/24", "corr-inc", "Spike check", null,
                false, null, null, null, false, false, null, null);
        HttpResponse<String> patched = patch(admin, "/api/v1/admin/security/events/" + eventId,
                "{\"incidentStatus\":\"FALSE_POSITIVE\",\"internalNotes\":\"Verified bulk migration\"}", adminCsrf);
        assertEquals(200, patched.statusCode());
        assertEquals("FALSE_POSITIVE", objectMapper.readTree(patched.body()).get("incidentStatus").asText());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_logs WHERE action_type = 'INCIDENT_UPDATE' AND new_state = 'FALSE_POSITIVE'",
                Integer.class));
    }

    private UUID createUser(String email, String pw, String role) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, account_status, role,
                    approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', ?, 'APPROVED', TRUE, ?, ?, ?)
                """, id, email, passwordHasher.encode(pw).value(), role, now, now, now);
        jdbcTemplate.update("INSERT INTO storage_quotas (user_id) VALUES (?)", id);
        return id;
    }

    private HttpClient newClient() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private String csrf(HttpClient c) throws Exception {
        return objectMapper.readTree(get(c, "/api/v1/auth/csrf").body()).get("token").asText();
    }

    private HttpResponse<String> get(HttpClient c, String p) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + p)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(HttpClient c, String p, String body, String csrf) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + p))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(HttpClient c, String p, String body, String csrf) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + p))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }
}
