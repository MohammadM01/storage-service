package com.objectstorage;

import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanResult;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.storage.ObjectMetadata;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageResult;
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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real HTTP + PostgreSQL 17 integration tests for Phase 17:
 * - Authenticated streaming preview headers, Range (206 Partial Content), and 416 handling
 * - Cross-account, anonymous, quarantined, and deleted file preview rejection
 * - Transactional admin approval with custom initial storage quota + audit trail
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, FilePreviewAndQuotaApprovalIntegrationTest.InMemoryStorageConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=false",
        "app.email-verification.required=false",
        "malware.scan.enabled=true"
})
class FilePreviewAndQuotaApprovalIntegrationTest {

    private static final String TEST_PASS = "Phase17-Verify-Pass-99!";
    private static final long MIB = 1024L * 1024L;
    private static final Map<String, byte[]> STORE = new ConcurrentHashMap<>();

    @TestConfiguration
    static class InMemoryStorageConfig {
        @Bean
        @Primary
        MalwareScanner testCleanScanner() {
            return new MalwareScanner() {
                @Override
                public ScanResult scan(InputStream inputStream, long expectedSizeBytes) {
                    return ScanResult.clean("test-clamav-1.0", java.time.Instant.now(), expectedSizeBytes, 1L);
                }

                @Override
                public ScannerHealth checkHealth() {
                    return new ScannerHealth("UP", "ok", 1L, "test-clamav-1.0", "1", java.time.Instant.now(), 0L, true);
                }
            };
        }

        @Bean
        @Primary
        ObjectStoragePort testObjectStoragePort() {
            return new ObjectStoragePort() {
                @Override
                public StorageResult<PutReceipt> putObject(String key, InputStream content, long len, String ct, String sha) {
                    try {
                        byte[] bytes = content.readAllBytes();
                        STORE.put(key, bytes);
                        return StorageResult.success(new PutReceipt("etag", sha, "v1"));
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                }

                @Override
                public StorageResult<ObjectStreamHandle> getObject(String key) {
                    byte[] bytes = STORE.get(key);
                    if (bytes == null) {
                        return StorageResult.failure(com.objectstorage.storage.StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey", "Missing");
                    }
                    return StorageResult.success(new ObjectStreamHandle(
                            new ByteArrayInputStream(bytes),
                            new ObjectMetadata(bytes.length, "etag", null, "application/octet-stream")));
                }

                @Override
                public StorageResult<ObjectStreamHandle> getObjectRange(String key, long start, long endInclusive) {
                    byte[] bytes = STORE.get(key);
                    if (bytes == null) {
                        return StorageResult.failure(com.objectstorage.storage.StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey", "Missing");
                    }
                    byte[] slice = Arrays.copyOfRange(bytes, (int) start, (int) endInclusive + 1);
                    return StorageResult.success(new ObjectStreamHandle(
                            new ByteArrayInputStream(slice),
                            new ObjectMetadata(slice.length, "etag", null, "application/octet-stream")));
                }

                @Override
                public StorageResult<ObjectMetadata> headObject(String key) {
                    byte[] bytes = STORE.get(key);
                    if (bytes == null) {
                        return StorageResult.failure(com.objectstorage.storage.StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey", "Missing");
                    }
                    return StorageResult.success(new ObjectMetadata(bytes.length, "etag", null, "application/octet-stream"));
                }

                @Override
                public StorageResult<PutReceipt> copyObject(String src, String dest) {
                    byte[] bytes = STORE.get(src);
                    if (bytes == null) {
                        return StorageResult.failure(com.objectstorage.storage.StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey", "Missing");
                    }
                    STORE.put(dest, bytes.clone());
                    return StorageResult.success(new PutReceipt("etag", null, "v1"));
                }

                @Override
                public StorageResult<Void> deleteObject(String key) {
                    STORE.remove(key);
                    return StorageResult.success(null);
                }
            };
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setup() {
        rateLimiter.clearAll();
        STORE.clear();
    }

    @Test
    void shouldServePreviewWithSecurityHeadersRange206And416AndRejectUnauthorizedOrQuarantined() throws Exception {
        HttpClient anon = newCookieClient();
        assertEquals(401, get(anon, "/api/v1/files/" + UUID.randomUUID() + "/preview").statusCode());

        HttpClient owner = newCookieClient();
        String ownerEmail = "p17-owner-" + UUID.randomUUID() + "@example.test";
        UUID ownerId = registerAndLogin(owner, ownerEmail);

        HttpClient other = newCookieClient();
        String otherEmail = "p17-other-" + UUID.randomUUID() + "@example.test";
        registerAndLogin(other, otherEmail);

        byte[] content = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.UTF_8);
        UUID fileId = uploadText(owner, "preview-range.txt", content);

        // 0. Fresh upload is quarantined (PENDING_SCAN) -> preview MUST be rejected with 404
        assertEquals(404, getBytes(owner, "/api/v1/files/" + fileId + "/preview", null).statusCode());

        // Simulate completed clean antivirus scan -> activate file & quota bucket for preview/delete checks
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'CLEAN', version_state = 'ACTIVE' WHERE file_id = ?", fileId);
        jdbcTemplate.update("UPDATE files SET file_state = 'ACTIVE' WHERE file_id = ?", fileId);
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = ?, reserved_bytes = 0 WHERE user_id = ?",
                content.length, ownerId);

        // 1. Full preview returns strict sandbox & privacy headers
        HttpResponse<byte[]> full = getBytes(owner, "/api/v1/files/" + fileId + "/preview?recordAccess=true", null);
        assertEquals(200, full.statusCode());
        assertArrayEquals(content, full.body());
        assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElse(""));
        assertEquals("nosniff", full.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("no-referrer", full.headers().firstValue("Referrer-Policy").orElse(""));
        assertTrue(full.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(full.headers().firstValue("Content-Security-Policy").orElse("").contains("sandbox"));
        assertTrue(full.headers().firstValue("Content-Disposition").orElse("").startsWith("inline;"));

        // 2. Range request returns exact 206 Partial Content slice
        HttpResponse<byte[]> partial = getBytes(owner, "/api/v1/files/" + fileId + "/preview", "bytes=0-9");
        assertEquals(206, partial.statusCode());
        assertEquals("bytes 0-9/" + content.length, partial.headers().firstValue("Content-Range").orElse(""));
        assertArrayEquals("0123456789".getBytes(StandardCharsets.UTF_8), partial.body());

        // 3. Out-of-bounds Range returns 416
        HttpResponse<byte[]> invalidRange = getBytes(owner, "/api/v1/files/" + fileId + "/preview", "bytes=999-1050");
        assertEquals(416, invalidRange.statusCode());

        // 4. Cross-account preview rejected with 404 (no existence leak)
        assertEquals(404, getBytes(other, "/api/v1/files/" + fileId + "/preview", null).statusCode());

        // 5. Quarantined (non-CLEAN) file preview rejected with 404 (no existence leak)
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'PENDING_SCAN' WHERE file_id = ?", fileId);
        assertEquals(404, getBytes(owner, "/api/v1/files/" + fileId + "/preview", null).statusCode());

        // Restore CLEAN then soft-delete: deleted file preview rejected with 404
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'CLEAN' WHERE file_id = ?", fileId);
        HttpResponse<String> del = delete(owner, "/api/v1/files/" + fileId);
        assertEquals(204, del.statusCode());
        assertEquals(404, getBytes(owner, "/api/v1/files/" + fileId + "/preview", null).statusCode());

        // Verify Recent recorded owner access
        Integer recentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_recent_files WHERE user_id = ? AND file_id = ?",
                Integer.class, ownerId, fileId);
        assertTrue(recentCount != null && recentCount >= 1);
    }

    @Test
    void shouldApprovePendingUserWithAtomicCustomQuotaAndAuditTrailAndDenyOrdinaryUsers() throws Exception {
        HttpClient admin = newCookieClient();
        String adminEmail = "p17-admin-" + UUID.randomUUID() + "@example.test";
        UUID adminId = registerAndLogin(admin, adminEmail);
        jdbcTemplate.update("UPDATE users SET role = 'ADMIN' WHERE user_id = ?", adminId);
        // Re-login so session picks up ROLE_ADMIN
        admin = newCookieClient();
        login(admin, adminEmail);

        HttpClient pending = newCookieClient();
        String pendingEmail = "p17-pending-" + UUID.randomUUID() + "@example.test";
        UUID pendingId = registerAndLogin(pending, pendingEmail);
        jdbcTemplate.update("UPDATE users SET approval_status = 'PENDING_APPROVAL' WHERE user_id = ?", pendingId);

        // Ordinary user cannot approve
        HttpClient user = newCookieClient();
        registerAndLogin(user, "p17-user-" + UUID.randomUUID() + "@example.test");
        assertEquals(403, postJson(user, "/api/v1/admin/users/" + pendingId + "/approve",
                "{\"maxQuotaBytes\":" + (250 * MIB) + "}").statusCode());

        // Invalid non-positive quota rejected with 400
        assertEquals(400, postJson(admin, "/api/v1/admin/users/" + pendingId + "/approve",
                "{\"maxQuotaBytes\":0}").statusCode());

        // Valid approval with 250 MiB custom quota succeeds atomically
        long targetQuota = 250 * MIB;
        HttpResponse<String> ok = postJson(admin, "/api/v1/admin/users/" + pendingId + "/approve",
                "{\"reason\":\"Approved with 250 MiB\",\"maxQuotaBytes\":" + targetQuota + "}");
        assertEquals(200, ok.statusCode(), ok.body());

        String approval = jdbcTemplate.queryForObject(
                "SELECT approval_status FROM users WHERE user_id = ?", String.class, pendingId);
        Long appliedQuota = jdbcTemplate.queryForObject(
                "SELECT max_quota_bytes FROM storage_quotas WHERE user_id = ?", Long.class, pendingId);
        assertEquals("APPROVED", approval);
        assertEquals(targetQuota, appliedQuota);

        Integer auditRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_logs WHERE target_user_id = ? AND action_type IN ('APPROVE', 'QUOTA_UPDATE')",
                Integer.class, pendingId);
        assertEquals(2, auditRows);
    }

    private UUID uploadText(HttpClient client, String filename, byte[] bytes) throws Exception {
        String csrf = csrf(client);
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/files"))
                .header("X-XSRF-TOKEN", csrf)
                .header("X-Upload-Filename", filename)
                .header("X-Expected-File-Size", String.valueOf(bytes.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-Content-Type", "text/plain")
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(res.statusCode() == 202 || res.statusCode() == 201 || res.statusCode() == 200,
                "Upload failed: " + res.statusCode() + " " + res.body());
        JsonNode json = objectMapper.readTree(res.body());
        return UUID.fromString(json.get("fileId").asString());
    }

    private UUID registerAndLogin(HttpClient client, String email) throws Exception {
        String token = csrf(client);
        HttpResponse<String> reg = postJson(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + TEST_PASS + "\"}", token);
        assertEquals(201, reg.statusCode(), reg.body());
        UUID uid = UUID.fromString(objectMapper.readTree(reg.body()).get("userId").asString());
        login(client, email);
        return uid;
    }

    private void login(HttpClient client, String email) throws Exception {
        String token = csrf(client);
        HttpResponse<String> res = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + TEST_PASS + "\"}", token);
        assertEquals(200, res.statusCode(), res.body());
    }

    private String csrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient client, String path, String range) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (range != null) b.header("Range", range);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json) throws Exception {
        return postJson(client, path, json, csrf(client));
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", token)
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("X-XSRF-TOKEN", csrf(client))
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
    }
}
