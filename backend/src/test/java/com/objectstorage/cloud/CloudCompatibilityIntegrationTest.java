package com.objectstorage.cloud;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.identity.InMemoryRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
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

import java.io.InputStream;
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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Final Vercel Hobby readiness integration tests:
 * - direct-only uploads reject proxied simple, version, and part endpoints (409 DIRECT_TRANSFER_REQUIRED)
 * - small direct uploads verify inline and preserve HTTP 201 Created
 * - direct version uploads preserve If-Match, increment version, and account quota accurately
 * - public shares redirect (302 Found) with presigned TTL = min(120s, remaining share lifetime)
 * - larger direct multipart uploads return 202 Accepted and verify immediately via authenticated
 *   POST /api/v1/uploads/multipart/{uploadId}/verify (preserving ownership, fencing, retries, idempotency)
 * - corrupted SHA-256 fails verification and releases reserved quota cleanly
 * - interrupted verification (expired CLAIMED lease) recovers via POST .../verify or daily cron
 * - daily /api/internal/maintenance cron rejects invalid/missing secret (401) and is idempotent
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false",
        "app.multipart.worker-enabled=false",
        "app.multipart.inline-verification-max-bytes=4096",
        "app.maintenance.cron-secret=test-cron-secret-value-1234567890",
        "storage.s3.direct-downloads-enabled=true",
        "storage.s3.direct-uploads-enabled=true",
        "storage.s3.direct-only-transfers=true",
        "storage.s3.auto-configure-cors=true",
        "storage.s3.cors-allowed-origins=http://localhost:5173"
})
class CloudCompatibilityIntegrationTest {

    private static final int FIVE_MIB = 5 * 1024 * 1024;
    private static final String CRON_SECRET = "test-cron-secret-value-1234567890";
    private static final String ACCESS_KEY = "cl-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "cl-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "cl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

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

    private static String endpoint;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
        }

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
    private InMemoryRateLimiter rateLimiter;

    @BeforeEach
    void clearRateLimits() {
        rateLimiter.clearAll();
    }

    private record UserSession(HttpClient client, String csrf, UUID userId) {
    }

    @Test
    void configReportsDirectOnlyTransfersTrue() throws Exception {
        UserSession user = registerAndLogin();
        HttpResponse<String> resp = get(user.client(), "/api/v1/uploads/multipart/config");
        assertEquals(200, resp.statusCode());
        JsonNode json = objectMapper.readTree(resp.body());
        assertTrue(json.get("directUploadsEnabled").asBoolean());
        assertTrue(json.get("directDownloadsEnabled").asBoolean());
        assertTrue(json.get("directOnlyTransfers").asBoolean());
    }

    @Test
    void rejectsProxiedSimpleVersionAndPartUploadsInDirectOnlyMode() throws Exception {
        UserSession user = registerAndLogin();
        byte[] payload = "small-proxied-body\n".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> simple = user.client().send(HttpRequest.newBuilder(uri("/api/v1/files"))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", "a.txt")
                .header("X-Expected-File-Size", String.valueOf(payload.length))
                .header("X-Duplicate-Policy", "CANCEL")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", user.csrf())
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, simple.statusCode());
        assertEquals("DIRECT_TRANSFER_REQUIRED", objectMapper.readTree(simple.body()).get("errorCode").asString());

        HttpResponse<String> version = user.client().send(
                HttpRequest.newBuilder(uri("/api/v1/files/" + UUID.randomUUID() + "/versions"))
                        .header("Content-Type", "application/octet-stream")
                        .header("X-Upload-Filename", "a.txt")
                        .header("X-Expected-File-Size", String.valueOf(payload.length))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .header("X-XSRF-TOKEN", user.csrf())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, version.statusCode());
        assertEquals("DIRECT_TRANSFER_REQUIRED", objectMapper.readTree(version.body()).get("errorCode").asString());

        HttpResponse<String> part = user.client().send(
                HttpRequest.newBuilder(uri("/api/v1/uploads/multipart/" + UUID.randomUUID() + "/parts/1"))
                        .header("Content-Type", "application/octet-stream")
                        .header("X-Expected-Part-Size", String.valueOf(payload.length))
                        .header("X-Part-SHA256", sha256Hex(payload))
                        .header("X-XSRF-TOKEN", user.csrf())
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, part.statusCode());
        assertEquals("DIRECT_TRANSFER_REQUIRED", objectMapper.readTree(part.body()).get("errorCode").asString());
    }

    @Test
    void smallDirectUploadVersionUploadQuotaAndShareTtlCapWorkCorrectly() throws Exception {
        UserSession user = registerAndLogin();
        byte[] v1Content = makePayload(1024, (byte) 0x41);
        UUID fileId = performDirectMultipartUpload(user, "tiny.txt", v1Content, null, null, 201, "COMPLETED");
        assertQuota(user.userId(), 1024L, 0L, 0L);

        // Fetch current ETag and upload v2 directly through multipart (1 part, inline verification -> 201).
        HttpResponse<String> meta = get(user.client(), "/api/v1/files/" + fileId);
        assertEquals(200, meta.statusCode());
        String etag = meta.headers().firstValue(HttpHeaders.ETAG).orElseThrow();
        byte[] v2Content = makePayload(2048, (byte) 0x42);
        UUID v2FileId = performDirectMultipartUpload(user, "tiny.txt", v2Content, fileId, etag, 201, "COMPLETED");
        assertEquals(fileId, v2FileId);
        assertQuota(user.userId(), 2048L, 1024L, 0L);

        // Create a 24h share -> presigned GET TTL must be capped at 120 seconds.
        HttpResponse<String> shareResp = postJson(user.client(), user.csrf(),
                "/api/v1/shares",
                "{\"fileId\":\"" + fileId + "\",\"expiresIn\":\"24h\"}");
        assertEquals(201, shareResp.statusCode());
        JsonNode shareJson = objectMapper.readTree(shareResp.body());
        String shareLinkId = shareJson.get("shareLinkId").asString();
        String shareUrl = shareJson.get("shareUrl").asString();
        String token = shareUrl.substring(shareUrl.lastIndexOf('/') + 1);

        HttpClient anon = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<byte[]> redir = anon.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + token)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(302, redir.statusCode());
        String location = redir.headers().firstValue(HttpHeaders.LOCATION).orElseThrow();
        assertTrue(location.startsWith(endpoint), "Expected Location to redirect directly to storage endpoint");
        assertEquals(120, extractAmzExpires(location));
        assertTrue(redir.headers().firstValue(HttpHeaders.CACHE_CONTROL).orElse("").contains("no-store"));
        assertEquals("no-referrer", redir.headers().firstValue("Referrer-Policy").orElse(""));
        assertEquals("nosniff", redir.headers().firstValue("X-Content-Type-Options").orElse(""));

        HttpResponse<byte[]> downloaded = anon.send(
                HttpRequest.newBuilder(URI.create(location)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, downloaded.statusCode());
        assertArrayEquals(v2Content, downloaded.body());

        // Shorten remaining share lifetime to ~25s -> presigned URL TTL must shrink to <= 25s.
        jdbcTemplate.update(
                "UPDATE share_links SET expires_at = ? WHERE share_link_id = ?",
                Timestamp.from(Instant.now().plusSeconds(25)), UUID.fromString(shareLinkId));
        HttpResponse<byte[]> nearExpiry = anon.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + token)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(302, nearExpiry.statusCode());
        int nearExpires = extractAmzExpires(nearExpiry.headers().firstValue(HttpHeaders.LOCATION).orElseThrow());
        assertTrue(nearExpires >= 1 && nearExpires <= 25, "Expected X-Amz-Expires in [1,25], got " + nearExpires);

        // Expire share -> 410 Gone (chk_share_links_expiry requires expires_at > created_at).
        jdbcTemplate.update(
                "UPDATE share_links SET created_at = ?, expires_at = ? WHERE share_link_id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)),
                Timestamp.from(Instant.now().minusSeconds(5)),
                UUID.fromString(shareLinkId));
        assertEquals(410, anon.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + token)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());

        // Revoked share must also fail with 410 Gone.
        assertEquals(204, delete(user, "/api/v1/shares/" + shareLinkId).statusCode());
        assertEquals(410, anon.send(
                HttpRequest.newBuilder(uri("/api/v1/public/shares/" + token)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void largeMultiPartDirectUploadVerifiesViaAuthenticatedPostWithoutWaitingForCron() throws Exception {
        UserSession owner = registerAndLogin();
        UserSession stranger = registerAndLogin();
        // 2 parts: 5 MiB + 16 KiB (> 4096 inline threshold so complete returns 202 PENDING_VERIFICATION).
        byte[] content = makePayload(FIVE_MIB + 16_384, (byte) 0x57);
        UUID uploadId = startAndConfirmMultipart(owner, "large-file.txt", content, FIVE_MIB, sha256Hex(content));

        // Verify endpoint rejects UPLOADING-not-yet-complete? Already confirmed parts, still UPLOADING.
        assertEquals(409, postEmpty(owner, "/api/v1/uploads/multipart/" + uploadId + "/verify").statusCode());

        HttpResponse<String> compResp = postEmpty(owner, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, compResp.statusCode());
        assertEquals("PENDING_VERIFICATION", objectMapper.readTree(compResp.body()).get("sessionState").asString());

        // Stranger cannot trigger verification or leak existence.
        assertEquals(404, postEmpty(stranger, "/api/v1/uploads/multipart/" + uploadId + "/verify").statusCode());

        // Simulate interrupted worker leaving an expired CLAIMED lease — POST .../verify must recover it.
        jdbcTemplate.update(
                "UPDATE background_jobs SET job_state = 'CLAIMED', created_at = ?, lease_expires_at = ?, attempts = 1, fencing_token = 1 WHERE target_id = ?",
                Timestamp.from(Instant.now().minusSeconds(600)),
                Timestamp.from(Instant.now().minusSeconds(300)),
                uploadId);

        HttpResponse<String> verify1 = postEmpty(owner, "/api/v1/uploads/multipart/" + uploadId + "/verify");
        assertEquals(200, verify1.statusCode());
        JsonNode verifiedJson = objectMapper.readTree(verify1.body());
        assertEquals("COMPLETED", verifiedJson.get("sessionState").asString(),
                "Unexpected verification result: " + verifiedJson);
        assertQuota(owner.userId(), content.length, 0L, 0L);

        // Repeated verify call is strictly idempotent.
        HttpResponse<String> verify2 = postEmpty(owner, "/api/v1/uploads/multipart/" + uploadId + "/verify");
        assertEquals(200, verify2.statusCode());
        assertEquals("COMPLETED", objectMapper.readTree(verify2.body()).get("sessionState").asString());
        assertQuota(owner.userId(), content.length, 0L, 0L);
    }

    @Test
    void corruptedSha256FailsVerificationAndReleasesReservedQuota() throws Exception {
        UserSession user = registerAndLogin();
        byte[] content = makePayload(8192, (byte) 0x63);
        String wrongExpectedSha = "0".repeat(64);
        UUID uploadId = startAndConfirmMultipart(user, "corrupt.txt", content, FIVE_MIB, wrongExpectedSha);

        HttpResponse<String> compResp = postEmpty(user, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, compResp.statusCode());
        HttpResponse<String> verifyResp = postEmpty(user, "/api/v1/uploads/multipart/" + uploadId + "/verify");
        assertEquals(200, verifyResp.statusCode());
        JsonNode json = objectMapper.readTree(verifyResp.body());
        assertEquals("FAILED", json.get("sessionState").asString());
        assertEquals("CHECKSUM_MISMATCH", json.get("errorCode").asString());
        // Quota reservation must be completely released and active_bytes must remain 0.
        assertQuota(user.userId(), 0L, 0L, 0L);
    }

    @Test
    void oversizedDirectUploadDefersVerificationAndMaintenanceCronRecoversIdempotently() throws Exception {
        UserSession user = registerAndLogin();
        byte[] content = makePayload(8192, (byte) 0x52); // > 4096 inline test threshold
        UUID uploadId = startAndConfirmMultipart(user, "deferred.txt", content, FIVE_MIB, sha256Hex(content));

        HttpResponse<String> compResp = postEmpty(user, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(202, compResp.statusCode());
        assertEquals("PENDING_VERIFICATION", objectMapper.readTree(compResp.body()).get("sessionState").asString());

        HttpClient anon = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        // Missing or wrong CRON_SECRET must fail closed with 401.
        assertEquals(401, anon.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(401, anon.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-token")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());

        // Seed an expired SPRING_SESSION row (PRIMARY_ID/SESSION_ID are CHAR(36)).
        String expiredSessionId = UUID.randomUUID().toString();
        long nowMs = Instant.now().toEpochMilli();
        jdbcTemplate.update(
                "INSERT INTO SPRING_SESSION (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME, PRINCIPAL_NAME) VALUES (?, ?, ?, ?, ?, ?, ?)",
                expiredSessionId, expiredSessionId, nowMs - 7200_000L, nowMs - 3600_000L, 1800, nowMs - 60_000L, "expired@example.test");

        // Simulate an interrupted worker leaving an expired CLAIMED lease on background_jobs
        // (chk_background_jobs_lease_state requires lease_expires_at >= created_at).
        jdbcTemplate.update(
                "UPDATE background_jobs SET job_state = 'CLAIMED', created_at = ?, lease_expires_at = ?, attempts = 1, fencing_token = 1 WHERE target_id = ?",
                Timestamp.from(Instant.now().minusSeconds(600)),
                Timestamp.from(Instant.now().minusSeconds(300)),
                uploadId);

        // Authorized daily maintenance recovers the expired lease, completes verification, and purges expired session.
        HttpResponse<String> run1 = anon.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + CRON_SECRET)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, run1.statusCode());
        assertTrue(run1.headers().firstValue(HttpHeaders.CACHE_CONTROL).orElse("").contains("no-store"));
        JsonNode report1 = objectMapper.readTree(run1.body());
        assertEquals(1, report1.get("verifications").get("completed").asInt());
        assertTrue(report1.get("expiredSessionsDeleted").asInt() >= 1);

        assertEquals("COMPLETED",
                objectMapper.readTree(get(user.client(), "/api/v1/uploads/multipart/" + uploadId).body())
                        .get("sessionState").asString());
        assertQuota(user.userId(), content.length, 0L, 0L);
        Integer remainingExpired = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SPRING_SESSION WHERE PRIMARY_ID = ?", Integer.class, expiredSessionId);
        assertEquals(0, remainingExpired);

        // Repeating the cron invocation is strictly idempotent.
        HttpResponse<String> run2 = anon.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + CRON_SECRET)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, run2.statusCode());
        JsonNode report2 = objectMapper.readTree(run2.body());
        assertEquals(0, report2.get("verifications").get("claimed").asInt());
        assertEquals(0, report2.get("verifications").get("completed").asInt());
    }

    @Test
    void cloudProfileDefaultsMatchVercelHobbyConstraints() throws Exception {
        String yaml;
        try (InputStream in = CloudCompatibilityIntegrationTest.class.getResourceAsStream("/application-cloud.yml")) {
            assertNotNull(in, "application-cloud.yml must exist on classpath");
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(yaml.contains("enabled: ${FLYWAY_ENABLED:false}"), "Cloud Flyway must default to false");
        assertTrue(yaml.contains("direct-only-transfers: ${DIRECT_ONLY_TRANSFERS:true}"), "Direct-only mode must default to true");
        assertTrue(yaml.contains("version-aware-deletion: ${S3_VERSION_AWARE_DELETION:true}"));
        assertTrue(yaml.contains("checksum-when-required: ${S3_CHECKSUM_WHEN_REQUIRED:true}"));
        assertTrue(yaml.contains("send-sha256-checksum-headers: ${S3_SEND_SHA256_CHECKSUM_HEADERS:false}"));
        assertTrue(yaml.contains("cleanup-cron: ${SESSION_CLEANUP_CRON:-}"));
        assertTrue(yaml.contains("enabled: ${CLEANUP_WORKER_ENABLED:false}"));
        assertTrue(yaml.contains("worker-enabled: ${MULTIPART_WORKER_ENABLED:false}"));
        assertTrue(yaml.contains("cron-secret: ${CRON_SECRET:}"));
        assertFalse(yaml.contains("ddl-auto: update") || yaml.contains("ddl-auto: create"));
    }

    private UUID performDirectMultipartUpload(UserSession user,
                                              String filename,
                                              byte[] content,
                                              UUID targetFileId,
                                              String ifMatch,
                                              int expectedStatus,
                                              String expectedState) throws Exception {
        UUID uploadId = startAndConfirmMultipart(user, filename, content, FIVE_MIB, sha256Hex(content), targetFileId, ifMatch);
        HttpResponse<String> compResp = postEmpty(user, "/api/v1/uploads/multipart/" + uploadId + "/complete");
        assertEquals(expectedStatus, compResp.statusCode());
        JsonNode json = objectMapper.readTree(compResp.body());
        assertEquals(expectedState, json.get("sessionState").asString());
        return UUID.fromString(json.get("targetFileId").asString());
    }

    private UUID startAndConfirmMultipart(UserSession user,
                                          String filename,
                                          byte[] content,
                                          int partSizeBytes,
                                          String declaredFullSha256) throws Exception {
        return startAndConfirmMultipart(user, filename, content, partSizeBytes, declaredFullSha256, null, null);
    }

    private UUID startAndConfirmMultipart(UserSession user,
                                          String filename,
                                          byte[] content,
                                          int partSizeBytes,
                                          String declaredFullSha256,
                                          UUID targetFileId,
                                          String ifMatch) throws Exception {
        String policy = targetFileId != null ? "NEW_VERSION" : "CANCEL";
        String targetField = targetFileId != null ? ",\"targetFileId\":\"" + targetFileId + "\"" : "";
        String initBody = "{\"filename\":\"" + filename + "\",\"expectedSizeBytes\":" + content.length
                + ",\"expectedSha256\":\"" + declaredFullSha256 + "\",\"contentType\":\"text/plain\""
                + ",\"duplicatePolicy\":\"" + policy + "\",\"partSizeBytes\":" + partSizeBytes + targetField + "}";
        HttpRequest.Builder req = HttpRequest.newBuilder(uri("/api/v1/uploads/multipart"))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", user.csrf())
                .POST(HttpRequest.BodyPublishers.ofString(initBody));
        if (ifMatch != null) {
            req.header(HttpHeaders.IF_MATCH, ifMatch);
        }
        HttpResponse<String> init = user.client().send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, init.statusCode());
        JsonNode initJson = objectMapper.readTree(init.body());
        UUID uploadId = UUID.fromString(initJson.get("uploadId").asString());
        int totalParts = initJson.get("totalParts").asInt();

        HttpClient storageClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        for (int pn = 1; pn <= totalParts; pn++) {
            int start = (pn - 1) * partSizeBytes;
            int end = Math.min(start + partSizeBytes, content.length);
            byte[] partBytes = Arrays.copyOfRange(content, start, end);
            String partSha = sha256Hex(partBytes);

            HttpResponse<String> presign = postJson(user.client(), user.csrf(),
                    "/api/v1/uploads/multipart/" + uploadId + "/parts/" + pn + "/presign",
                    "{\"expectedPartSizeBytes\":" + partBytes.length + ",\"partSha256\":\"" + partSha + "\"}");
            assertEquals(200, presign.statusCode());
            JsonNode signed = objectMapper.readTree(presign.body());
            String uploadUrl = signed.get("uploadUrl").asString();

            HttpRequest.Builder putBuilder = HttpRequest.newBuilder(URI.create(uploadUrl))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(partBytes));
            signed.get("requiredHeaders").properties().forEach(entry -> {
                String key = entry.getKey();
                if (!key.equalsIgnoreCase("Content-Length") && !key.equalsIgnoreCase("Host")) {
                    putBuilder.header(key, entry.getValue().asString());
                }
            });
            HttpResponse<String> putResp = storageClient.send(putBuilder.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, putResp.statusCode());
            String etag = putResp.headers().firstValue("etag").orElse(null);

            String confirmBody = etag != null
                    ? "{\"etag\":\"" + etag.replace("\"", "\\\"") + "\",\"partSha256\":\"" + partSha + "\"}"
                    : "{\"partSha256\":\"" + partSha + "\"}";
            HttpResponse<String> confirm = postJson(user.client(), user.csrf(),
                    "/api/v1/uploads/multipart/" + uploadId + "/parts/" + pn + "/confirm", confirmBody);
            assertEquals(200, confirm.statusCode());
        }
        return uploadId;
    }

    private void assertQuota(UUID userId, long active, long historical, long reserved) {
        var row = jdbcTemplate.queryForMap(
                "SELECT active_bytes, historical_bytes, reserved_bytes FROM storage_quotas WHERE user_id = ?",
                userId);
        assertEquals(active, ((Number) row.get("active_bytes")).longValue(), "active_bytes mismatch");
        assertEquals(historical, ((Number) row.get("historical_bytes")).longValue(), "historical_bytes mismatch");
        assertEquals(reserved, ((Number) row.get("reserved_bytes")).longValue(), "reserved_bytes mismatch");
    }

    private static int extractAmzExpires(String url) {
        String query = URI.create(url).getRawQuery();
        for (String param : query.split("&")) {
            if (param.startsWith("X-Amz-Expires=")) {
                return Integer.parseInt(param.substring("X-Amz-Expires=".length()));
            }
        }
        throw new AssertionError("Missing X-Amz-Expires in presigned URL");
    }

    private UserSession registerAndLogin() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        String csrf = fetchCsrf(client);
        String email = "cl-" + UUID.randomUUID() + "@example.test";
        String pw = "Strong-Cloud-Password-123!";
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
                .header("Idempotency-Key", UUID.randomUUID().toString())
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

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] makePayload(int size, byte seed) {
        byte[] b = new byte[size];
        Arrays.fill(b, seed);
        return b;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
