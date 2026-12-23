package com.objectstorage.admin;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * End-to-end integration tests for Prompt 82.1:
 * approval-based registration, pending restrictions, rejection/suspension/reactivation,
 * immediate session invalidation, revoked share preservation, self-suspension & last-admin
 * guards, concurrent & bulk approval, quota validation, global storage budget enforcement,
 * concurrent global quota reservations, durable admin audit history, and registration throttling.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.enabled=true",
        "app.registration.approval-required=true",
        "app.registration.max-pending-accounts=25",
        "app.quota.default-bytes=104857600",
        "app.quota.platform-budget-bytes=1048576000"
})
class ApprovalAndAdminManagementIntegrationTest {

    private static final String PASSWORD = "Strong-Approval-Test-Password-99!";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private QuotaService quotaService;

    @Autowired
    private AdminUserManagementService adminUserManagementService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private ObjectStoragePort storagePort;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        rateLimiter.clearAll();
        tx = new TransactionTemplate(transactionManager);
        when(storagePort.putObject(anyString(), any(), anyLong(), anyString(), any()))
                .thenAnswer(inv -> {
                    java.io.InputStream in = inv.getArgument(1);
                    if (in != null) {
                        in.transferTo(java.io.OutputStream.nullOutputStream());
                    }
                    return StorageResult.success(new PutReceipt("etag-test", null));
                });
    }

    @Test
    void pendingUserLifecycleRestrictionsAndApprovalFlow() throws Exception {
        // 1. Register with attempted role/approval/quota spoofing -> must remain USER + PENDING_APPROVAL + default 100 MiB.
        HttpClient userClient = newCookieClient();
        String userCsrf = fetchCsrf(userClient);
        String userEmail = uniqueEmail("pending");
        String spoofBody = """
                {
                  "email": "%s",
                  "password": "%s",
                  "role": "ADMIN",
                  "approvalStatus": "APPROVED",
                  "maxQuotaBytes": 999999999999
                }
                """.formatted(userEmail, PASSWORD);
        HttpResponse<String> regRes = postJson(userClient, "/api/v1/auth/register", spoofBody, userCsrf);
        assertEquals(201, regRes.statusCode());
        JsonNode regJson = objectMapper.readTree(regRes.body());
        UUID userId = UUID.fromString(regJson.get("userId").asText());
        assertEquals("PENDING_APPROVAL", regJson.get("approvalStatus").asText());

        String dbRole = jdbcTemplate.queryForObject("SELECT role FROM users WHERE user_id = ?", String.class, userId);
        String dbApproval = jdbcTemplate.queryForObject("SELECT approval_status FROM users WHERE user_id = ?", String.class, userId);
        Long dbQuota = jdbcTemplate.queryForObject("SELECT max_quota_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
        assertEquals("USER", dbRole);
        assertEquals("PENDING_APPROVAL", dbApproval);
        assertEquals(104_857_600L, dbQuota);

        // 2. Pending user can sign in to view own status & log out, but CANNOT access files, uploads, quota, shares, or admin.
        userCsrf = fetchCsrf(userClient);
        HttpResponse<String> loginRes = postJson(userClient, "/api/v1/auth/login", credsJson(userEmail), userCsrf);
        assertEquals(200, loginRes.statusCode());
        assertEquals("PENDING_APPROVAL", objectMapper.readTree(loginRes.body()).get("approvalStatus").asText());

        HttpResponse<String> meRes = get(userClient, "/api/v1/auth/me");
        assertEquals(200, meRes.statusCode());
        assertEquals("PENDING_APPROVAL", objectMapper.readTree(meRes.body()).get("approvalStatus").asText());

        assertEquals(403, get(userClient, "/api/v1/files").statusCode());
        assertEquals(403, get(userClient, "/api/v1/quota").statusCode());
        assertEquals(403, get(userClient, "/api/v1/activity").statusCode());
        assertEquals(403, get(userClient, "/api/v1/shares").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/users").statusCode());
        HttpResponse<String> uploadDenied = postRawUpload(
                userClient, fetchCsrf(userClient), "blocked.txt", "hello world".getBytes(StandardCharsets.UTF_8));
        assertEquals(403, uploadDenied.statusCode());
        assertTrue(uploadDenied.body().contains("ACCOUNT_PENDING_APPROVAL"));

        // 3. Create ADMIN and approve user.
        AdminSession admin = createAndLoginAdmin("admin-approve");
        HttpResponse<String> approveRes = postJson(
                admin.client(), "/api/v1/admin/users/" + userId + "/approve",
                "{\"reason\":\"Verified test account\"}", admin.csrf());
        assertEquals(200, approveRes.statusCode());
        assertEquals("APPROVED", objectMapper.readTree(approveRes.body()).get("approvalStatus").asText());
        assertTrue(objectMapper.readTree(approveRes.body()).get("changed").asBoolean());

        // Idempotent repeat approve returns changed=false.
        HttpResponse<String> approveAgain = postJson(
                admin.client(), "/api/v1/admin/users/" + userId + "/approve", "{}", admin.csrf());
        assertEquals(200, approveAgain.statusCode());
        assertFalse(objectMapper.readTree(approveAgain.body()).get("changed").asBoolean());

        // 4. Previously pending session now has full storage access!
        assertEquals(200, get(userClient, "/api/v1/files").statusCode());
        assertEquals(200, get(userClient, "/api/v1/quota").statusCode());

        // Upload a real file and create a sharing link.
        String userFreshCsrf = fetchCsrf(userClient);
        HttpResponse<String> uploadOk = postRawUpload(
                userClient, userFreshCsrf, "welcome.txt", "OBSTRIX approval test".getBytes(StandardCharsets.UTF_8));
        assertEquals(201, uploadOk.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(uploadOk.body()).get("fileId").asText());

        HttpResponse<String> shareRes = postJson(
                userClient, "/api/v1/shares",
                "{\"fileId\":\"" + fileId + "\",\"expiresIn\":\"24h\"}", userFreshCsrf);
        assertEquals(201, shareRes.statusCode());
        String shareUrl = objectMapper.readTree(shareRes.body()).get("shareUrl").asText();
        String shareToken = shareUrl.substring(shareUrl.lastIndexOf('/') + 1);

        // 5. Normal user cannot call admin endpoints or audit logs.
        assertEquals(403, get(userClient, "/api/v1/admin/users").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/audit-logs").statusCode());

        // 6. Suspend user -> immediate session invalidation, share link revoked, files preserved!
        HttpResponse<String> suspendRes = postJson(
                admin.client(), "/api/v1/admin/users/" + userId + "/suspend",
                "{\"reason\":\"Security review\"}", admin.csrf());
        assertEquals(200, suspendRes.statusCode());
        JsonNode suspendJson = objectMapper.readTree(suspendRes.body());
        assertEquals("SUSPENDED", suspendJson.get("approvalStatus").asText());
        assertTrue(suspendJson.get("sessionsInvalidated").asInt() >= 1);
        assertEquals(1, suspendJson.get("sharesRevoked").asInt());

        // Existing session is immediately rejected.
        assertEquals(401, get(userClient, "/api/v1/files").statusCode());

        // Login returns 403 ACCOUNT_SUSPENDED after credential verification.
        HttpClient suspendedClient = newCookieClient();
        HttpResponse<String> suspendedLogin = postJson(
                suspendedClient, "/api/v1/auth/login", credsJson(userEmail), fetchCsrf(suspendedClient));
        assertEquals(403, suspendedLogin.statusCode());
        assertTrue(suspendedLogin.body().contains("ACCOUNT_SUSPENDED"));

        // Public share link is now gone (410).
        assertEquals(410, get(newCookieClient(), "/api/v1/public/shares/" + shareToken).statusCode());

        // 7. Reactivate user -> files preserved, previously revoked sharing link stays revoked!
        HttpResponse<String> reactivateRes = postJson(
                admin.client(), "/api/v1/admin/users/" + userId + "/reactivate",
                "{\"reason\":\"Review cleared\"}", admin.csrf());
        assertEquals(200, reactivateRes.statusCode());
        assertEquals("APPROVED", objectMapper.readTree(reactivateRes.body()).get("approvalStatus").asText());

        HttpClient reactivatedClient = newCookieClient();
        assertEquals(200, postJson(
                reactivatedClient, "/api/v1/auth/login", credsJson(userEmail), fetchCsrf(reactivatedClient)).statusCode());
        HttpResponse<String> filesAfter = get(reactivatedClient, "/api/v1/files");
        assertEquals(200, filesAfter.statusCode());
        assertTrue(filesAfter.body().contains("welcome.txt"));
        assertEquals(410, get(newCookieClient(), "/api/v1/public/shares/" + shareToken).statusCode());

        // 8. Verify audit trail recorded APPROVE, SUSPEND, REACTIVATE.
        HttpResponse<String> auditRes = get(admin.client(), "/api/v1/admin/audit-logs?page=1&size=50");
        assertEquals(200, auditRes.statusCode());
        String auditBody = auditRes.body();
        assertTrue(auditBody.contains("APPROVE"));
        assertTrue(auditBody.contains("SUSPEND"));
        assertTrue(auditBody.contains("REACTIVATE"));
    }

    @Test
    void rejectionSelfSuspensionAndLastAdminProtection() throws Exception {
        AdminSession admin = createAndLoginAdmin("admin-guards");

        // Reject pending account
        UUID pendingId = registerPendingAccount("reject-me");
        HttpResponse<String> rejectRes = postJson(
                admin.client(), "/api/v1/admin/users/" + pendingId + "/reject",
                "{\"reason\":\"Unrecognized request\"}", admin.csrf());
        assertEquals(200, rejectRes.statusCode());
        assertEquals("REJECTED", objectMapper.readTree(rejectRes.body()).get("approvalStatus").asText());

        String rejectedEmail = jdbcTemplate.queryForObject(
                "SELECT email FROM users WHERE user_id = ?", String.class, pendingId);
        HttpClient rejectedClient = newCookieClient();
        HttpResponse<String> rejectedLogin = postJson(
                rejectedClient, "/api/v1/auth/login", credsJson(rejectedEmail), fetchCsrf(rejectedClient));
        assertEquals(403, rejectedLogin.statusCode());
        assertTrue(rejectedLogin.body().contains("ACCOUNT_REJECTED"));

        // Self-suspension blocked
        HttpResponse<String> selfSuspend = postJson(
                admin.client(), "/api/v1/admin/users/" + admin.userId() + "/suspend", "{}", admin.csrf());
        assertEquals(409, selfSuspend.statusCode());
        assertTrue(selfSuspend.body().contains("CANNOT_SUSPEND_SELF"));

        // Last active admin protection: verify even a distinct caller cannot suspend the sole active approved ADMIN.
        List<UUID> otherAdmins = jdbcTemplate.queryForList(
                "SELECT user_id FROM users WHERE role = 'ADMIN' AND approval_status = 'APPROVED' AND user_id <> ?",
                UUID.class, admin.userId());
        for (UUID other : otherAdmins) {
            jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", other);
        }
        try {
            var prevAuth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            var systemAdmin = new com.objectstorage.identity.AuthenticatedUser(
                    UUID.randomUUID(), "system-check@example.com", com.objectstorage.identity.UserRole.ADMIN);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                            systemAdmin, null, systemAdmin.getAuthorities()));
            try {
                var ex = org.junit.jupiter.api.Assertions.assertThrows(
                        com.objectstorage.common.exception.ApiException.class,
                        () -> adminUserManagementService.suspendUser(systemAdmin.userId(), admin.userId(), "test"));
                assertEquals("LAST_ADMIN_PROTECTION", ex.getErrorCode());
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(prevAuth);
            }
        } finally {
            for (UUID other : otherAdmins) {
                jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", other);
            }
        }
    }

    @Test
    void concurrentApprovalAndBulkApprovalAreSafeAndIdempotent() throws Exception {
        AdminSession admin = createAndLoginAdmin("admin-bulk");
        UUID u1 = registerPendingAccount("bulk-1");
        UUID u2 = registerPendingAccount("bulk-2");
        UUID u3 = registerPendingAccount("bulk-3");
        UUID rejected = registerPendingAccount("bulk-rej");
        postJson(admin.client(), "/api/v1/admin/users/" + rejected + "/reject", "{}", admin.csrf());

        // Concurrent individual approvals of u1 -> both succeed cleanly, exactly one writes APPROVE audit row.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return postJson(admin.client(), "/api/v1/admin/users/" + u1 + "/approve", "{}", admin.csrf());
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            int changedCount = 0;
            for (Future<HttpResponse<String>> f : futures) {
                HttpResponse<String> r = f.get(10, TimeUnit.SECONDS);
                assertEquals(200, r.statusCode());
                if (objectMapper.readTree(r.body()).get("changed").asBoolean()) {
                    changedCount++;
                }
            }
            assertEquals(1, changedCount);
        } finally {
            pool.shutdownNow();
        }

        // Bulk approve u1 (already approved -> skipped), u2 & u3 (approved), rejected (failed).
        String bulkBody = "{\"userIds\":[\"%s\",\"%s\",\"%s\",\"%s\"],\"reason\":\"Batch review\"}"
                .formatted(u1, u2, u3, rejected);
        HttpResponse<String> bulkRes = postJson(
                admin.client(), "/api/v1/admin/users/bulk-approve", bulkBody, admin.csrf());
        assertEquals(200, bulkRes.statusCode());
        JsonNode bulkJson = objectMapper.readTree(bulkRes.body());
        assertEquals(2, bulkJson.get("approvedCount").asInt());
        assertEquals(1, bulkJson.get("skippedCount").asInt());
        assertEquals(1, bulkJson.get("failedItems").size());
    }

    @Test
    void quotaEditingAndConcurrentGlobalPlatformBudgetEnforcement() throws Exception {
        AdminSession admin = createAndLoginAdmin("admin-quota");
        UUID uA = createApprovedUser("quota-a");
        UUID uB = createApprovedUser("quota-b");

        // Invalid quota (<= 0) rejected with 400.
        assertEquals(400, patchJson(
                admin.client(), "/api/v1/admin/users/" + uA + "/quota",
                "{\"maxQuotaBytes\":0}", admin.csrf()).statusCode());

        // Valid quota update to 500 MiB records audit row.
        HttpResponse<String> quotaOk = patchJson(
                admin.client(), "/api/v1/admin/users/" + uA + "/quota",
                "{\"maxQuotaBytes\":524288000,\"reason\":\"Multipart testing\"}", admin.csrf());
        assertEquals(200, quotaOk.statusCode());
        assertEquals(524_288_000L, objectMapper.readTree(quotaOk.body()).get("newQuotaBytes").asLong());

        // Set global budget tightly to 10 MiB above current accounted_bytes so two concurrent 8 MiB reservations race!
        Long[] snapshot = jdbcTemplate.queryForObject(
                "SELECT max_platform_bytes, accounted_bytes FROM platform_storage_config WHERE config_id = 1",
                (rs, i) -> new Long[]{rs.getLong(1), rs.getLong(2)});
        assertNotNull(snapshot);
        long origMax = snapshot[0];
        long origAccounted = snapshot[1];
        long tightBudget = origAccounted + (10L * 1024L * 1024L);
        jdbcTemplate.update(
                "UPDATE platform_storage_config SET max_platform_bytes = ? WHERE config_id = 1", tightBudget);

        UUID uploadA = insertInitiatingSession(uA, 8L * 1024L * 1024L);
        UUID uploadB = insertInitiatingSession(uB, 8L * 1024L * 1024L);

        try {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                Future<Boolean> fA = pool.submit(() -> tryReserve(uA, uploadA, 8L * 1024L * 1024L, ready, go));
                Future<Boolean> fB = pool.submit(() -> tryReserve(uB, uploadB, 8L * 1024L * 1024L, ready, go));
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                boolean aOk = fA.get(10, TimeUnit.SECONDS);
                boolean bOk = fB.get(10, TimeUnit.SECONDS);
                assertTrue(aOk ^ bOk, "Exactly one concurrent 8 MiB reservation should fit inside the 10 MiB headroom");
            } finally {
                pool.shutdownNow();
            }

            // Cannot reduce winner's quota below its reserved 8 MiB!
            UUID winner = Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject(
                            "SELECT reserved_bytes > 0 FROM storage_quotas WHERE user_id = ?", Boolean.class, uA))
                    ? uA : uB;
            HttpResponse<String> belowUsage = patchJson(
                    admin.client(), "/api/v1/admin/users/" + winner + "/quota",
                    "{\"maxQuotaBytes\":1048576}", admin.csrf());
            assertEquals(422, belowUsage.statusCode());
            assertTrue(belowUsage.body().contains("QUOTA_BELOW_USAGE"));
        } finally {
            // Clean up reservations and restore global budget ceiling so other tests stay isolated.
            tx.executeWithoutResult(s -> {
                quotaService.releaseUploadReservationIfHeld(uA, uploadA);
                quotaService.releaseUploadReservationIfHeld(uB, uploadB);
            });
            jdbcTemplate.update(
                    "UPDATE platform_storage_config SET max_platform_bytes = ? WHERE config_id = 1", origMax);
        }
    }

    @Test
    void registrationPendingQueueCapThrottlesUnlimitedPendingCreation() throws Exception {
        long existingPending = Objects.requireNonNullElse(
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM users WHERE approval_status = 'PENDING_APPROVAL'", Long.class),
                0L);
        List<UUID> inserted = new ArrayList<>();
        try {
            long needed = Math.max(0L, 25L - existingPending);
            for (int i = 0; i < needed; i++) {
                UUID id = UUID.randomUUID();
                inserted.add(id);
                jdbcTemplate.update("""
                        INSERT INTO users (user_id, email, password_hash, account_status, approval_status, role, created_at, updated_at)
                        VALUES (?, ?, '{argon2}$fake-test-hash', 'ACTIVE', 'PENDING_APPROVAL', 'USER', ?, ?)
                        """, id, uniqueEmail("fill-" + i), Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));
            }
            HttpClient client = newCookieClient();
            HttpResponse<String> res = postJson(
                    client, "/api/v1/auth/register",
                    credsJson(uniqueEmail("overflow")), fetchCsrf(client));
            assertEquals(429, res.statusCode());
            assertTrue(res.body().contains("REGISTRATION_QUEUE_FULL"));
        } finally {
            for (UUID id : inserted) {
                jdbcTemplate.update("DELETE FROM users WHERE user_id = ?", id);
            }
        }
    }

    private boolean tryReserve(UUID userId, UUID uploadId, long bytes, CountDownLatch ready, CountDownLatch go)
            throws Exception {
        ready.countDown();
        go.await(5, TimeUnit.SECONDS);
        try {
            tx.executeWithoutResult(s -> quotaService.reserveForUpload(userId, uploadId, bytes));
            return true;
        } catch (com.objectstorage.common.exception.ApiException ex) {
            assertEquals("PLATFORM_STORAGE_LIMIT_REACHED", ex.getErrorCode());
            return false;
        }
    }

    private UUID insertInitiatingSession(UUID userId, long bytes) {
        UUID uploadId = UUID.randomUUID();
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO upload_sessions (
                    upload_id, owner_user_id, object_key, upload_mode, expected_size_bytes,
                    duplicate_policy, declared_filename, idempotency_key, request_fingerprint,
                    session_state, fencing_token, last_activity_at, expires_at, created_at, updated_at
                ) VALUES (?, ?, ?, 'SIMPLE', ?, 'KEEP_BOTH', 'budget.bin', ?, ?, 'INITIATING', 1, ?, ?, ?, ?)
                """,
                uploadId,
                userId,
                "objects/" + userId + "/" + uploadId,
                bytes,
                "idem-" + uploadId,
                "0".repeat(64),
                Timestamp.from(now),
                Timestamp.from(now.plus(Duration.ofHours(1))),
                Timestamp.from(now),
                Timestamp.from(now));
        return uploadId;
    }

    private record AdminSession(UUID userId, HttpClient client, String csrf) {
    }

    private AdminSession createAndLoginAdmin(String prefix) throws Exception {
        UUID userId = createApprovedUser(prefix);
        jdbcTemplate.update("UPDATE users SET role = 'ADMIN' WHERE user_id = ?", userId);
        String email = jdbcTemplate.queryForObject("SELECT email FROM users WHERE user_id = ?", String.class, userId);
        HttpClient client = newCookieClient();
        assertEquals(200, postJson(client, "/api/v1/auth/login", credsJson(email), fetchCsrf(client)).statusCode());
        return new AdminSession(userId, client, fetchCsrf(client));
    }

    private UUID createApprovedUser(String prefix) throws Exception {
        UUID userId = registerPendingAccount(prefix);
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", userId);
        return userId;
    }

    private UUID registerPendingAccount(String prefix) throws Exception {
        rateLimiter.clearAll();
        HttpClient client = newCookieClient();
        HttpResponse<String> res = postJson(
                client, "/api/v1/auth/register", credsJson(uniqueEmail(prefix)), fetchCsrf(client));
        assertEquals(201, res.statusCode(), "Registration failed: " + res.body());
        return UUID.fromString(objectMapper.readTree(res.body()).get("userId").asText());
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asText();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path)).GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String body, String csrf) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(HttpClient client, String path, String body, String csrf) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postRawUpload(HttpClient client, String csrf, String filename, byte[] bytes)
            throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri("/api/v1/files"))
                        .header("Content-Type", MediaType.TEXT_PLAIN_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .header("X-Upload-Filename", filename)
                        .header("X-Expected-File-Size", String.valueOf(bytes.length))
                        .header("X-Duplicate-Policy", "KEEP_BOTH")
                        .header("Idempotency-Key", "idem-" + UUID.randomUUID())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .timeout(Duration.ofSeconds(15))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String credsJson(String email) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}";
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }
}
