package com.objectstorage.file;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.identity.InMemoryRateLimiter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 + SeaweedFS 4.58 integration tests for Prompt 70 (rename & recycle bin)
 * and Prompt 71 (durable OBJECT_CLEANUP worker, 6-point safety gate, RD-05 quota release, fencing).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false"
})
class LifecycleAndCleanupIntegrationTest {

    private static final String ACCESS_KEY = "cln-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "cln-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "cln-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASSWORD = "Cleanup-Lifecycle-2026!";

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

    private static S3Client rawS3Client;

    @DynamicPropertySource
    static void registerStorageProperties(DynamicPropertyRegistry registry) {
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
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectCleanupWorker cleanupWorker;

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldHandleRenameTrashRestoreExpiryAndDurableCleanupSafely() throws Exception {
        HttpClient owner = newCookieClient();
        String csrfOwner = registerAndLogin(owner, "owner-" + UUID.randomUUID() + "@example.com");

        HttpClient stranger = newCookieClient();
        String csrfStranger = registerAndLogin(stranger, "stranger-" + UUID.randomUUID() + "@example.com");

        byte[] data = "Lifecycle and durable cleanup payload bytes!\n".getBytes(StandardCharsets.UTF_8);

        // Upload original file A and file B
        HttpResponse<String> upA = upload(owner, csrfOwner, "alpha.txt", data);
        assertEquals(201, upA.statusCode());
        String fileA = objectMapper.readTree(upA.body()).get("fileId").asString();
        String etagA = upA.headers().firstValue("ETag").orElse("\"v1\"");
        String originalObjectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                String.class, UUID.fromString(fileA));

        HttpResponse<String> upB = upload(owner, csrfOwner, "beta.txt", data);
        assertEquals(201, upB.statusCode());
        String fileB = objectMapper.readTree(upB.body()).get("fileId").asString();

        // 1. Rename rules: unauthorized 404, extension change 400, duplicate 409, stale If-Match 412, success 200.
        assertEquals(404, patchJson(stranger, csrfStranger, "/api/v1/files/" + fileA,
                "{\"displayName\":\"stolen.txt\"}", null).statusCode());
        assertEquals(400, patchJson(owner, csrfOwner, "/api/v1/files/" + fileA,
                "{\"displayName\":\"alpha.pdf\"}", etagA).statusCode());
        assertEquals(409, patchJson(owner, csrfOwner, "/api/v1/files/" + fileA,
                "{\"displayName\":\"beta.txt\"}", etagA).statusCode());
        assertEquals(412, patchJson(owner, csrfOwner, "/api/v1/files/" + fileA,
                "{\"displayName\":\"renamed.txt\"}", "\"v0\"").statusCode());

        HttpResponse<String> renamed = patchJson(owner, csrfOwner, "/api/v1/files/" + fileA,
                "{\"displayName\":\"renamed.txt\"}", etagA);
        assertEquals(200, renamed.statusCode());
        assertEquals("renamed.txt", objectMapper.readTree(renamed.body()).get("displayName").asString());
        String etagRenamed = renamed.headers().firstValue("ETag").orElse("\"v2\"");
        // Storage key MUST remain immutable (never copied/renamed in S3).
        assertEquals(originalObjectKey, jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                String.class, UUID.fromString(fileA)));

        // 2. Soft delete renamed.txt -> visible in owner trash, invisible to stranger.
        assertEquals(204, delete(owner, csrfOwner, "/api/v1/files/" + fileA, etagRenamed).statusCode());
        JsonNode ownerTrash = objectMapper.readTree(get(owner, "/api/v1/trash").body());
        assertEquals(1L, ownerTrash.get("totalItems").asLong());
        assertFalse(ownerTrash.get("items").get(0).get("expired").asBoolean());
        assertTrue(ownerTrash.get("items").get(0).get("remainingSeconds").asLong() > 0L);

        JsonNode strangerTrash = objectMapper.readTree(get(stranger, "/api/v1/trash").body());
        assertEquals(0L, strangerTrash.get("totalItems").asLong());
        assertEquals(404, postEmpty(stranger, csrfStranger, "/api/v1/trash/" + fileA + "/restore", null).statusCode());
        assertEquals(404, delete(stranger, csrfStranger, "/api/v1/trash/" + fileA, null).statusCode());

        // 3. Upload a new active "renamed.txt", then restore trashed file -> auto-suffix "renamed (1).txt"!
        HttpResponse<String> clash = upload(owner, csrfOwner, "renamed.txt", data);
        assertEquals(201, clash.statusCode());

        HttpResponse<String> restored = postEmpty(owner, csrfOwner, "/api/v1/trash/" + fileA + "/restore", null);
        assertEquals(200, restored.statusCode());
        assertEquals("renamed (1).txt", objectMapper.readTree(restored.body()).get("displayName").asString());
        String etagRestored = restored.headers().firstValue("ETag").orElse("\"v4\"");

        // 4. Soft-delete again, expire its purge_after past 7 days -> restore rejected with 410 TRASH_EXPIRED!
        assertEquals(204, delete(owner, csrfOwner, "/api/v1/files/" + fileA, etagRestored).statusCode());
        jdbcTemplate.update("UPDATE files SET deleted_at = ?, purge_after = ? WHERE file_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofDays(8))),
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))),
                UUID.fromString(fileA));
        assertEquals(410, postEmpty(owner, csrfOwner, "/api/v1/trash/" + fileA + "/restore", null).statusCode());

        // 5. Scheduled expiry sweep transitions expired trash file -> PENDING_PURGE + durable job!
        int swept = cleanupWorker.sweepExpiredTrash();
        assertEquals(1, swept);
        assertEquals("PENDING_PURGE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, UUID.fromString(fileA)));
        // Quota stays HELD in pending_cleanup_bytes (NOT released yet!).
        Long pendingCleanupBefore = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = (SELECT owner_user_id FROM files WHERE file_id = ?)",
                Long.class, UUID.fromString(fileA));
        assertEquals(data.length, pendingCleanupBefore);

        // Repeat permanent delete is idempotent 202 with 0 extra jobs.
        HttpResponse<String> dupPerm = delete(owner, csrfOwner, "/api/v1/trash/" + fileA, null);
        assertEquals(202, dupPerm.statusCode());
        assertEquals(0, objectMapper.readTree(dupPerm.body()).get("cleanupJobsEnqueued").asInt());

        // 6. Run durable cleanup worker -> deletes object in SeaweedFS, marks PURGED, releases quota ONCE!
        ObjectCleanupWorker.CleanupRunSummary run1 = cleanupWorker.runCleanupBatch();
        assertEquals(1, run1.jobsSucceeded());
        assertEquals(1, run1.quotaReleases());

        assertEquals("PURGED", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, UUID.fromString(fileA)));
        assertEquals("PURGED", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE file_id = ?", String.class, UUID.fromString(fileA)));
        Long pendingCleanupAfter = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = (SELECT owner_user_id FROM files WHERE file_id = ?)",
                Long.class, UUID.fromString(fileA));
        assertEquals(0L, pendingCleanupAfter);

        // Object is genuinely gone from SeaweedFS.
        assertThrows(NoSuchKeyException.class, () ->
                rawS3Client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(originalObjectKey).build()));

        // Re-running cleanup batch releases 0 extra bytes.
        ObjectCleanupWorker.CleanupRunSummary run2 = cleanupWorker.runCleanupBatch();
        assertEquals(0, run2.jobsClaimed());
        assertEquals(0, run2.quotaReleases());

        // 7. Safety gate & fencing: rogue job targeting ACTIVE fileB MUST abort without deleting object!
        UUID activeVersionB = jdbcTemplate.queryForObject(
                "SELECT version_id FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                UUID.class, UUID.fromString(fileB));
        String keyB = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE version_id = ?", String.class, activeVersionB);
        UUID rogueJobId = UUID.randomUUID();
        Timestamp pastTs = Timestamp.from(Instant.now().minusSeconds(5));
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                ) VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, '{}'::jsonb,
                          'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                """, rogueJobId, activeVersionB, pastTs, pastTs, pastTs);

        cleanupWorker.runCleanupBatch();
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_id = ?", String.class, rogueJobId));
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT last_error FROM background_jobs WHERE job_id = ?", String.class, rogueJobId)
                .startsWith("SAFETY_ABORT_"));
        // Active object in SeaweedFS MUST still exist!
        assertEquals(data.length, rawS3Client.headObject(
                HeadObjectRequest.builder().bucket(BUCKET).key(keyB).build()).contentLength());

        // 8. Verify real activity tracking recorded rename, restore, soft delete, permanent delete!
        JsonNode activity = objectMapper.readTree(get(owner, "/api/v1/activity?size=50").body());
        String actJson = activity.toString();
        assertTrue(actJson.contains("FILE_RENAMED"));
        assertTrue(actJson.contains("FILE_RESTORED"));
        assertTrue(actJson.contains("FILE_SOFT_DELETED"));
        assertTrue(actJson.contains("FILE_PERMANENTLY_DELETED"));
    }

    @Test
    void shouldRecoverExpiredLeasesAndRejectStaleWorkerCompletion() throws Exception {
        HttpClient owner = newCookieClient();
        String csrf = registerAndLogin(owner, "lease-" + UUID.randomUUID() + "@example.com");
        byte[] data = "Lease recovery & stale fencing test payload!\n".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> up = upload(owner, csrf, "lease.txt", data);
        assertEquals(201, up.statusCode());
        String fileId = objectMapper.readTree(up.body()).get("fileId").asString();
        assertEquals(204, delete(owner, csrf, "/api/v1/files/" + fileId, null).statusCode());
        assertEquals(202, delete(owner, csrf, "/api/v1/trash/" + fileId, null).statusCode());

        // Worker 1 claims job (token=1, attempts=1)
        ObjectCleanupWorker.ClaimedCleanup worker1 = cleanupWorker.claimAndValidateNextJob();
        assertEquals(1L, worker1.jobFencingToken());

        // Simulate worker 1 lease expiration -> recovery bumps token to 2 & requeues PENDING
        Timestamp twoMinAgo = Timestamp.from(Instant.now().minusSeconds(120));
        Timestamp oneMinAgo = Timestamp.from(Instant.now().minusSeconds(60));
        jdbcTemplate.update(
                "UPDATE background_jobs SET created_at = ?, updated_at = ?, next_run_at = ?, lease_expires_at = ? WHERE job_id = ?",
                twoMinAgo, oneMinAgo, twoMinAgo, oneMinAgo, worker1.jobId());
        int[] recovered = cleanupWorker.recoverExpiredLeases();
        assertEquals(1, recovered[0]);

        // Stale Worker 1 attempts completion -> MUST be rejected (0 quota released!)
        ObjectCleanupWorker.CompletionResult staleResult = cleanupWorker.completeSucceeded(worker1);
        assertFalse(staleResult.completed());
        assertFalse(staleResult.quotaReleased());

        // Worker 2 claims job (attempts=2) and hits transient failure -> retries with backoff, NO quota release!
        ObjectCleanupWorker.ClaimedCleanup worker2 = cleanupWorker.claimAndValidateNextJob();
        assertEquals(2, worker2.attempts());
        boolean terminal = cleanupWorker.recordRetryOrFailure(worker2, "STORAGE_TRANSIENT_FAILURE");
        assertFalse(terminal);
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_id = ?", String.class, worker2.jobId()));
        Long stillHeld = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?",
                Long.class, worker2.ownerUserId());
        assertEquals(data.length, stillHeld);

        // Exhaust final attempt (3/3) via expired lease recovery -> FAILED terminally!
        jdbcTemplate.update("UPDATE background_jobs SET next_run_at = ? WHERE job_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), worker2.jobId());
        ObjectCleanupWorker.ClaimedCleanup worker3 = cleanupWorker.claimAndValidateNextJob();
        assertEquals(3, worker3.attempts());
        jdbcTemplate.update(
                "UPDATE background_jobs SET created_at = ?, updated_at = ?, next_run_at = ?, lease_expires_at = ? WHERE job_id = ?",
                twoMinAgo, oneMinAgo, twoMinAgo, oneMinAgo, worker3.jobId());
        int[] exhausted = cleanupWorker.recoverExpiredLeases();
        assertEquals(1, exhausted[1]);
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_id = ?", String.class, worker3.jobId()));
        // Pending cleanup bytes STILL held safely!
        assertEquals(data.length, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?",
                Long.class, worker3.ownerUserId()));
    }

    private String registerAndLogin(HttpClient client, String email) throws Exception {
        String csrf1 = fetchCsrf(client);
        String body = objectMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD));
        assertEquals(201, postJson(client, "/api/v1/auth/register", csrf1, body).statusCode());
        assertEquals(200, postJson(client, "/api/v1/auth/login", csrf1, body).statusCode());
        return fetchCsrf(client);
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> upload(HttpClient client, String csrf, String filename, byte[] data) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/api/v1/files"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", csrf)
                .header("X-Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofByteArray(data))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String csrf, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(HttpClient client, String csrf, String path, String json, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json));
        if (ifMatch != null) {
            b.header("If-Match", ifMatch);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postEmpty(HttpClient client, String csrf, String path, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (ifMatch != null) {
            b.header("If-Match", ifMatch);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String csrf, String path, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", csrf)
                .DELETE();
        if (ifMatch != null) {
            b.header("If-Match", ifMatch);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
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
}
