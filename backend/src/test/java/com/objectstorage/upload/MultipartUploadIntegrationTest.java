package com.objectstorage.upload;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.file.ObjectCleanupWorker;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Independent, focused integration tests for Prompt 74 application-proxied multipart & resumable
 * uploads against real PostgreSQL 17 (Flyway V1-V10) and SeaweedFS 4.58 Testcontainers.
 *
 * Uses 5 MiB part size (S3 minimum non-final part size) so each focused scenario runs quickly
 * while exercising real multi-part assembly, ListParts reconciliation, SHA-256 verification,
 * quota reservation/conversion/release, concurrency, expiry, and cleanup.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false",
        "app.multipart.worker-enabled=false"
})
class MultipartUploadIntegrationTest {

    private static final int FIVE_MIB = 5 * 1024 * 1024;
    private static final String ACCESS_KEY = "mp-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "mp-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "mp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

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
    private MultipartVerificationWorker verificationWorker;

    @Autowired
    private MultipartExpiryWorker expiryWorker;

    @Autowired
    private ObjectCleanupWorker cleanupWorker;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @BeforeEach
    void resetRateLimiter() {
        rateLimiter.clearAll();
    }

    private record UserSession(HttpClient client, String csrf, UUID userId) {
    }

    @Test
    void initiatesMultipartAndHidesInternalStorageIdentifiers() throws Exception {
        UserSession u = registerAndLogin();
        byte[] sample = makePayload(FIVE_MIB + 512, (byte) 'A');
        String idemKey = UUID.randomUUID().toString();

        HttpResponse<String> res = initiate(u, "report.txt", sample.length, sha256Hex(sample),
                "text/plain", "KEEP_BOTH", null, null, FIVE_MIB, idemKey);
        assertEquals(201, res.statusCode());
        assertFalse(res.body().contains("objectKey"));
        assertFalse(res.body().contains("providerUploadId"));
        assertFalse(res.body().contains("objects/"));

        JsonNode j = objectMapper.readTree(res.body());
        assertEquals("UPLOADING", j.get("sessionState").asString());
        assertEquals(2, j.get("totalParts").asInt());
        assertEquals(sample.length, reservedBytes(u.userId()));

        // Idempotent replay returns 200 without reserving twice!
        HttpResponse<String> replay = initiate(u, "report.txt", sample.length, sha256Hex(sample),
                "text/plain", "KEEP_BOTH", null, null, FIVE_MIB, idemKey);
        assertEquals(200, replay.statusCode());
        assertEquals(j.get("uploadId").asString(), objectMapper.readTree(replay.body()).get("uploadId").asString());
        assertEquals(sample.length, reservedBytes(u.userId()));

        // Conflicting payload under same key returns 409!
        HttpResponse<String> conflict = initiate(u, "other.txt", sample.length, sha256Hex(sample),
                "text/plain", "KEEP_BOTH", null, null, FIVE_MIB, idemKey);
        assertEquals(409, conflict.statusCode());
    }

    @Test
    void uploadsMultiPartWithSmallFinalPartOutOfOrderAndVerifiesEndToEnd() throws Exception {
        UserSession u = registerAndLogin();
        int totalLen = FIVE_MIB + 123_456;
        byte[] payload = makePayload(totalLen, (byte) 'M');
        String sha = sha256Hex(payload);

        UUID uploadId = initId(u, "movie.txt", totalLen, sha, FIVE_MIB);
        byte[] p1 = Arrays.copyOfRange(payload, 0, FIVE_MIB);
        byte[] p2 = Arrays.copyOfRange(payload, FIVE_MIB, totalLen);

        // Out-of-order: part 2 FIRST, then part 1!
        assertEquals(200, putPart(u, uploadId, 2, p2, sha256Hex(p2)).statusCode());
        assertEquals(200, putPart(u, uploadId, 1, p1, sha256Hex(p1)).statusCode());

        HttpResponse<String> comp = postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, comp.statusCode());
        assertTrue(comp.headers().firstValue("Location").orElse("").endsWith("/api/v1/uploads/multipart/" + uploadId));

        // Hidden from download BEFORE verification finishes!
        UUID fileId = UUID.fromString(objectMapper.readTree(comp.body()).get("targetFileId").asString());
        assertEquals(404, get(u.client(), "/api/v1/files/" + fileId + "/content").statusCode());

        // Run background full-file SHA-256 verification worker.
        var summary = verificationWorker.runVerificationBatch();
        assertEquals(1, summary.completed());

        JsonNode done = objectMapper.readTree(get(u.client(), "/api/v1/uploads/multipart/" + uploadId).body());
        assertEquals("COMPLETED", done.get("sessionState").asString());
        assertEquals(0L, reservedBytes(u.userId()));
        assertEquals((long) totalLen, committedBytes(u.userId()));

        // Downloaded assembled bytes match original byte-for-byte.
        HttpResponse<byte[]> dl = getBytes(u.client(), "/api/v1/files/" + fileId + "/content");
        assertEquals(200, dl.statusCode());
        assertArrayEquals(payload, dl.body());

        // Analytics count strictly ONE logical UPLOAD_SUCCEEDED and ONE MULTIPART_UPLOAD_COMPLETED.
        assertEquals(1L, countEvents(u.userId(), "UPLOAD_SUCCEEDED"));
        assertEquals(1L, countEvents(u.userId(), "MULTIPART_UPLOAD_COMPLETED"));
    }

    @Test
    void supportsExactChunkSizeBoundary() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'E');
        UUID uploadId = initId(u, "exact.txt", payload.length, sha256Hex(payload), FIVE_MIB);

        assertEquals(200, putPart(u, uploadId, 1, payload, sha256Hex(payload)).statusCode());
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode());
        assertEquals(1, verificationWorker.runVerificationBatch().completed());
        assertEquals((long) FIVE_MIB, committedBytes(u.userId()));
    }

    @Test
    void rejectsOversizedFileInvalidPartNumberAndMissingParts() throws Exception {
        UserSession u = registerAndLogin();
        String dummySha = "a".repeat(64);
        long over1GiB = (1024L * 1024 * 1024) + 1L;
        assertEquals(413, initiate(u, "huge.txt", over1GiB, dummySha, "text/plain",
                "KEEP_BOTH", null, null, FIVE_MIB, UUID.randomUUID().toString()).statusCode());

        int totalLen = FIVE_MIB + 1000;
        UUID uploadId = initId(u, "parts.txt", totalLen, dummySha, FIVE_MIB);
        byte[] small = "abc".getBytes(StandardCharsets.UTF_8);
        assertEquals(400, putPart(u, uploadId, 0, small, sha256Hex(small)).statusCode());
        assertEquals(400, putPart(u, uploadId, 3, small, sha256Hex(small)).statusCode());

        // Attempting complete with missing parts returns 422 INCOMPLETE_MANIFEST and keeps session UPLOADING.
        HttpResponse<String> comp = postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(422, comp.statusCode());
        assertTrue(comp.body().contains("INCOMPLETE_MANIFEST"));
        assertEquals("UPLOADING", sessionState(uploadId));
    }

    @Test
    void allowsIdenticalDuplicatePartAndRejectsConflictingDuplicatePart() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB + 500, (byte) 'D');
        byte[] p1 = Arrays.copyOfRange(payload, 0, FIVE_MIB);
        UUID uploadId = initId(u, "dup.txt", payload.length, sha256Hex(payload), FIVE_MIB);

        assertEquals(200, putPart(u, uploadId, 1, p1, sha256Hex(p1)).statusCode());
        // Identical duplicate -> 200 idempotent!
        assertEquals(200, putPart(u, uploadId, 1, p1, sha256Hex(p1)).statusCode());

        // Conflicting content for part 1 -> 409 PART_CONFLICT!
        byte[] different = makePayload(FIVE_MIB, (byte) 'X');
        HttpResponse<String> conflict = putPart(u, uploadId, 1, different, sha256Hex(different));
        assertEquals(409, conflict.statusCode());
        assertTrue(conflict.body().contains("PART_CONFLICT"));
    }

    @Test
    void resumesAndBackfillsPartMissingFromDbAndRecoversAfterRestart() throws Exception {
        UserSession u = registerAndLogin();
        int totalLen = FIVE_MIB + 4096;
        byte[] payload = makePayload(totalLen, (byte) 'R');
        byte[] p1 = Arrays.copyOfRange(payload, 0, FIVE_MIB);
        byte[] p2 = Arrays.copyOfRange(payload, FIVE_MIB, totalLen);
        UUID uploadId = initId(u, "resume.txt", totalLen, sha256Hex(payload), FIVE_MIB);

        assertEquals(200, putPart(u, uploadId, 1, p1, sha256Hex(p1)).statusCode());
        // Simulate lost DB acknowledgement after SeaweedFS accepted part 1!
        jdbcTemplate.update("DELETE FROM upload_parts WHERE upload_id = ? AND part_number = 1", uploadId);

        // Discovery endpoint surfaces resumable session.
        JsonNode list = objectMapper.readTree(get(u.client(), "/api/v1/uploads/multipart").body());
        assertEquals(1, list.size());
        assertEquals(uploadId.toString(), list.get(0).get("uploadId").asString());

        // Resume reconciles against provider ListParts and backfills part 1!
        HttpResponse<String> resumed = postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/resume");
        assertEquals(200, resumed.statusCode());
        JsonNode rj = objectMapper.readTree(resumed.body());
        assertEquals(List.of(1), List.of(rj.get("completedPartNumbers").get(0).asInt()));
        assertEquals(List.of(2), List.of(rj.get("missingPartNumbers").get(0).asInt()));

        // Upload only missing part 2 and complete!
        assertEquals(200, putPart(u, uploadId, 2, p2, sha256Hex(p2)).statusCode());
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode());
        assertEquals(1, verificationWorker.runVerificationBatch().completed());
        assertEquals("COMPLETED", sessionState(uploadId));
        assertEquals(1L, countEvents(u.userId(), "MULTIPART_UPLOAD_RESUMED"));
    }

    @Test
    void concurrentCompletionCallsAllowSingleWinner() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'C');
        UUID uploadId = initId(u, "race.txt", payload.length, sha256Hex(payload), FIVE_MIB);
        assertEquals(200, putPart(u, uploadId, 1, payload, sha256Hex(payload)).statusCode());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode();
            });
            Future<Integer> f2 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode();
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            List<Integer> codes = List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
            assertTrue(codes.contains(202), "At least one completion must return 202: " + codes);
            assertTrue(codes.stream().allMatch(c -> c == 202 || c == 409), "Loser must be 409 or idempotent 202: " + codes);
        } finally {
            exec.shutdownNow();
        }
        assertEquals(1, verificationWorker.runVerificationBatch().completed());
        assertEquals(1L, countEvents(u.userId(), "UPLOAD_SUCCEEDED"));
    }

    @Test
    void checksumMismatchFailsVerificationSchedulesCleanupAndReleasesQuotaOnce() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'Z');
        // Deliberately supply wrong full-file expected SHA-256!
        UUID uploadId = initId(u, "badsum.txt", payload.length, "0".repeat(64), FIVE_MIB);
        assertEquals(200, putPart(u, uploadId, 1, payload, sha256Hex(payload)).statusCode());
        HttpResponse<String> comp = postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, comp.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(comp.body()).get("targetFileId").asString());

        var vSum = verificationWorker.runVerificationBatch();
        assertEquals(1, vSum.failed());
        assertEquals("FAILED", sessionState(uploadId));
        assertEquals(404, get(u.client(), "/api/v1/files/" + fileId + "/content").statusCode());
        // Quota stays charged in pending_cleanup until ObjectCleanupWorker confirms removal!
        assertEquals((long) FIVE_MIB, committedBytes(u.userId()));

        cleanupWorker.runCleanupBatch();
        assertEquals(0L, committedBytes(u.userId()));
        assertEquals(0L, reservedBytes(u.userId()));
        assertEquals(1L, countEvents(u.userId(), "MULTIPART_UPLOAD_FAILED"));
    }

    @Test
    void cancelAndExpiryCleanupReleaseQuotaWithoutTouchingOtherUsers() throws Exception {
        UserSession owner = registerAndLogin();
        UserSession stranger = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB + 100, (byte) 'K');
        UUID cancelId = initId(owner, "cancel.txt", payload.length, sha256Hex(payload), FIVE_MIB);

        // Unauthorized foreign user gets 404 (anti-IDOR).
        assertEquals(404, get(stranger.client(), "/api/v1/uploads/multipart/" + cancelId).statusCode());
        assertEquals(404, delete(stranger, "/api/v1/uploads/multipart/" + cancelId).statusCode());

        assertEquals(204, delete(owner, "/api/v1/uploads/multipart/" + cancelId).statusCode());
        assertEquals(204, delete(owner, "/api/v1/uploads/multipart/" + cancelId).statusCode()); // Idempotent!
        assertEquals("CANCELLED", sessionState(cancelId));
        assertEquals(0L, reservedBytes(owner.userId()));

        // Expiry sweep transitions expired session and releases quota safely.
        UUID expireId = initId(owner, "expire.txt", payload.length, sha256Hex(payload), FIVE_MIB);
        assertEquals((long) payload.length, reservedBytes(owner.userId()));
        Instant past = Instant.now().minus(Duration.ofHours(25)).truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("""
                UPDATE upload_sessions
                SET created_at = ?, last_activity_at = ?, expires_at = ?, updated_at = ?
                WHERE upload_id = ?
                """, Timestamp.from(past.minus(Duration.ofHours(24))), Timestamp.from(past),
                Timestamp.from(past.plus(Duration.ofMinutes(1))), Timestamp.from(past), expireId);

        expiryWorker.runExpirySweep();
        assertEquals("EXPIRED", sessionState(expireId));
        assertEquals(0L, reservedBytes(owner.userId()));
        assertEquals(1L, countEvents(owner.userId(), "MULTIPART_UPLOAD_EXPIRED"));
    }

    @Test
    void enforcesThreeActiveUploadsCapAcrossSimpleAndMultipart() throws Exception {
        UserSession u = registerAndLogin();
        String sha = "b".repeat(64);
        UUID id1 = initId(u, "one.txt", FIVE_MIB, sha, FIVE_MIB);
        initId(u, "two.txt", FIVE_MIB, sha, FIVE_MIB);
        initId(u, "three.txt", FIVE_MIB, sha, FIVE_MIB);

        // 4th active upload MUST fail with 429 CONCURRENT_UPLOAD_LIMIT!
        HttpResponse<String> fourth = initiate(u, "four.txt", FIVE_MIB, sha, "text/plain",
                "KEEP_BOTH", null, null, FIVE_MIB, UUID.randomUUID().toString());
        assertEquals(429, fourth.statusCode());
        assertTrue(fourth.body().contains("CONCURRENT_UPLOAD_LIMIT"));

        // Cancelling one frees a slot immediately.
        assertEquals(204, delete(u, "/api/v1/uploads/multipart/" + id1).statusCode());
        assertEquals(201, initiate(u, "four.txt", FIVE_MIB, sha, "text/plain",
                "KEEP_BOTH", null, null, FIVE_MIB, UUID.randomUUID().toString()).statusCode());
    }

    @Test
    void failedMultipartVerificationPreservesPreviousActiveVersion() throws Exception {
        UserSession u = registerAndLogin();
        byte[] v1 = "EXISTING-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = simpleUpload(u, "ver.txt", v1);
        assertEquals(201, up1.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(up1.body()).get("fileId").asString());
        String etag = up1.headers().firstValue("ETag").orElseThrow();

        byte[] v2 = makePayload(FIVE_MIB, (byte) 'V');
        HttpResponse<String> initV2 = initiate(u, "ver.txt", v2.length, "1".repeat(64),
                "text/plain", "NEW_VERSION", fileId, etag, FIVE_MIB, UUID.randomUUID().toString());
        assertEquals(201, initV2.statusCode());
        UUID uploadId = UUID.fromString(objectMapper.readTree(initV2.body()).get("uploadId").asString());
        assertEquals(200, putPart(u, uploadId, 1, v2, sha256Hex(v2)).statusCode());
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode());

        assertEquals(1, verificationWorker.runVerificationBatch().failed());
        cleanupWorker.runCleanupBatch();

        // Original V1 remains completely intact!
        assertArrayEquals(v1, getBytes(u.client(), "/api/v1/files/" + fileId + "/content").body());
        assertEquals((long) v1.length, committedBytes(u.userId()));
    }

    @Test
    void reconcilesStaleCompletingSessionUsingGetWhenObjectExists() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'S');
        UUID uploadId = initId(u, "stale.txt", payload.length, sha256Hex(payload), FIVE_MIB);
        assertEquals(200, putPart(u, uploadId, 1, payload, sha256Hex(payload)).statusCode());
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode());

        // Simulate a crashed worker that left the session in COMPLETING with an expired lease after S3 assembly!
        Instant past = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("""
                UPDATE upload_sessions
                SET session_state = 'COMPLETING', created_at = ?, updated_at = ?,
                    last_activity_at = ?, lease_expires_at = ?
                WHERE upload_id = ?
                """, Timestamp.from(past.minus(Duration.ofMinutes(5))), Timestamp.from(past),
                Timestamp.from(past), Timestamp.from(past.plus(Duration.ofSeconds(1))), uploadId);
        jdbcTemplate.update("DELETE FROM background_jobs WHERE target_id = ?", uploadId);

        expiryWorker.runExpirySweep();
        assertEquals("PENDING_VERIFICATION", sessionState(uploadId));
        assertEquals(1, verificationWorker.runVerificationBatch().completed());
        assertEquals("COMPLETED", sessionState(uploadId));
    }

    @Test
    void recoversExpiredUploadExpiryJobLeaseAndReleasesQuota() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'L');
        UUID uploadId = initId(u, "lease-recover.txt", payload.length, sha256Hex(payload), FIVE_MIB);

        Instant past = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.MICROS);
        Timestamp pastTs = Timestamp.from(past);
        jdbcTemplate.update("""
                UPDATE upload_sessions
                SET session_state = 'CANCELLED', fencing_token = fencing_token + 1,
                    created_at = ?, updated_at = ?, last_activity_at = ?, last_error_code = 'CANCELLED_BY_USER'
                WHERE upload_id = ?
                """, Timestamp.from(past.minus(Duration.ofMinutes(5))), pastTs, pastTs, uploadId);

        UUID jobId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                )
                VALUES (?, 'UPLOAD_EXPIRY', 'UPLOAD_SESSION', ?, '{}'::jsonb,
                        'CLAIMED', 1, ?, 1, 3, ?, 'WORKER_CRASHED', ?, ?)
                """, jobId, uploadId, Timestamp.from(past.plus(Duration.ofSeconds(10))),
                pastTs, Timestamp.from(past.minus(Duration.ofMinutes(2))), pastTs);

        expiryWorker.runExpirySweep();

        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                "SELECT job_state FROM background_jobs WHERE job_id = ?", String.class, jobId));
        assertEquals(0L, reservedBytes(u.userId()));
    }

    @Test
    void cancelDuringPendingVerificationBlocksPromotionAndCleansUp() throws Exception {
        UserSession u = registerAndLogin();
        byte[] payload = makePayload(FIVE_MIB, (byte) 'V');
        UUID uploadId = initId(u, "cancel-verify.txt", payload.length, sha256Hex(payload), FIVE_MIB);
        assertEquals(200, putPart(u, uploadId, 1, payload, sha256Hex(payload)).statusCode());
        HttpResponse<String> comp = postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, comp.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(comp.body()).get("targetFileId").asString());

        // Cancel BEFORE verification worker finishes.
        assertEquals(204, delete(u, "/api/v1/uploads/multipart/" + uploadId).statusCode());
        assertEquals("CANCELLED", sessionState(uploadId));

        // Verification worker MUST NOT promote the cancelled file!
        verificationWorker.runVerificationBatch();
        assertEquals("CANCELLED", sessionState(uploadId));
        assertEquals(404, get(u.client(), "/api/v1/files/" + fileId + "/content").statusCode());
        assertEquals(0L, reservedBytes(u.userId()));
        assertEquals(0L, committedBytes(u.userId()));
        assertEquals(0L, countEvents(u.userId(), "UPLOAD_SUCCEEDED"));
    }

    // --- Helpers ---

    private UUID initId(UserSession u, String name, long size, String sha, int partSize) throws Exception {
        HttpResponse<String> res = initiate(u, name, size, sha, "text/plain",
                "KEEP_BOTH", null, null, partSize, UUID.randomUUID().toString());
        assertEquals(201, res.statusCode(), "Expected 201 on initiate: " + res.body());
        return UUID.fromString(objectMapper.readTree(res.body()).get("uploadId").asString());
    }

    private HttpResponse<String> initiate(UserSession u, String filename, long size, String sha, String ct,
                                          String policy, UUID targetFileId, String ifMatch,
                                          Integer partSize, String idemKey) throws Exception {
        StringBuilder json = new StringBuilder("{")
                .append("\"filename\":\"").append(filename).append("\",")
                .append("\"expectedSizeBytes\":").append(size).append(",")
                .append("\"expectedSha256\":\"").append(sha).append("\",")
                .append("\"contentType\":\"").append(ct).append("\",")
                .append("\"duplicatePolicy\":\"").append(policy).append("\",")
                .append("\"partSizeBytes\":").append(partSize);
        if (targetFileId != null) {
            json.append(",\"targetFileId\":\"").append(targetFileId).append("\"");
        }
        json.append("}");
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/v1/uploads/multipart"))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", u.csrf())
                .header("Idempotency-Key", idemKey)
                .POST(HttpRequest.BodyPublishers.ofString(json.toString()));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return u.client().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putPart(UserSession u, UUID uploadId, int partNo, byte[] body, String sha) throws Exception {
        return u.client().send(HttpRequest.newBuilder(uri("/api/v1/uploads/multipart/" + uploadId + "/parts/" + partNo))
                .header("Content-Type", "application/octet-stream")
                .header("X-Expected-Part-Size", String.valueOf(body.length))
                .header("X-Part-SHA256", sha)
                .header("X-Content-Type", "text/plain")
                .header("X-XSRF-TOKEN", u.csrf())
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> simpleUpload(UserSession u, String name, byte[] data) throws Exception {
        return u.client().send(HttpRequest.newBuilder(uri("/api/v1/files"))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", name)
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", "CANCEL")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-Content-Type", "text/plain")
                .header("X-Content-SHA256", sha256Hex(data))
                .header("X-XSRF-TOKEN", u.csrf())
                .POST(HttpRequest.BodyPublishers.ofByteArray(data))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private UserSession registerAndLogin() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        String csrf = fetchCsrf(client);
        String email = "mp-" + UUID.randomUUID() + "@example.test";
        String pw = "Strong-MP-Password-123!";
        assertEquals(201, postJson(client, csrf, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}").statusCode());
        csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, csrf, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}").statusCode());
        csrf = fetchCsrf(client);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM users WHERE email = ?", UUID.class, email);
        return new UserSession(client, csrf, userId);
    }

    private String fetchCsrf(HttpClient c) throws Exception {
        return objectMapper.readTree(get(c, "/api/v1/auth/csrf").body()).get("token").asString();
    }

    private HttpResponse<String> postJson(HttpClient c, String csrf, String path, String json) throws Exception {
        return c.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postEmpty(UserSession u, String path) throws Exception {
        return u.client().send(HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", u.csrf())
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient c, String path) throws Exception {
        return c.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient c, String path) throws Exception {
        return c.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> delete(UserSession u, String path) throws Exception {
        return u.client().send(HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", u.csrf()).DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }

    private long reservedBytes(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
    }

    private long committedBytes(UUID userId) {
        return jdbcTemplate.queryForObject(
                "SELECT active_bytes + historical_bytes + recycle_bin_bytes + pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?",
                Long.class, userId);
    }

    private String sessionState(UUID uploadId) {
        return jdbcTemplate.queryForObject("SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, uploadId);
    }

    private long countEvents(UUID userId, String type) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity_events WHERE owner_user_id = ? AND event_type = ?",
                Long.class, userId, type);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] makePayload(int size, byte seed) {
        byte[] b = new byte[size];
        Arrays.fill(b, seed);
        // Simple deterministic printable-ASCII variation across 4 KiB blocks (avoids NUL bytes in .txt fixtures).
        for (int i = 0; i < size; i += 4096) {
            b[i] = (byte) ('!' + ((Math.abs((int) seed) + (i >> 12)) % 93));
        }
        return b;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
