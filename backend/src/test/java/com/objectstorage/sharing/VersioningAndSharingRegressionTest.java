package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.file.ObjectCleanupWorker;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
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
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused independent regression tests covering versioning, sharing, quota, recycle-bin,
 * account disablement, and cleanup Safety Gate #5 edge cases prior to multipart rollout.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false"
})
class VersioningAndSharingRegressionTest {

    private static final String ACCESS_KEY = "reg-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "reg-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "reg-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

    @Container
    static final GenericContainer<?> SEAWEEDFS =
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
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        s3Client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        s3Client.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectCleanupWorker cleanupWorker;

    private record UserSession(HttpClient client, String csrf, UUID userId, String email) {
    }

    @Test
    void concurrentNewVersionUploadsAllowSingleWinnerWithSameIfMatch() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "CONC-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "c.txt", v1, "CANCEL", null, sha256Hex(v1));
        assertEquals(201, up1.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(up1.body()).get("fileId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        byte[] a = "CONC-A\n".getBytes(StandardCharsets.UTF_8);
        byte[] b = "CONC-B\n".getBytes(StandardCharsets.UTF_8);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return upload(u, "/api/v1/files/" + fileId + "/versions", "c.txt", a, "NEW_VERSION", etag, sha256Hex(a)).statusCode();
            });
            Future<Integer> f2 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return upload(u, "/api/v1/files/" + fileId + "/versions", "c.txt", b, "NEW_VERSION", etag, sha256Hex(b)).statusCode();
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            List<Integer> codes = List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
            assertEquals(1L, codes.stream().filter(c -> c == 201).count(), "Expected exactly one 201 winner: " + codes);
            assertEquals(1L, codes.stream().filter(c -> c == 412 || c == 409).count(), "Expected one conflict: " + codes);
        } finally {
            exec.shutdownNow();
        }

        JsonNode hist = objectMapper.readTree(get(u.client(), "/api/v1/files/" + fileId + "/versions").body());
        assertEquals(2, hist.get("versions").size());
        assertEquals(0L, reservedBytes(u.userId()));
    }

    @Test
    void concurrentRestoresAllowSingleWinnerWithSameIfMatch() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "REST-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "r.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag1 = up1.headers().firstValue("ETag").orElseThrow();

        byte[] v2 = "REST-V2\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up2 = upload(u, "/api/v1/files/" + fileId + "/versions", "r.txt", v2, "NEW_VERSION", etag1, sha256Hex(v2));
        String etag2 = up2.headers().firstValue("ETag").orElseThrow();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/files/" + fileId + "/versions/" + v1Id + "/restore", etag2).statusCode();
            });
            Future<Integer> f2 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/files/" + fileId + "/versions/" + v1Id + "/restore", etag2).statusCode();
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            List<Integer> codes = List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
            assertEquals(1L, codes.stream().filter(c -> c == 201).count(), "Expected exactly one 201 restore: " + codes);
            assertEquals(1L, codes.stream().filter(c -> c == 412 || c == 409).count(), "Expected one conflict: " + codes);
        } finally {
            exec.shutdownNow();
        }

        assertEquals(3, objectMapper.readTree(get(u.client(), "/api/v1/files/" + fileId + "/versions").body()).get("versions").size());
        assertEquals(0L, reservedBytes(u.userId()));
    }

    @Test
    void failedV6ReplacementPreservesV1ThroughV5AndActiveShare() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "KEEP-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "keep.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        String rawToken = createShareToken(u, fileId, v1Id);

        for (int i = 2; i <= 5; i++) {
            byte[] data = ("KEEP-V" + i + "\n").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> upN = upload(u, "/api/v1/files/" + fileId + "/versions", "keep.txt", data, "NEW_VERSION", etag, sha256Hex(data));
            assertEquals(201, upN.statusCode());
            etag = upN.headers().firstValue("ETag").orElseThrow();
        }

        // Send bad SHA-256 on V6 -> 422 CHECKSUM_MISMATCH
        byte[] bad = "BAD-V6-DATA\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up6Bad = upload(u, "/api/v1/files/" + fileId + "/versions", "keep.txt", bad, "NEW_VERSION", etag, "0".repeat(64));
        assertEquals(422, up6Bad.statusCode());

        JsonNode hist = objectMapper.readTree(get(u.client(), "/api/v1/files/" + fileId + "/versions").body());
        assertEquals(5, hist.get("versions").size());
        assertEquals(5, hist.get("versions").get(0).get("versionNumber").asInt());
        assertEquals(1, hist.get("versions").get(4).get("versionNumber").asInt());

        HttpResponse<byte[]> pubRes = getBytes(newCookieClient(), "/api/v1/public/shares/" + rawToken);
        assertEquals(200, pubRes.statusCode());
        assertArrayEquals(v1, pubRes.body());
    }

    @Test
    void restoreOldestRetainedVersionCreatesV6AndPrunesOriginalV1() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "OLDEST-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "old.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        for (int i = 2; i <= 5; i++) {
            byte[] data = ("OLDEST-V" + i + "\n").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> upN = upload(u, "/api/v1/files/" + fileId + "/versions", "old.txt", data, "NEW_VERSION", etag, sha256Hex(data));
            assertEquals(201, upN.statusCode());
            etag = upN.headers().firstValue("ETag").orElseThrow();
        }

        HttpResponse<String> restore = postEmpty(u, "/api/v1/files/" + fileId + "/versions/" + v1Id + "/restore", etag);
        assertEquals(201, restore.statusCode());
        assertEquals(6, objectMapper.readTree(restore.body()).get("versionNumber").asInt());
        assertArrayEquals(v1, getBytes(u.client(), "/api/v1/files/" + fileId + "/content").body());

        JsonNode hist = objectMapper.readTree(get(u.client(), "/api/v1/files/" + fileId + "/versions").body());
        assertEquals(5, hist.get("versions").size());
        assertEquals(6, hist.get("versions").get(0).get("versionNumber").asInt());
        assertEquals(2, hist.get("versions").get(4).get("versionNumber").asInt());
        assertEquals("PENDING_CLEANUP", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, v1Id));
        cleanupWorker.runCleanupBatch();
        assertEquals("PURGED", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, v1Id));
    }

    @Test
    void versionUploadExceedingQuotaIsRejectedAndPreservesExistingVersion() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "QUOTA-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "q.txt", v1, "CANCEL", null, sha256Hex(v1));
        assertEquals(201, up1.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(up1.body()).get("fileId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        // Tighten max_quota_bytes to just v1.length + 2 bytes so a 10-byte V2 must fail upfront with 422.
        jdbcTemplate.update("UPDATE storage_quotas SET max_quota_bytes = ? WHERE user_id = ?",
                v1.length + 2L, u.userId());

        byte[] v2 = "QUOTA-OVER-123\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up2 = upload(u, "/api/v1/files/" + fileId + "/versions", "q.txt", v2, "NEW_VERSION", etag, sha256Hex(v2));
        assertEquals(422, up2.statusCode());
        assertTrue(up2.body().contains("QUOTA_EXCEEDED"));
        assertEquals(0L, reservedBytes(u.userId()));
        assertArrayEquals(v1, getBytes(u.client(), "/api/v1/files/" + fileId + "/content").body());
    }

    @Test
    void multipleShareLinksPinnedToSameVersionAndRevokedTogetherOnPrune() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "MULTI-SHARE-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "ms.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        String tokA = createShareToken(u, fileId, v1Id);
        String tokB = createShareToken(u, fileId, v1Id);
        JsonNode sharesList = objectMapper.readTree(get(u.client(), "/api/v1/shares?page=1&size=10").body());
        UUID idA = UUID.fromString(sharesList.get("items").get(0).get("shareLinkId").asString());

        // Revoking one leaves the other active.
        assertEquals(204, delete(u, "/api/v1/shares/" + idA, null).statusCode());
        HttpClient anon = newCookieClient();
        int statusA = get(anon, "/api/v1/public/shares/" + tokA).statusCode();
        int statusB = get(anon, "/api/v1/public/shares/" + tokB).statusCode();
        assertTrue((statusA == 410 && statusB == 200) || (statusA == 200 && statusB == 410));

        // Upload V2..V6 -> prunes V1 -> BOTH links are revoked in DB and return 410.
        for (int i = 2; i <= 6; i++) {
            byte[] data = ("MS-V" + i + "\n").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> upN = upload(u, "/api/v1/files/" + fileId + "/versions", "ms.txt", data, "NEW_VERSION", etag, sha256Hex(data));
            assertEquals(201, upN.statusCode());
            etag = upN.headers().firstValue("ETag").orElseThrow();
        }

        assertEquals(410, get(anon, "/api/v1/public/shares/" + tokA).statusCode());
        assertEquals(410, get(anon, "/api/v1/public/shares/" + tokB).statusCode());
        Long unrevoked = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_links WHERE file_version_id = ? AND revoked_at IS NULL",
                Long.class, v1Id);
        assertEquals(0L, unrevoked);
    }

    @Test
    void recycleBinRestoreNeverReactivatesRevokedShareLinks() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "TRASH-SHARE\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "ts.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        String rawToken = createShareToken(u, fileId, v1Id);
        assertEquals(204, delete(u, "/api/v1/files/" + fileId, etag).statusCode());
        assertEquals(410, get(newCookieClient(), "/api/v1/public/shares/" + rawToken).statusCode());

        HttpResponse<String> restored = postEmpty(u, "/api/v1/trash/" + fileId + "/restore", null);
        assertEquals(200, restored.statusCode());
        assertEquals(410, get(newCookieClient(), "/api/v1/public/shares/" + rawToken).statusCode());
    }

    @Test
    void accountDisablementPreventsPublicSharing() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "DISABLE-SHARE\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "ds.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        String rawToken = createShareToken(u, UUID.fromString(j1.get("fileId").asString()),
                UUID.fromString(j1.get("versionId").asString()));

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("""
                UPDATE users
                SET account_status = 'DISABLED', disabled_at = ?, purge_after = ?, updated_at = ?
                WHERE user_id = ?
                """, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(30))), Timestamp.from(now), u.userId());

        HttpResponse<String> res = get(newCookieClient(), "/api/v1/public/shares/" + rawToken);
        assertEquals(410, res.statusCode());
        assertFalse(res.body().contains(rawToken));
    }

    @Test
    void cleanupSafetyGate5NeverDeletesRetainedHistoricalOrHeldRestoreVersion() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "GUARDED-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(u, "/api/v1/files", "guard.txt", v1, "CANCEL", null, sha256Hex(v1));
        JsonNode j1 = objectMapper.readTree(up1.body());
        UUID fileId = UUID.fromString(j1.get("fileId").asString());
        UUID v1Id = UUID.fromString(j1.get("versionId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();
        String v1Key = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE version_id = ?", String.class, v1Id);

        byte[] v2 = "GUARDED-V2\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(201, upload(u, "/api/v1/files/" + fileId + "/versions", "guard.txt", v2, "NEW_VERSION", etag, sha256Hex(v2)).statusCode());

        // Inject rogue OBJECT_CLEANUP job pointing at retained SUPERSEDED v1.
        UUID jobId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS));
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, '{}'::jsonb,
                        'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                """, jobId, v1Id, ts, ts, ts);

        cleanupWorker.runCleanupBatch();

        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_id = ?", String.class, jobId));
        String lastErr = jdbcTemplate.queryForObject(
                "SELECT last_error FROM background_jobs WHERE job_id = ?", String.class, jobId);
        assertNotNull(lastErr);
        assertTrue(lastErr.startsWith("SAFETY_ABORT_STATE_"));
        assertEquals("SUPERSEDED", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, v1Id));
        // Physical object MUST remain intact in SeaweedFS.
        assertEquals((long) v1.length,
                s3Client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(v1Key).build()).contentLength());

        // Also test a HELD restore reservation referencing a version marked PENDING_CLEANUP blocks deletion!
        UUID holdResId = UUID.randomUUID();
        UUID pendingCleanupVer = UUID.randomUUID();
        String pendingKey = "users/" + u.userId() + "/versions/" + pendingCleanupVer;
        jdbcTemplate.update("""
                INSERT INTO file_versions (
                    version_id, file_id, owner_user_id, version_number, object_key,
                    size_bytes, content_type, sha256_hex, version_state, fencing_token, created_at
                )
                VALUES (?, ?, ?, 99, ?, 10, 'text/plain', ?, 'PENDING_CLEANUP', 1, ?)
                """, pendingCleanupVer, fileId, u.userId(), pendingKey, "a".repeat(64), ts);
        jdbcTemplate.update("""
                INSERT INTO quota_reservations (
                    reservation_id, user_id, upload_id, source_version_id, destination_version_id,
                    reserved_bytes, reservation_state, resolved_at, created_at
                )
                VALUES (?, ?, NULL, ?, NULL, 10, 'HELD', NULL, ?)
                """, holdResId, u.userId(), pendingCleanupVer, ts);
        UUID holdJobId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, '{}'::jsonb,
                        'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                """, holdJobId, pendingCleanupVer, ts, ts, ts);

        cleanupWorker.runCleanupBatch();
        assertEquals("SAFETY_ABORT_HELD_RESTORE_REFERENCE", jdbcTemplate.queryForObject(
                "SELECT last_error FROM background_jobs WHERE job_id = ?", String.class, holdJobId));
        assertEquals("PENDING_CLEANUP", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, pendingCleanupVer));
    }

    private UserSession registerAndLogin() throws Exception {
        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);
        String email = "reg-" + UUID.randomUUID() + "@example.test";
        String pw = "Strong-Reg-Password-123!";
        HttpResponse<String> reg = postJson(client, csrf, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}");
        assertEquals(201, reg.statusCode());
        csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, csrf, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}").statusCode());
        csrf = fetchCsrf(client);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM users WHERE email = ?", UUID.class, email);
        return new UserSession(client, csrf, userId, email);
    }

    private String createShareToken(UserSession u, UUID fileId, UUID versionId) throws Exception {
        HttpResponse<String> res = postJson(u.client(), u.csrf(), "/api/v1/shares",
                "{\"fileId\":\"" + fileId + "\",\"versionId\":\"" + versionId + "\",\"expiresIn\":\"24h\"}");
        assertEquals(201, res.statusCode());
        String url = objectMapper.readTree(res.body()).get("shareUrl").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private long reservedBytes(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> upload(UserSession u, String path, String filename,
                                        byte[] data, String policy, String ifMatch, String shaHex) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", policy)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", u.csrf())
                .header("X-Content-Type", "text/plain")
                .header("X-Content-SHA256", shaHex)
                .POST(HttpRequest.BodyPublishers.ofByteArray(data));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return u.client().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postEmpty(UserSession u, String path, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", u.csrf())
                .POST(HttpRequest.BodyPublishers.noBody());
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return u.client().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> delete(UserSession u, String path, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", u.csrf())
                .DELETE();
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return u.client().send(b.build(), HttpResponse.BodyHandlers.ofString());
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
