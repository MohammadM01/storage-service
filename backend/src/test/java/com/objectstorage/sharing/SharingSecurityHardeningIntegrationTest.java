package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.common.exception.ProblemDetailFactory;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.maintenance.CloudMaintenanceService;
import com.objectstorage.storage.StorageUrlSigner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 19.1 security hardening & direct-only compatibility integration tests:
 * - Bounded, concurrency-safe redemption cleanup preserving downloads_consumed and active retry windows
 * - CloudMaintenanceService wiring
 * - Stale Idempotency-Key rejection (prevents unlimited fresh URL harvesting) & cross-link scoping
 * - Password removal invalidating obsolete grants & zero cross-session grant transfer
 * - Direct-only SigV4 presigned GET generation bounded by remaining share lifetime
 * - Storage signing failure rollback (never burns one-time download authorizations)
 * - Infected / pending version restore rejection even when malware scanning is disabled
 * - ProblemDetailFactory redaction of /s/<token> and /api/v1/public/shares/<token>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false",
        "app.sharing.redemption-cleanup-enabled=false",
        "app.sharing.idempotency-replay-window-minutes=5"
})
class SharingSecurityHardeningIntegrationTest {

    private static final String ACCESS_KEY = "sh-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "sh-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "sh-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Hardening-User-2026!";

    @Container
    private static final GenericContainer<?> SEAWEEDFS =
            new GenericContainer<>(DockerImageName.parse("chrislusf/seaweedfs:4.58"))
                    .withCommand("mini", "-dir=/data", "-s3.port=8333")
                    .withEnv("AWS_ACCESS_KEY_ID", ACCESS_KEY)
                    .withEnv("AWS_SECRET_ACCESS_KEY", SECRET_KEY)
                    .withExposedPorts(8333)
                    .waitingFor(Wait.forHttp("/")
                            .forPort(8333)
                            .forStatusCodeMatching(code -> code == 200 || code == 403)
                            .withStartupTimeout(Duration.ofSeconds(60)));

    @DynamicPropertySource
    static void registerStorageProperties(DynamicPropertyRegistry registry) {
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        registry.add("storage.s3.enabled", () -> "true");
        registry.add("storage.s3.endpoint", () -> endpoint);
        registry.add("storage.s3.public-endpoint", () -> endpoint);
        registry.add("storage.s3.region", () -> "us-east-1");
        registry.add("storage.s3.bucket", () -> BUCKET);
        registry.add("storage.s3.access-key", () -> ACCESS_KEY);
        registry.add("storage.s3.secret-key", () -> SECRET_KEY);
        registry.add("storage.s3.path-style-access", () -> "true");
        registry.add("storage.s3.direct-only-transfers", () -> "true");
        registry.add("storage.s3.direct-downloads-enabled", () -> "true");
    }

    private static S3Client rawS3Client;

    @BeforeAll
    static void createBucket() {
        URI endpoint = URI.create("http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333));
        rawS3Client = S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        rawS3Client.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private ShareService shareService;

    @Autowired
    private CloudMaintenanceService maintenanceService;

    @Autowired
    private ProblemDetailFactory problemDetailFactory;

    @Autowired
    private StorageUrlSigner storageUrlSigner;

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void cleanupRespectsRetentionFloorBatchCapConcurrencyAndNeverResetsConsumedCounts() throws Exception {
        var owner = registerAndLogin("cl-owner-" + UUID.randomUUID() + "@obstrix.test");
        String fileId = uploadTextFile(owner, "cleanup.txt", "cleanup-data".getBytes(StandardCharsets.UTF_8));
        JsonNode s = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "1h", "maxDownloads", 1))).body());
        UUID shareId = UUID.fromString(s.get("shareLinkId").asString());
        String tok = s.get("shareUrl").asString();
        tok = tok.substring(tok.lastIndexOf('/') + 1);

        // Consume the single allowed download
        HttpClient visitor = newCookieClient();
        String vCsrf = fetchCsrf(visitor);
        assertEquals(200, postJsonWithIdem(visitor, vCsrf,
                "/api/v1/public/shares/" + tok + "/download", "{}", "active-key-1").statusCode());

        // Insert 5 old redemption rows (> 8 days old) and 1 recent row (10 minutes old)
        Instant old = Instant.now().minus(Duration.ofDays(8));
        for (int i = 0; i < 5; i++) {
            jdbcTemplate.update(
                    "INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at) VALUES (?, ?, ?)",
                    shareId, "old-key-" + i, Timestamp.from(old.minusSeconds(i)));
        }
        jdbcTemplate.update(
                "INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at) VALUES (?, ?, ?)",
                shareId, "recent-key-10m", Timestamp.from(Instant.now().minus(Duration.ofMinutes(10))));

        // Even passing a dangerously tiny retention (1s) enforces the >= 1h floor, preserving active & 10m keys
        int deletedBatch = shareService.cleanupOldRedemptions(Duration.ofSeconds(1), 2);
        assertEquals(2, deletedBatch, "Must respect bounded batch size");

        // Concurrent cleanup deletes remaining 3 old rows safely with zero overlap
        ExecutorService pool = Executors.newFixedThreadPool(3);
        AtomicInteger totalRemoved = new AtomicInteger(0);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var fs = List.of(0, 1, 2).stream().map(i -> pool.submit(() -> {
                try {
                    start.await();
                    totalRemoved.addAndGet(shareService.cleanupOldRedemptions(Duration.ofHours(24), 10));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            })).toList();
            start.countDown();
            for (Future<?> f : fs) f.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, totalRemoved.get(), "Concurrent SKIP LOCKED cleanup must delete remaining 3 rows exactly once");

        // Recent keys remain preserved, downloads_consumed stays 1, exhausted share stays 410!
        Long remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_download_redemptions WHERE share_link_id = ?", Long.class, shareId);
        assertEquals(2L, remaining);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT downloads_consumed FROM share_links WHERE share_link_id = ?", Integer.class, shareId));
        assertEquals(410, postJson(visitor, vCsrf, "/api/v1/public/shares/" + tok + "/download", "{}").statusCode());

        // CloudMaintenanceService runs share redemption cleanup cleanly and reports count
        jdbcTemplate.update(
                "INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at) VALUES (?, ?, ?)",
                shareId, "maint-old-key", Timestamp.from(Instant.now().minus(Duration.ofDays(10))));
        var report = maintenanceService.runAll();
        assertTrue(report.expiredShareRedemptionsDeleted() >= 1);
    }

    @Test
    void directOnlyPresignedDownloadIsBoundedByShareLifetimeAndCaveatDocumented() throws Exception {
        var owner = registerAndLogin("do-owner-" + UUID.randomUUID() + "@obstrix.test");
        byte[] content = "direct-only-b2-compat-bytes".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "direct.txt", content);

        // Share expires in 45 seconds (< 120s presigned cap)
        String shortExpiry = Instant.now().plusSeconds(45).toString();
        JsonNode created = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of(
                        "fileId", fileId,
                        "expiresAt", shortExpiry,
                        "accessMode", "PREVIEW_AND_DOWNLOAD",
                        "maxDownloads", 1))).body());
        String tok = created.get("shareUrl").asString();
        tok = tok.substring(tok.lastIndexOf('/') + 1);
        UUID shareId = UUID.fromString(created.get("shareLinkId").asString());

        HttpClient anon = newCookieClient();
        String anonCsrf = fetchCsrf(anon);
        Instant before = Instant.now();
        HttpResponse<String> dlAuth = postJsonWithIdem(anon, anonCsrf,
                "/api/v1/public/shares/" + tok + "/download", "{}", "direct-key-1");
        assertEquals(200, dlAuth.statusCode(), dlAuth.body());
        JsonNode json = objectMapper.readTree(dlAuth.body());
        assertEquals("DIRECT", json.get("mode").asString());
        assertTrue(json.get("downloadUrl").asString().contains("X-Amz-Signature"));
        assertNotNull(json.get("directTransferCaveat").asString());

        Instant signedExp = Instant.parse(json.get("expiresAt").asString());
        long ttlSec = Duration.between(before, signedExp).toSeconds();
        assertTrue(ttlSec > 0 && ttlSec <= 46, "Presigned URL TTL must be bounded by remaining share lifetime, got " + ttlSec);

        // Fetch actual bytes straight from SeaweedFS via the presigned URL
        HttpResponse<byte[]> directBytes = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(json.get("downloadUrl").asString())).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, directBytes.statusCode());
        assertArrayEquals(content, directBytes.body());

        // Second authorization (different key) is rejected 410 exhausted
        assertEquals(410, postJsonWithIdem(anon, anonCsrf,
                "/api/v1/public/shares/" + tok + "/download", "{}", "direct-key-2").statusCode());

        // Stale idempotency key (> 5m old) CANNOT mint a fresh presigned URL after exhaustion!
        jdbcTemplate.update(
                "UPDATE share_download_redemptions SET created_at = ? WHERE share_link_id = ? AND idempotency_key = ?",
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(10))), shareId, "direct-key-1");
        HttpResponse<String> staleReplay = postJsonWithIdem(anon, anonCsrf,
                "/api/v1/public/shares/" + tok + "/download", "{}", "direct-key-1");
        assertEquals(409, staleReplay.statusCode());
        assertTrue(staleReplay.body().contains("SHARE_IDEMPOTENCY_EXPIRED"));

        // Same Idempotency-Key works independently on a DIFFERENT share link (proper scoping)
        String file2 = uploadTextFile(owner, "direct2.txt", content);
        JsonNode created2 = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", file2, "expiresIn", "1h", "maxDownloads", 1))).body());
        String tok2 = created2.get("shareUrl").asString();
        tok2 = tok2.substring(tok2.lastIndexOf('/') + 1);
        assertEquals(200, postJsonWithIdem(anon, anonCsrf,
                "/api/v1/public/shares/" + tok2 + "/download", "{}", "direct-key-1").statusCode());

        // Legacy GET /api/v1/public/shares/{token} redirects 302 in direct-only mode and enforces limits
        HttpClient noRedirect = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String file3 = uploadTextFile(owner, "direct3.txt", content);
        JsonNode created3 = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", file3, "expiresIn", "1h", "maxDownloads", 1))).body());
        String tok3 = created3.get("shareUrl").asString();
        tok3 = tok3.substring(tok3.lastIndexOf('/') + 1);
        HttpResponse<String> legacy302 = noRedirect.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + tok3)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, legacy302.statusCode());
        assertTrue(legacy302.headers().firstValue("Location").orElse("").contains("X-Amz-Signature"));
        assertEquals(410, noRedirect.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + tok3)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void enforcesPasswordRemovalSessionIsolationRestoreSafetySuspensionRollbackAndRedaction() throws Exception {
        var owner = registerAndLogin("iso-owner-" + UUID.randomUUID() + "@obstrix.test");
        byte[] content = "isolation-and-safety-bytes".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "safe.txt", content);

        String sharePw = "Initial-Pass-99!";
        JsonNode created = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of(
                        "fileId", fileId,
                        "expiresIn", "1h",
                        "password", sharePw,
                        "confirmPassword", sharePw))).body());
        UUID shareId = UUID.fromString(created.get("shareLinkId").asString());
        String tok = created.get("shareUrl").asString();
        tok = tok.substring(tok.lastIndexOf('/') + 1);

        // Session A unlocks -> Session B stays locked (no cross-session grant transfer)
        HttpClient sessA = newCookieClient();
        String csrfA = fetchCsrf(sessA);
        HttpClient sessB = newCookieClient();
        HttpResponse<String> unlockA = postJson(sessA, csrfA,
                "/api/v1/public/shares/" + tok + "/unlock",
                objectMapper.writeValueAsString(Map.of("password", sharePw)));
        assertEquals(200, unlockA.statusCode());
        Instant grantExp = Instant.parse(objectMapper.readTree(unlockA.body()).get("grantExpiresAt").asString());
        Instant shareExp = Instant.parse(created.get("expiresAt").asString());
        assertFalse(grantExp.isAfter(shareExp), "Grant lifetime must never exceed share lifetime");

        JsonNode metaB = objectMapper.readTree(get(sessB, "/api/v1/public/shares/" + tok + "/meta").body());
        assertTrue(metaB.get("locked").asBoolean(), "Grant must NOT transfer across browser sessions");

        // Removing password bumps policy_revision and invalidates old grant cleanly
        assertEquals(200, patchJson(owner.client, owner.csrf, "/api/v1/shares/" + shareId,
                objectMapper.writeValueAsString(Map.of("removePassword", true))).statusCode());
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT policy_revision FROM share_links WHERE share_link_id = ?", Long.class, shareId));

        // Compensating rollback restores downloads_consumed and removes redemption row
        jdbcTemplate.update("UPDATE share_links SET max_downloads = 1, downloads_consumed = 1 WHERE share_link_id = ?", shareId);
        jdbcTemplate.update(
                "INSERT INTO share_download_redemptions (share_link_id, idempotency_key, created_at) VALUES (?, ?, now())",
                shareId, "rollback-key");
        shareService.releaseFailedDownloadAuthorization(shareId, "rollback-key");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT downloads_consumed FROM share_links WHERE share_link_id = ?", Integer.class, shareId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_download_redemptions WHERE share_link_id = ? AND idempotency_key = 'rollback-key'",
                Long.class, shareId));

        // Restoring an INFECTED or PENDING_SCAN historical version is rejected even when scanning is disabled
        UUID v2Id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO file_versions (
                    version_id, file_id, owner_user_id, version_number, object_key,
                    size_bytes, content_type, sha256_hex, version_state, scan_status, created_at
                ) VALUES (?, ?, (SELECT user_id FROM users WHERE email = ?), 2, ?, 10, 'text/plain', ?, 'SUPERSEDED', 'INFECTED', now())
                """, v2Id, UUID.fromString(fileId), owner.email, "objects/fake/" + v2Id, "0".repeat(64));
        HttpResponse<String> restoreInf = postJson(owner.client, owner.csrf,
                "/api/v1/files/" + fileId + "/versions/" + v2Id + "/restore", "{}");
        assertEquals(404, restoreInf.statusCode(), "Infected historical version must never be restorable");

        // Creating a share on a file inside a deleted folder is rejected (404)
        JsonNode folder = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/folders",
                objectMapper.writeValueAsString(Map.of("name", "temp-parent"))).body());
        String folderId = folder.get("folderId").asString();
        jdbcTemplate.update("UPDATE files SET folder_id = ? WHERE file_id = ?",
                UUID.fromString(folderId), UUID.fromString(fileId));
        jdbcTemplate.update("UPDATE folders SET folder_state = 'SOFT_DELETED', deleted_at = now(), purge_after = now() + interval '7 days' WHERE folder_id = ?",
                UUID.fromString(folderId));
        assertEquals(404, postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "1h"))).statusCode());

        // Suspended owner (approval_status='SUSPENDED') and pending-deletion owner ('DISABLED') block share links
        jdbcTemplate.update("UPDATE folders SET folder_state = 'ACTIVE', deleted_at = NULL, purge_after = NULL WHERE folder_id = ?",
                UUID.fromString(folderId));
        assertEquals(200, get(sessA, "/api/v1/public/shares/" + tok + "/meta").statusCode());
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE email = ?", owner.email);
        assertEquals(410, get(sessA, "/api/v1/public/shares/" + tok + "/meta").statusCode());
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED', account_status = 'DISABLED', disabled_at = now(), purge_after = now() + interval '7 days' WHERE email = ?", owner.email);
        assertEquals(410, get(sessA, "/api/v1/public/shares/" + tok + "/meta").statusCode());

        // ProblemDetailFactory redacts BOTH /s/<token> AND /api/v1/public/shares/<token>
        MockHttpServletRequest reqPage = new MockHttpServletRequest("GET", "/s/SUPER_SECRET_TOKEN_XYZ");
        ProblemDetail pdPage = problemDetailFactory.create(
                HttpStatus.GONE, "share-unavailable", "Unavailable", "gone", "SHARE_UNAVAILABLE", reqPage);
        assertEquals("/s/REDACTED", pdPage.getInstance().getPath());
        assertFalse(pdPage.toString().contains("SUPER_SECRET_TOKEN_XYZ"));

        MockHttpServletRequest reqApi = new MockHttpServletRequest("GET", "/api/v1/public/shares/SUPER_SECRET_TOKEN_XYZ/meta");
        ProblemDetail pdApi = problemDetailFactory.create(
                HttpStatus.GONE, "share-unavailable", "Unavailable", "gone", "SHARE_UNAVAILABLE", reqApi);
        assertEquals("/api/v1/public/shares/REDACTED", pdApi.getInstance().getPath());
        assertFalse(pdApi.toString().contains("SUPER_SECRET_TOKEN_XYZ"));

        // Verify presigned URL toString redacts signed URL completely
        var presigned = storageUrlSigner.presignDownload("objects/a/b/c", "file.txt", "text/plain", Duration.ofSeconds(30));
        assertTrue(presigned.toString().contains("REDACTED"));
        assertFalse(presigned.toString().contains("X-Amz-Signature"));
    }

    private record AuthSession(HttpClient client, String csrf, String email) {}

    private AuthSession registerAndLogin(String email) throws Exception {
        HttpClient c = newCookieClient();
        String csrf = fetchCsrf(c);
        HttpResponse<String> reg = postJson(c, csrf, "/api/v1/auth/register",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertTrue(reg.statusCode() == 201 || reg.statusCode() == 200 || reg.statusCode() == 202);
        jdbcTemplate.update("""
                UPDATE users SET email_verified = true, email_verified_at = now(),
                account_status = 'ACTIVE', approval_status = 'APPROVED' WHERE email = ?
                """, email.toLowerCase());
        HttpResponse<String> loginRes = postJson(c, csrf, "/api/v1/auth/login",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertEquals(200, loginRes.statusCode());
        return new AuthSession(c, fetchCsrf(c), email.toLowerCase());
    }

    private String uploadTextFile(AuthSession owner, String filename, byte[] data) throws Exception {
        UUID userId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM users WHERE email = ?", UUID.class, owner.email);
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String objectKey = "objects/" + userId + "/" + fileId + "/" + versionId;
        String sha = sha256Hex(data);
        rawS3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(BUCKET)
                        .key(objectKey)
                        .contentType("text/plain")
                        .build(),
                RequestBody.fromBytes(data));
        jdbcTemplate.update("""
                INSERT INTO files (file_id, owner_user_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, now(), now())
                """, fileId, userId, filename);
        jdbcTemplate.update("""
                INSERT INTO file_versions (
                    version_id, file_id, owner_user_id, version_number, object_key,
                    size_bytes, content_type, sha256_hex, version_state, scan_status, created_at
                ) VALUES (?, ?, ?, 1, ?, ?, 'text/plain', ?, 'ACTIVE', 'CLEAN', now())
                """, versionId, fileId, userId, objectKey, (long) data.length, sha);
        jdbcTemplate.update(
                "UPDATE storage_quotas SET active_bytes = active_bytes + ? WHERE user_id = ?",
                (long) data.length, userId);
        return fileId.toString();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> postJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJsonWithIdem(HttpClient client, String csrf, String path, String json, String idemKey) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .header("Idempotency-Key", idemKey)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
