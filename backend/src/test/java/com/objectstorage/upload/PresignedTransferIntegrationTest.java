package com.objectstorage.upload;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.identity.RateLimiter;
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
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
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
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused integration tests for Prompt 76:
 * - Pre-signed private GET downloads (auth, owner, disabled, deleted, redaction, analytics)
 * - Direct browser-to-SeaweedFS multipart UploadPart (presign, checksum headers, confirm, ListParts reconciliation)
 * - CORS allowed vs denied origins
 * - Expiry, tampered signature, cancellation, concurrent completion, integrity mismatch, proxied fallback,
 *   and revocable sharing link invariance.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false",
        "app.multipart.worker-enabled=false",
        "storage.s3.direct-downloads-enabled=true",
        "storage.s3.direct-uploads-enabled=true",
        "storage.s3.auto-configure-cors=true",
        "storage.s3.cors-allowed-origins=http://localhost:5173"
})
class PresignedTransferIntegrationTest {

    private static final int FIVE_MIB = 5 * 1024 * 1024;
    private static final String ACCESS_KEY = "ps-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "ps-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "ps-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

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
    private static S3Presigner s3Presigner;
    private static String endpoint;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        s3Client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        s3Client.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());

        s3Presigner = S3Presigner.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();

        registry.add("storage.s3.enabled", () -> "true");
        registry.add("storage.s3.endpoint", () -> endpoint);
        registry.add("storage.s3.public-endpoint", () -> endpoint);
        registry.add("storage.s3.region", () -> "us-east-1");
        registry.add("storage.s3.bucket", () -> BUCKET);
        registry.add("storage.s3.access-key", () -> ACCESS_KEY);
        registry.add("storage.s3.secret-key", () -> SECRET_KEY);
        registry.add("storage.s3.path-style-access", () -> "true");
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
    private ObjectCleanupWorker cleanupWorker;

    @Autowired
    private RateLimiter rateLimiter;

    @BeforeEach
    void clearRateLimits() {
        rateLimiter.clearAll();
    }

    private record UserSession(HttpClient client, String csrf, UUID userId) {
    }

    @Test
    void issuesAuthorizedPresignedGetWithoutCountingCompletedDownloadOrLeakingCreds() throws Exception {
        UserSession owner = registerAndLogin();
        UserSession stranger = registerAndLogin();
        byte[] content = "PRESIGN-GET-CONTENT\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up = simpleUpload(owner, "doc.txt", content);
        assertEquals(201, up.statusCode());
        UUID fileId = UUID.fromString(objectMapper.readTree(up.body()).get("fileId").asString());

        // Foreign user denied without disclosure (404).
        assertEquals(404, postEmpty(stranger, "/api/v1/files/" + fileId + "/download-url").statusCode());

        // Owner receives short-lived no-store signed GET URL.
        HttpResponse<String> issueRes = postEmpty(owner, "/api/v1/files/" + fileId + "/download-url");
        assertEquals(200, issueRes.statusCode());
        assertTrue(issueRes.headers().firstValue("cache-control").orElse("").contains("no-store"));
        assertFalse(issueRes.body().contains(SECRET_KEY));

        JsonNode j = objectMapper.readTree(issueRes.body());
        String downloadUrl = j.get("downloadUrl").asString();
        assertEquals("GET", j.get("method").asString());

        // Raw HTTP GET without app cookies or AWS creds succeeds with exact bytes.
        HttpClient raw = HttpClient.newHttpClient();
        HttpResponse<byte[]> dl = raw.send(
                HttpRequest.newBuilder(URI.create(downloadUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, dl.statusCode());
        assertArrayEquals(content, dl.body());

        // Tampered signature rejected (403).
        String tampered = downloadUrl.replaceAll("X-Amz-Signature=[^&]+", "X-Amz-Signature=" + "0".repeat(64));
        assertEquals(403, raw.send(
                HttpRequest.newBuilder(URI.create(tampered)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());

        // Analytics records DOWNLOAD_URL_ISSUED separately â€” NOT DOWNLOAD_STREAM_COMPLETED!
        assertEquals(1L, countEvents(owner.userId(), "DOWNLOAD_URL_ISSUED"));
        assertEquals(0L, countEvents(owner.userId(), "DOWNLOAD_STREAM_COMPLETED"));
        // Verify activity_events contains zero signed URL text.
        Long leakedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity_events WHERE display_name LIKE '%X-Amz-%'", Long.class);
        assertEquals(0L, leakedCount);

        // Soft-deleted file denied (404).
        assertEquals(204, delete(owner, "/api/v1/files/" + fileId).statusCode());
        assertEquals(404, postEmpty(owner, "/api/v1/files/" + fileId + "/download-url").statusCode());
    }

    @Test
    void rejectsDisabledAccountAndExpiredSignedUrl() throws Exception {
        UserSession u = registerAndLogin();
        byte[] data = "EXPIRE-TEST\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up = simpleUpload(u, "exp.txt", data);
        UUID fileId = UUID.fromString(objectMapper.readTree(up.body()).get("fileId").asString());
        String key = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                String.class, fileId);

        // Short-lived 2s signed URL rejected after expiry.
        var signed = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(2))
                .getObjectRequest(GetObjectRequest.builder().bucket(BUCKET).key(key).build())
                .build());
        Instant deadline = signed.expiration().plusMillis(1500);
        while (Instant.now().isBefore(deadline)) {
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
        assertEquals(403, HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(signed.url().toURI()).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());

        // Disabled account cannot issue download URLs.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("""
                UPDATE users SET account_status = 'DISABLED', disabled_at = ?, purge_after = ?, updated_at = ?
                WHERE user_id = ?
                """, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(30))), Timestamp.from(now), u.userId());
        assertEquals(401, postEmpty(u, "/api/v1/files/" + fileId + "/download-url").statusCode());
    }

    @Test
    void executesFullDirectMultipartUploadVerifyAndPresignedDownloadEndToEnd() throws Exception {
        UserSession u = registerAndLogin();
        int totalSize = FIVE_MIB + 65_536;
        byte[] payload = makePayload(totalSize, (byte) 'D');
        byte[] p1 = Arrays.copyOfRange(payload, 0, FIVE_MIB);
        byte[] p2 = Arrays.copyOfRange(payload, FIVE_MIB, totalSize);

        UUID uploadId = initMultipart(u, "direct.txt", totalSize, sha256Hex(payload), FIVE_MIB);

        // Verify config reports direct mode active.
        JsonNode cfg = objectMapper.readTree(get(u.client(), "/api/v1/uploads/multipart/config").body());
        assertTrue(cfg.get("directUploadsEnabled").asBoolean());
        assertTrue(cfg.get("directDownloadsEnabled").asBoolean());

        // Invalid part number & mismatched part size rejected.
        assertEquals(400, presignPart(u, uploadId, 0, p1.length, sha256Hex(p1)).statusCode());
        assertEquals(422, presignPart(u, uploadId, 1, p1.length + 10, sha256Hex(p1)).statusCode());

        // Confirm before upload rejected authoritatively (422 INCOMPLETE_MANIFEST).
        assertEquals(422, confirmPart(u, uploadId, 1, null, sha256Hex(p1)).statusCode());

        HttpClient storageHttp = HttpClient.newHttpClient();
        for (int pn : new int[]{2, 1}) { // Out-of-order direct uploads!
            byte[] chunk = pn == 1 ? p1 : p2;
            String chunkSha = sha256Hex(chunk);
            HttpResponse<String> ps = presignPart(u, uploadId, pn, chunk.length, chunkSha);
            assertEquals(200, ps.statusCode());
            assertTrue(ps.headers().firstValue("cache-control").orElse("").contains("no-store"));
            assertFalse(ps.body().contains("providerUploadId"));
            assertFalse(ps.body().contains("objectKey"));
            assertFalse(ps.body().contains(SECRET_KEY));

            JsonNode pj = objectMapper.readTree(ps.body());
            String uploadUrl = pj.get("uploadUrl").asString();
            String checksumHeader = pj.get("requiredHeaders").get("x-amz-checksum-sha256").asString();

            // Negative check on part 1: wrong checksum header rejected by SeaweedFS (400 BadDigest).
            if (pn == 1) {
                HttpResponse<String> badHdr = storageHttp.send(
                        HttpRequest.newBuilder(URI.create(uploadUrl))
                                .header("x-amz-checksum-sha256", "wrong-value")
                                .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertTrue(badHdr.statusCode() == 400 || badHdr.statusCode() == 403);
            }

            // Real direct PUT to SeaweedFS with NO app cookie / CSRF / AWS secret key!
            HttpResponse<String> putRes = storageHttp.send(
                    HttpRequest.newBuilder(URI.create(uploadUrl))
                            .header("x-amz-checksum-sha256", checksumHeader)
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, putRes.statusCode());
            String etag = putRes.headers().firstValue("etag").orElseThrow();

            // Wrong reported ETag rejected authoritatively (409 PART_CONFLICT).
            assertEquals(409, confirmPart(u, uploadId, pn, "\"0000000000000000\"", chunkSha).statusCode());

            // Authoritative confirm reconciles against SeaweedFS ListParts.
            assertEquals(200, confirmPart(u, uploadId, pn, etag, chunkSha).statusCode());
        }

        // Direct bytes MUST NOT inflate app-server network_bytes_transferred!
        Long netBytes = jdbcTemplate.queryForObject(
                "SELECT network_bytes_transferred FROM upload_sessions WHERE upload_id = ?", Long.class, uploadId);
        assertEquals(0L, netBytes);

        // Concurrent completion calls allow single 202 winner.
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        UUID fileId;
        try {
            Future<HttpResponse<String>> f1 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
            });
            Future<HttpResponse<String>> f2 = exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete");
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            HttpResponse<String> r1 = f1.get(20, TimeUnit.SECONDS);
            HttpResponse<String> r2 = f2.get(20, TimeUnit.SECONDS);
            List<Integer> codes = List.of(r1.statusCode(), r2.statusCode());
            assertTrue(codes.contains(202));
            assertTrue(codes.stream().allMatch(c -> c == 202 || c == 409));
            HttpResponse<String> winner = r1.statusCode() == 202 ? r1 : r2;
            fileId = UUID.fromString(objectMapper.readTree(winner.body()).get("targetFileId").asString());
        } finally {
            exec.shutdownNow();
        }

        // Hidden while PENDING_VERIFICATION (both download-url and proxied download return 404).
        assertEquals(404, postEmpty(u, "/api/v1/files/" + fileId + "/download-url").statusCode());
        assertEquals(404, get(u.client(), "/api/v1/files/" + fileId + "/content").statusCode());

        // Background SHA-256 verification promotes file.
        assertEquals(1, verificationWorker.runVerificationBatch().completed());
        assertEquals((long) totalSize, committedBytes(u.userId()));
        assertEquals(0L, reservedBytes(u.userId()));
        assertEquals(1L, countEvents(u.userId(), "UPLOAD_SUCCEEDED"));
        assertEquals(2L, countEvents(u.userId(), "DIRECT_PART_URL_ISSUED"));
        assertEquals(2L, countEvents(u.userId(), "DIRECT_PART_CONFIRMED"));

        // Download via pre-signed GET and verify exact byte-for-byte match.
        String dlUrl = objectMapper.readTree(postEmpty(u, "/api/v1/files/" + fileId + "/download-url").body())
                .get("downloadUrl").asString();
        HttpResponse<byte[]> dl = storageHttp.send(
                HttpRequest.newBuilder(URI.create(dlUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, dl.statusCode());
        assertArrayEquals(payload, dl.body());
    }

    @Test
    void enforcesPrivateBucketCorsAllowedAndDeniedOrigins() throws Exception {
        URI target = URI.create(endpoint + "/" + BUCKET + "/cors-probe-key");
        HttpClient raw = HttpClient.newHttpClient();

        HttpResponse<String> allowed = raw.send(HttpRequest.newBuilder(target)
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "x-amz-checksum-sha256")
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("http://localhost:5173",
                allowed.headers().firstValue("access-control-allow-origin").orElse(null));
        assertTrue(allowed.headers().firstValue("access-control-expose-headers").orElse("").toLowerCase().contains("etag"));

        HttpResponse<String> denied = raw.send(HttpRequest.newBuilder(target)
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://evil.example.test")
                .header("Access-Control-Request-Method", "PUT")
                .build(), HttpResponse.BodyHandlers.ofString());
        assertNotEquals("https://evil.example.test",
                denied.headers().firstValue("access-control-allow-origin").orElse(null));
        assertNotEquals("*",
                denied.headers().firstValue("access-control-allow-origin").orElse(null));
    }

    @Test
    void blocksCancelledSessionAndIntegrityMismatchDirectUploadsAndPreservesRevocableShares() throws Exception {
        UserSession u = registerAndLogin();
        byte[] part = makePayload(FIVE_MIB, (byte) 'M');
        UUID cancelId = initMultipart(u, "c.txt", FIVE_MIB, sha256Hex(part), FIVE_MIB);
        String preCancelUrl = objectMapper.readTree(presignPart(u, cancelId, 1, FIVE_MIB, sha256Hex(part)).body())
                .get("uploadUrl").asString();
        String checksumHdr = HexFormat.of().parseHex(sha256Hex(part)) != null
                ? java.util.Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha256Hex(part))) : "";

        // Cancel session before late direct PUT lands.
        assertEquals(204, delete(u, "/api/v1/uploads/multipart/" + cancelId).statusCode());
        // Cannot sign or confirm after cancellation.
        assertEquals(409, presignPart(u, cancelId, 1, FIVE_MIB, sha256Hex(part)).statusCode());
        assertEquals(409, confirmPart(u, cancelId, 1, null, sha256Hex(part)).statusCode());
        // Even if a pre-issued URL hits SeaweedFS late, session stays CANCELLED and invisible.
        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(preCancelUrl))
                        .header("x-amz-checksum-sha256", checksumHdr)
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(part)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals("CANCELLED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, cancelId));

        // Integrity mismatch on direct upload keeps file hidden and releases quota after cleanup.
        UUID badId = initMultipart(u, "bad.txt", FIVE_MIB, "0".repeat(64), FIVE_MIB);
        JsonNode ps = objectMapper.readTree(presignPart(u, badId, 1, FIVE_MIB, sha256Hex(part)).body());
        HttpResponse<String> put = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(ps.get("uploadUrl").asString()))
                        .header("x-amz-checksum-sha256", ps.get("requiredHeaders").get("x-amz-checksum-sha256").asString())
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(part)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, put.statusCode());
        assertEquals(200, confirmPart(u, badId, 1, put.headers().firstValue("etag").orElse(null), sha256Hex(part)).statusCode());
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + badId + "/complete").statusCode());
        assertEquals(1, verificationWorker.runVerificationBatch().failed());
        cleanupWorker.runCleanupBatch();
        assertEquals(0L, committedBytes(u.userId()));
        assertEquals(0L, reservedBytes(u.userId()));

        // Existing revocable sharing link stays proxied & revokes immediately (410).
        byte[] sContent = "REVOCABLE-SHARE\n".getBytes(StandardCharsets.UTF_8);
        JsonNode up = objectMapper.readTree(simpleUpload(u, "s.txt", sContent).body());
        UUID fileId = UUID.fromString(up.get("fileId").asString());
        JsonNode created = objectMapper.readTree(postJson(u.client(), u.csrf(), "/api/v1/shares",
                "{\"fileId\":\"" + fileId + "\",\"expiresIn\":\"24h\"}").body());
        String tok = created.get("shareUrl").asString().substring(created.get("shareUrl").asString().lastIndexOf('/') + 1);
        UUID shareId = UUID.fromString(created.get("shareLinkId").asString());
        assertEquals(200, get(HttpClient.newHttpClient(), "/api/v1/public/shares/" + tok).statusCode());
        assertEquals(204, delete(u, "/api/v1/shares/" + shareId).statusCode());
        assertEquals(410, get(HttpClient.newHttpClient(), "/api/v1/public/shares/" + tok).statusCode());
    }

    // --- Helpers ---

    private UUID initMultipart(UserSession u, String name, long size, String sha, int partSize) throws Exception {
        String body = "{\"filename\":\"" + name + "\",\"expectedSizeBytes\":" + size
                + ",\"expectedSha256\":\"" + sha + "\",\"contentType\":\"text/plain\",\"duplicatePolicy\":\"KEEP_BOTH\",\"partSizeBytes\":" + partSize + "}";
        HttpResponse<String> res = u.client().send(HttpRequest.newBuilder(uri("/api/v1/uploads/multipart"))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", u.csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, res.statusCode(), res.body());
        return UUID.fromString(objectMapper.readTree(res.body()).get("uploadId").asString());
    }

    private HttpResponse<String> presignPart(UserSession u, UUID uploadId, int pn, long size, String sha) throws Exception {
        return postJson(u.client(), u.csrf(), "/api/v1/uploads/multipart/" + uploadId + "/parts/" + pn + "/presign",
                "{\"expectedPartSizeBytes\":" + size + ",\"partSha256\":\"" + sha + "\"}");
    }

    private HttpResponse<String> confirmPart(UserSession u, UUID uploadId, int pn, String etag, String sha) throws Exception {
        String body = etag != null
                ? "{\"etag\":\"" + etag.replace("\"", "\\\"") + "\",\"partSha256\":\"" + sha + "\"}"
                : "{\"partSha256\":\"" + sha + "\"}";
        return postJson(u.client(), u.csrf(), "/api/v1/uploads/multipart/" + uploadId + "/parts/" + pn + "/confirm", body);
    }

    @Test
    void batchPresignAndConfirmPartsVerifyAuthoritativelyAndAccept32MiBPartSize() throws Exception {
        UserSession u = registerAndLogin();
        int totalSize = FIVE_MIB + 65_536;
        byte[] payload = makePayload(totalSize, (byte) 'B');
        byte[] p1 = Arrays.copyOfRange(payload, 0, FIVE_MIB);
        byte[] p2 = Arrays.copyOfRange(payload, FIVE_MIB, totalSize);
        String sha1 = sha256Hex(p1);
        String sha2 = sha256Hex(p2);

        // 1. Confirm 32 MiB partSizeBytes is now accepted by initiate.
        String init32Json = """
                {"filename":"large32.txt","expectedSizeBytes":%d,"expectedSha256":"%s","contentType":"text/plain","duplicatePolicy":"KEEP_BOTH","partSizeBytes":%d}
                """.formatted(totalSize, sha256Hex(payload), 32 * 1024 * 1024);
        HttpResponse<String> init32 = postJson(u.client(), u.csrf(), "/api/v1/uploads/multipart", init32Json);
        assertEquals(400, init32.statusCode(), "Missing Idempotency-Key should fail before part check");
        HttpResponse<String> init32Ok = u.client().send(HttpRequest.newBuilder(uri("/api/v1/uploads/multipart"))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", u.csrf())
                .POST(HttpRequest.BodyPublishers.ofString(init32Json)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, init32Ok.statusCode(), init32Ok.body());
        UUID upload32Id = UUID.fromString(objectMapper.readTree(init32Ok.body()).get("uploadId").asString());
        assertEquals(204, delete(u, "/api/v1/uploads/multipart/" + upload32Id).statusCode());

        // 2. Batch presign & confirm on a 2-part upload (single SeaweedFS ListParts + single DB tx).
        UUID uploadId = initMultipart(u, "batch.txt", totalSize, sha256Hex(payload), FIVE_MIB);
        String batchSignJson = """
                {"parts":[
                  {"partNumber":1,"expectedPartSizeBytes":%d,"partSha256":"%s"},
                  {"partNumber":2,"expectedPartSizeBytes":%d,"partSha256":"%s"}
                ]}
                """.formatted(p1.length, sha1, p2.length, sha2);
        HttpResponse<String> signResp = postJson(u.client(), u.csrf(),
                "/api/v1/uploads/multipart/" + uploadId + "/parts/presign-batch", batchSignJson);
        assertEquals(200, signResp.statusCode(), signResp.body());
        assertTrue(signResp.headers().firstValue("cache-control").orElse("").contains("no-store"));
        JsonNode signedParts = objectMapper.readTree(signResp.body()).get("parts");
        assertEquals(2, signedParts.size());

        // Reject empty batch.
        assertEquals(400, postJson(u.client(), u.csrf(),
                "/api/v1/uploads/multipart/" + uploadId + "/parts/presign-batch", "{\"parts\":[]}").statusCode());

        // PUT both parts directly to SeaweedFS.
        HttpClient storageHttp = HttpClient.newHttpClient();
        String[] etags = new String[2];
        for (int i = 0; i < 2; i++) {
            JsonNode sp = signedParts.get(i);
            byte[] chunk = sp.get("partNumber").asInt() == 1 ? p1 : p2;
            HttpResponse<String> putRes = storageHttp.send(
                    HttpRequest.newBuilder(URI.create(sp.get("uploadUrl").asString()))
                            .header("x-amz-checksum-sha256", sp.get("requiredHeaders").get("x-amz-checksum-sha256").asString())
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, putRes.statusCode());
            etags[sp.get("partNumber").asInt() - 1] = putRes.headers().firstValue("etag").orElseThrow();
        }

        // Wrong ETag in batch confirm rejected (409 PART_CONFLICT).
        String badConfirm = """
                {"parts":[
                  {"partNumber":1,"etag":"\\"0000000000000000\\"","partSha256":"%s"},
                  {"partNumber":2,"etag":%s,"partSha256":"%s"}
                ]}
                """.formatted(sha1, objectMapper.writeValueAsString(etags[1]), sha2);
        assertEquals(409, postJson(u.client(), u.csrf(),
                "/api/v1/uploads/multipart/" + uploadId + "/parts/confirm-batch", badConfirm).statusCode());

        // Valid batch confirm reconciles both parts in one call.
        String okConfirm = """
                {"parts":[
                  {"partNumber":1,"etag":%s,"partSha256":"%s"},
                  {"partNumber":2,"etag":%s,"partSha256":"%s"}
                ]}
                """.formatted(objectMapper.writeValueAsString(etags[0]), sha1,
                objectMapper.writeValueAsString(etags[1]), sha2);
        HttpResponse<String> confResp = postJson(u.client(), u.csrf(),
                "/api/v1/uploads/multipart/" + uploadId + "/parts/confirm-batch", okConfirm);
        assertEquals(200, confResp.statusCode(), confResp.body());
        JsonNode cj = objectMapper.readTree(confResp.body());
        assertEquals(2, cj.get("confirmedCount").asInt());
        assertEquals(2, cj.get("completedParts").asInt());
        assertEquals(totalSize, cj.get("verifiedBytes").asLong());

        // Repeat batch confirm is idempotent.
        assertEquals(200, postJson(u.client(), u.csrf(),
                "/api/v1/uploads/multipart/" + uploadId + "/parts/confirm-batch", okConfirm).statusCode());

        // Complete & verify integrity end-to-end.
        assertEquals(202, postEmpty(u, "/api/v1/uploads/multipart/" + uploadId + "/complete").statusCode());
        verificationWorker.runVerificationBatch();
        JsonNode done = objectMapper.readTree(get(u.client(), "/api/v1/uploads/multipart/" + uploadId).body());
        assertEquals("COMPLETED", done.get("sessionState").asString(), done.toString());
        assertEquals(totalSize, done.get("verifiedBytes").asLong());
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
                .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private UserSession registerAndLogin() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        String csrf = fetchCsrf(client);
        String email = "ps-" + UUID.randomUUID() + "@example.test";
        String pw = "Strong-PS-Password-123!";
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
        // Deterministic printable-ASCII variation across 4 KiB blocks (avoids NUL bytes in .txt fixtures).
        for (int i = 0; i < size; i += 4096) b[i] = (byte) ('!' + ((Math.abs((int) seed) + (i >> 12)) % 93));
        return b;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
