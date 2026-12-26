package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanOutcome;
import com.objectstorage.scanning.ScanResult;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.upload.MalwareScanWorker;
import com.objectstorage.upload.MultipartExpiryWorker;
import com.objectstorage.upload.MultipartUploadService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 20.2.2 safety verification (PostgreSQL 17 + SeaweedFS 4.58 Testcontainers + mocked
 * {@link MalwareScanner}):
 * - Deferred multipart cleanup after destination deletion, exact-once reservation release,
 *   physical removal verification, and idempotent worker re-execution.
 * - Malware scan + collaborative authorization races (revoke, contributor suspension, owner
 *   suspension, transient outage recovery, harmless synthetic infection rejection preserving v1).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false",
        "app.multipart.worker-enabled=false",
        "malware.scan.enabled=true",
        "malware.scan.worker-enabled=false",
        "malware.scan.max-attempts=3",
        "malware.scan.base-backoff-seconds=1"
})
class EditorSafetyAndCleanupIntegrationTest {

    private static final String ACCESS_KEY = "es-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "es-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "es-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Editor-Safety-User-2026!";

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

    private static S3Client s3Client;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        registry.add("storage.s3.enabled", () -> "true");
        registry.add("storage.s3.endpoint", () -> endpoint);
        registry.add("storage.s3.region", () -> "us-east-1");
        registry.add("storage.s3.bucket", () -> BUCKET);
        registry.add("storage.s3.access-key", () -> ACCESS_KEY);
        registry.add("storage.s3.secret-key", () -> SECRET_KEY);
        registry.add("storage.s3.path-style-access", () -> "true");
    }

    @BeforeAll
    static void initBucket() {
        URI endpoint = URI.create("http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333));
        s3Client = S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        s3Client.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
    }

    @MockitoBean
    private MalwareScanner malwareScanner;

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private MalwareScanWorker scanWorker;

    @Autowired
    private ObjectCleanupWorker cleanupWorker;

    @Autowired
    private MultipartExpiryWorker expiryWorker;

    @Autowired
    private MultipartUploadService multipartUploadService;

    @BeforeEach
    void resetDefaults() {
        rateLimiter.clearAll();
        reset(malwareScanner);
        when(malwareScanner.checkHealth()).thenReturn(new ScannerHealth(
                "UP", "Mock ClamAV ready", 1L, "ClamAV 1.5.5", "28220", Instant.now(), 1L, true));
    }

    private record SessionClient(UUID userId, String email, HttpClient client, String csrf) {}

    @Test
    void deferredCleanupAfterDestinationDeletionRemovesPartsObjectAndReleasesQuotaOnce() throws Exception {
        var owner = registerAndLogin("dc-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("dc-ed-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "DeletedDest");
        grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        byte[] content = "Deferred cleanup payload 0123456789 ".repeat(120).getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);

        // 1. Initiate collaborative multipart upload and upload part 1
        HttpResponse<String> init = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", folderId,
                "filename", "deferred.txt",
                "expectedSizeBytes", content.length,
                "expectedSha256", sha,
                "contentType", "text/plain",
                "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init.statusCode(), init.body());
        UUID uploadId = UUID.fromString(objectMapper.readTree(init.body()).get("uploadId").asString());
        String objectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM upload_sessions WHERE upload_id = ?", String.class, uploadId);
        UUID versionId = jdbcTemplate.queryForObject(
                "SELECT target_version_id FROM upload_sessions WHERE upload_id = ?", UUID.class, uploadId);
        UUID fileId = jdbcTemplate.queryForObject(
                "SELECT target_file_id FROM upload_sessions WHERE upload_id = ?", UUID.class, uploadId);

        assertEquals(200, putBytes(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/parts/1",
                content, sha).statusCode());

        // Confirm incomplete multipart upload exists in SeaweedFS and owner quota is reserved.
        assertTrue(countMultipartUploads(objectKey) >= 1, "Expected active multipart upload in SeaweedFS");
        assertEquals(content.length, reservedBytes(owner.userId));
        assertEquals(0L, activeBytes(owner.userId));

        // 2. Soft-delete destination folder while upload is in progress, then call /complete
        assertEquals(204, deleteReq(owner, "/api/v1/folders/" + folderId).statusCode());
        HttpResponse<String> comp = postJson(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/complete", Map.of());
        assertEquals(403, comp.statusCode(), comp.body());

        // 3. Explicitly run deferred cleanup worker (MultipartExpiryWorker) and verify clean state
        expiryWorker.runExpirySweep();
        assertEquals(0, countMultipartUploads(objectKey), "Incomplete multipart upload must be removed");
        assertEquals(0, countObjectsByPrefix(objectKey), "No unpublished destination object/version may remain");
        assertEquals("CANCELLED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, uploadId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, versionId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, fileId));
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_type = 'UPLOAD_EXPIRY' AND target_id = ?",
                String.class, uploadId));
        assertEquals(0L, reservedBytes(owner.userId));
        assertEquals(0L, activeBytes(owner.userId));
        assertEquals(0L, pendingCleanupBytes(owner.userId));
        assertEquals(0L, reservedBytes(editor.userId));

        // 4. Repeated cleanup execution must be strictly idempotent
        var secondSweep = expiryWorker.runExpirySweep();
        assertEquals(0, secondSweep.cleanupCompleted());
        assertTrue(multipartUploadService.cleanupTerminalSessionNow(uploadId));
        assertEquals(0L, reservedBytes(owner.userId));
        assertEquals(0L, pendingCleanupBytes(owner.userId));

        // 5. Simulate an explicitly deferred (not yet run) UPLOAD_EXPIRY job on a second session
        String folder2 = createFolder(owner, null, "DeferredQueue");
        grantShare(owner, "FOLDER", folder2, editor.email, "EDITOR");
        HttpResponse<String> init2 = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", folder2,
                "filename", "queued-cleanup.txt",
                "expectedSizeBytes", content.length,
                "expectedSha256", sha,
                "contentType", "text/plain",
                "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init2.statusCode());
        UUID uploadId2 = UUID.fromString(objectMapper.readTree(init2.body()).get("uploadId").asString());
        String objectKey2 = jdbcTemplate.queryForObject(
                "SELECT object_key FROM upload_sessions WHERE upload_id = ?", String.class, uploadId2);
        assertEquals(200, putBytes(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId2 + "/parts/1",
                content, sha).statusCode());

        // Transition session directly to EXPIRED with a pending UPLOAD_EXPIRY job (simulating crash before inline cleanup).
        Timestamp earlierCreated = Timestamp.from(Instant.now().minusSeconds(120));
        Timestamp past = Timestamp.from(Instant.now().minusSeconds(60));
        jdbcTemplate.update("""
                UPDATE upload_sessions
                SET session_state = 'EXPIRED', created_at = ?, last_activity_at = ?, updated_at = ?, expires_at = ?
                WHERE upload_id = ?
                """, earlierCreated, earlierCreated, past, past, uploadId2);
        jdbcTemplate.update("""
                INSERT INTO background_jobs (job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, attempts, max_attempts, next_run_at, created_at, updated_at)
                VALUES (?, 'UPLOAD_EXPIRY', 'UPLOAD_SESSION', ?, '{"reason":"TEST_DEFERRED"}'::jsonb,
                    'PENDING', 0, 0, 3, ?, ?, ?)
                """, UUID.randomUUID(), uploadId2, past, past, past);

        // BEFORE worker runs, quota MUST still be reserved!
        assertEquals(content.length, reservedBytes(owner.userId));
        assertTrue(countMultipartUploads(objectKey2) >= 1);

        // AFTER worker runs, multipart removed, object absent, quota released EXACTLY ONCE.
        var sweep2 = expiryWorker.runExpirySweep();
        assertEquals(1, sweep2.cleanupCompleted());
        assertEquals(0, countMultipartUploads(objectKey2));
        assertEquals(0, countObjectsByPrefix(objectKey2));
        assertEquals(0L, reservedBytes(owner.userId));
        assertEquals(0L, pendingCleanupBytes(owner.userId));

        // Repeat sweep -> idempotent no-op
        assertEquals(0, expiryWorker.runExpirySweep().cleanupCompleted());
        assertEquals(0L, reservedBytes(owner.userId));
    }

    @Test
    void malwareScanEnforcesRevocationSuspensionOutageAndProtectsExistingActiveVersion() throws Exception {
        var owner = registerAndLogin("ms-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ms-ed-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "ScanCollab");
        String shareId = grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        // 1. Permission revoked DURING malware scanning -> never becomes ACTIVE, cleaned up!
        byte[] p1 = "Payload waiting for scan before revoke\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = uploadSharedSimple(editor, folderId, "revoked-scan.txt", p1);
        assertEquals(202, up1.statusCode(), up1.body());
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID file1 = UUID.fromString(j1.get("fileId").asString());
        UUID ver1 = UUID.fromString(j1.get("versionId").asString());
        String key1 = jdbcTemplate.queryForObject("SELECT object_key FROM file_versions WHERE version_id = ?", String.class, ver1);

        assertEquals(200, deleteReq(owner, "/api/v1/private-shares/" + shareId).statusCode());
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), p1.length, 3L));
        assertTrue(scanWorker.scanSingleVersion(ver1));

        assertEquals("FAILED", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file1));
        assertEquals("PENDING_CLEANUP", jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, ver1));
        assertEquals("SHARED_ACCESS_REVOKED", jdbcTemplate.queryForObject("SELECT scan_error_code FROM file_versions WHERE version_id = ?", String.class, ver1));
        assertEquals(p1.length, pendingCleanupBytes(owner.userId));
        cleanupWorker.runCleanupBatch();
        assertEquals("PURGED", jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, ver1));
        assertEquals(0, countObjectsByPrefix(key1));
        assertEquals(0L, pendingCleanupBytes(owner.userId));
        assertEquals(0L, activeBytes(owner.userId));
        // Repeated cleanup is idempotent
        assertEquals(0, cleanupWorker.runCleanupBatch().jobsClaimed());

        // Restore share for next checks
        grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        // 2. Contributor suspended DURING verification/scan -> never becomes ACTIVE!
        byte[] p2 = "Payload with suspended contributor\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up2 = uploadSharedSimple(editor, folderId, "susp-ed.txt", p2);
        assertEquals(202, up2.statusCode(), up2.body());
        UUID file2 = UUID.fromString(objectMapper.readTree(up2.body()).get("fileId").asString());
        UUID ver2 = UUID.fromString(objectMapper.readTree(up2.body()).get("versionId").asString());

        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", editor.userId);
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), p2.length, 2L));
        assertTrue(scanWorker.scanSingleVersion(ver2));
        assertEquals("FAILED", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file2));
        assertEquals("SHARED_ACCESS_REVOKED", jdbcTemplate.queryForObject("SELECT scan_error_code FROM file_versions WHERE version_id = ?", String.class, ver2));
        cleanupWorker.runCleanupBatch();
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", editor.userId);

        // 3. Owner suspended DURING verification/scan -> never becomes ACTIVE!
        byte[] p3 = "Payload with suspended owner\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up3 = uploadSharedSimple(editor, folderId, "susp-own.txt", p3);
        assertEquals(202, up3.statusCode(), up3.body());
        UUID file3 = UUID.fromString(objectMapper.readTree(up3.body()).get("fileId").asString());
        UUID ver3 = UUID.fromString(objectMapper.readTree(up3.body()).get("versionId").asString());

        jdbcTemplate.update("""
                UPDATE users
                SET account_status = 'DISABLED', disabled_at = now(), purge_after = now() + interval '7 days'
                WHERE user_id = ?
                """, owner.userId);
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), p3.length, 2L));
        assertTrue(scanWorker.scanSingleVersion(ver3));
        assertEquals("FAILED", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file3));
        assertEquals("ACCOUNT_DISABLED", jdbcTemplate.queryForObject("SELECT scan_error_code FROM file_versions WHERE version_id = ?", String.class, ver3));
        cleanupWorker.runCleanupBatch();
        jdbcTemplate.update("""
                UPDATE users
                SET account_status = 'ACTIVE', disabled_at = NULL, purge_after = NULL
                WHERE user_id = ?
                """, owner.userId);

        // 4. Scanner temporarily unavailable -> stays quarantined, then recovers to CLEAN & ACTIVE!
        byte[] p4 = "Clean collaborative file after scanner outage.\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up4 = uploadSharedSimple(editor, folderId, "resilient.txt", p4);
        assertEquals(202, up4.statusCode(), up4.body());
        UUID file4 = UUID.fromString(objectMapper.readTree(up4.body()).get("fileId").asString());
        UUID ver4 = UUID.fromString(objectMapper.readTree(up4.body()).get("versionId").asString());

        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.failure(ScanOutcome.SCANNER_UNAVAILABLE, "SCANNER_UNAVAILABLE", null, null, 0L, 1L));
        assertTrue(scanWorker.scanSingleVersion(ver4));
        assertEquals("PENDING_SCAN", jdbcTemplate.queryForObject("SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, ver4));
        assertEquals("PENDING_CREATION", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file4));
        assertEquals(404, get(editor, "/api/v1/shared-with-me/files/" + file4 + "/stream").statusCode());

        // Make retry job due and recover with CLEAN scan
        jdbcTemplate.update("UPDATE background_jobs SET next_run_at = ? WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Timestamp.from(Instant.now().minusSeconds(5)), ver4);
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), p4.length, 4L));
        assertTrue(scanWorker.scanSingleVersion(ver4));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file4));
        assertEquals("CLEAN", jdbcTemplate.queryForObject("SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, ver4));
        assertEquals(p4.length, activeBytes(owner.userId));
        assertEquals(0L, activeBytes(editor.userId));

        // 5. Harmless synthetic INFECTED replacement version -> rejected & cleaned, v1 stays ACTIVE & intact!
        long lockV1 = jdbcTemplate.queryForObject("SELECT lock_version FROM files WHERE file_id = ?", Long.class, file4);
        byte[] badReplacement = "Harmless synthetic EICAR-mock test fixture (NOT real malware).\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> repl = uploadSharedNewVersion(editor, file4.toString(), "resilient.txt", badReplacement, "\"v" + lockV1 + "\"");
        assertEquals(202, repl.statusCode(), repl.body());
        UUID badVerId = UUID.fromString(objectMapper.readTree(repl.body()).get("versionId").asString());
        String badKey = jdbcTemplate.queryForObject("SELECT object_key FROM file_versions WHERE version_id = ?", String.class, badVerId);

        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.infected("Synthetic.Test-Signature", "ClamAV 1.5.5/28220", Instant.now(), badReplacement.length, 2L));
        assertTrue(scanWorker.scanSingleVersion(badVerId));
        assertEquals("INFECTED", jdbcTemplate.queryForObject("SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, badVerId));
        assertEquals("PENDING_CLEANUP", jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, badVerId));
        assertEquals(badReplacement.length, pendingCleanupBytes(owner.userId));

        cleanupWorker.runCleanupBatch();
        assertEquals("PURGED", jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, badVerId));
        assertEquals(0, countObjectsByPrefix(badKey));
        assertEquals(0L, pendingCleanupBytes(owner.userId));
        assertEquals(0L, reservedBytes(owner.userId));

        // Original clean v1 MUST remain ACTIVE and byte-identical!
        assertEquals("ACTIVE", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, file4));
        assertEquals(p4.length, activeBytes(owner.userId));
        assertArrayEquals(p4, getBytes(owner, "/api/v1/files/" + file4 + "/content").body());

        // 6. Access revoked during replacement version scan also preserves v1 cleanly!
        byte[] pRevRepl = "Replacement revoked mid-scan\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> repl2 = uploadSharedNewVersion(editor, file4.toString(), "resilient.txt", pRevRepl, "\"v" + lockV1 + "\"");
        assertEquals(202, repl2.statusCode(), repl2.body());
        UUID revVerId = UUID.fromString(objectMapper.readTree(repl2.body()).get("versionId").asString());
        // Revoke current share
        HttpResponse<String> collabs = get(owner, "/api/v1/private-shares/resource/FOLDER/" + folderId);
        for (JsonNode c : objectMapper.readTree(collabs.body()).get("collaborators")) {
            if (editor.email.equals(c.get("email").asString())) {
                assertEquals(200, deleteReq(owner, "/api/v1/private-shares/" + c.get("shareId").asString()).statusCode());
            }
        }
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), pRevRepl.length, 2L));
        assertTrue(scanWorker.scanSingleVersion(revVerId));
        assertEquals("SHARED_ACCESS_REVOKED", jdbcTemplate.queryForObject("SELECT scan_error_code FROM file_versions WHERE version_id = ?", String.class, revVerId));
        cleanupWorker.runCleanupBatch();
        assertEquals("PURGED", jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, revVerId));
        assertArrayEquals(p4, getBytes(owner, "/api/v1/files/" + file4 + "/content").body());
        assertEquals(p4.length, activeBytes(owner.userId));
        assertEquals(0L, pendingCleanupBytes(owner.userId));
        assertEquals(0L, reservedBytes(owner.userId));
        assertEquals(0L, activeBytes(editor.userId));
        assertFalse(jdbcTemplate.queryForObject("SELECT version_state FROM file_versions WHERE version_id = ?", String.class, ver4).isBlank());
    }

    // --- Helpers ---

    private int countMultipartUploads(String objectKey) {
        return s3Client.listMultipartUploads(ListMultipartUploadsRequest.builder()
                .bucket(BUCKET).prefix(objectKey).build()).uploads().size();
    }

    private int countObjectsByPrefix(String prefix) {
        return s3Client.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(BUCKET).prefix(prefix).build()).contents().size();
    }

    private SessionClient registerAndLogin(String email) throws Exception {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, approval_status, account_status,
                                   email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'USER', 'APPROVED', 'ACTIVE', TRUE, now(), now(), now())
                """, userId, email, passwordEncoder.encode(USER_PASSWORD));
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes,
                                            recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1073741824, 0, 0, 0, 0, 0, now())
                """, userId);
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginRes = postRawJson(client, csrf, "/api/v1/auth/login",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertEquals(200, loginRes.statusCode(), loginRes.body());
        return new SessionClient(userId, email, client, fetchCsrf(client));
    }

    private String createFolder(SessionClient user, UUID parentId, String name) throws Exception {
        Map<String, Object> body = parentId == null
                ? Map.of("name", name)
                : Map.of("name", name, "parentFolderId", parentId.toString());
        HttpResponse<String> res = postJson(user, "/api/v1/folders", body);
        assertEquals(201, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("folderId").asString();
    }

    private String grantShare(SessionClient owner, String type, String resId, String email, String perm) throws Exception {
        HttpResponse<String> res = postJson(owner, "/api/v1/private-shares", Map.of(
                "resourceType", type, "resourceId", resId, "emails", List.of(email), "permission", perm));
        assertEquals(200, res.statusCode(), res.body());
        HttpResponse<String> collabs = get(owner, "/api/v1/private-shares/resource/" + type + "/" + resId);
        for (JsonNode c : objectMapper.readTree(collabs.body()).get("collaborators")) {
            if (email.equals(c.get("email").asString())) return c.get("shareId").asString();
        }
        throw new IllegalStateException("Share not created for " + email);
    }

    private HttpResponse<String> uploadSharedSimple(SessionClient user, String folderId, String filename, byte[] body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri("/api/v1/shared-with-me/folders/" + folderId + "/files"))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(body.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> uploadSharedNewVersion(SessionClient user, String fileId, String filename,
                                                          byte[] body, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/v1/shared-with-me/files/" + fileId + "/versions"))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(body.length))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return user.client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putBytes(SessionClient user, String path, byte[] body, String shaHex) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Expected-Part-Size", String.valueOf(body.length))
                .header("X-Part-SHA256", shaHex)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJsonWithIdem(SessionClient user, String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(SessionClient user, String path, Object body) throws Exception {
        return postRawJson(user.client, user.csrf, path, objectMapper.writeValueAsString(body));
    }

    private HttpResponse<String> postRawJson(HttpClient client, String csrf, String path, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> deleteReq(SessionClient user, String path) throws Exception {
        return user.client.send(
                HttpRequest.newBuilder(uri(path)).header("X-XSRF-TOKEN", user.csrf).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(SessionClient user, String path) throws Exception {
        return user.client.send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(SessionClient user, String path) throws Exception {
        return user.client.send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private long activeBytes(UUID u) { return qLong("SELECT active_bytes FROM storage_quotas WHERE user_id = ?", u); }
    private long reservedBytes(UUID u) { return qLong("SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", u); }
    private long pendingCleanupBytes(UUID u) { return qLong("SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", u); }
    private long qLong(String sql, UUID u) { Long v = jdbcTemplate.queryForObject(sql, Long.class, u); return v == null ? 0L : v; }
    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
    private static String shortId() { return UUID.randomUUID().toString().substring(0, 8); }
}
