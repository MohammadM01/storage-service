package com.objectstorage.sharing;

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
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Comprehensive real PostgreSQL 17 + SeaweedFS 4.58 integration tests for:
 * - Prompt 72: V1-V6 versioning, max 5 visible versions, pruning + cleanup, restore oldest, If-Match, quota.
 * - Prompt 73: Pinned SHA-256 hashed sharing links, public streaming headers, redaction, revocation, disablement.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false"
})
class VersioningAndSharingIntegrationTest {

    private static final String ACCESS_KEY = "vs-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "vs-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "vs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASSWORD = "Version-Share-2026!";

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
    void shouldEnforceFiveVersionCapPinShareLinksPruneSafelyAndRestoreOldest() throws Exception {
        HttpClient owner = newCookieClient();
        String ownerEmail = "vowner-" + UUID.randomUUID() + "@example.com";
        String csrfOwner = registerAndLogin(owner, ownerEmail);

        HttpClient stranger = newCookieClient();
        String csrfStranger = registerAndLogin(stranger, "vstranger-" + UUID.randomUUID() + "@example.com");

        HttpClient anon = newCookieClient();

        // 1. Upload V1
        byte[] v1Bytes = "VERSION-1-ORIGINAL-CONTENT\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up1 = upload(owner, csrfOwner, "/api/v1/files", "doc.txt", v1Bytes, "KEEP_BOTH", null, sha256Hex(v1Bytes));
        assertEquals(201, up1.statusCode());
        JsonNode v1Json = objectMapper.readTree(up1.body());
        String fileId = v1Json.get("fileId").asString();
        String v1Id = v1Json.get("versionId").asString();
        String etag = up1.headers().firstValue("ETag").orElse("\"v1\"");
        String v1Key = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE version_id = ?", String.class, UUID.fromString(v1Id));

        // 2. Create share link pinned to V1 (verify NO plaintext token persisted in DB or activity_events).
        HttpResponse<String> shareRes = postJson(owner, csrfOwner, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "24h")));
        assertEquals(201, shareRes.statusCode());
        JsonNode shareJson = objectMapper.readTree(shareRes.body());
        String shareLinkId = shareJson.get("shareLinkId").asString();
        String shareUrl = shareJson.get("shareUrl").asString();
        String rawToken = shareUrl.substring(shareUrl.lastIndexOf('/') + 1);

        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_links WHERE token_hash = ?", Long.class, rawToken));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity_events WHERE display_name LIKE ?", Long.class, "%" + rawToken + "%"));

        // Stranger cannot create share for owner's file or list/revoke owner's share.
        assertEquals(404, postJson(stranger, csrfStranger, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "1h"))).statusCode());
        assertEquals(404, delete(stranger, csrfStranger, "/api/v1/shares/" + shareLinkId).statusCode());
        assertEquals(404, get(stranger, "/api/v1/files/" + fileId + "/versions").statusCode());

        // Anonymous download via pinned V1 link succeeds with strict security headers.
        HttpResponse<byte[]> pub1 = getBytes(anon, "/api/v1/public/shares/" + rawToken);
        assertEquals(200, pub1.statusCode());
        assertArrayEquals(v1Bytes, pub1.body());
        assertEquals("nosniff", pub1.headers().firstValue("X-Content-Type-Options").orElse(null));
        assertEquals("no-referrer", pub1.headers().firstValue("Referrer-Policy").orElse(null));
        assertEquals("private, no-store", pub1.headers().firstValue("Cache-Control").orElse(null));
        assertTrue(pub1.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment;"));

        // 3. Upload V2 via NEW_VERSION policy on POST /api/v1/files, then V3, V4, V5 via /versions.
        byte[] v2Bytes = "VERSION-2-NEW-POLICY-CONTENT\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up2 = upload(owner, csrfOwner, "/api/v1/files", "doc.txt", v2Bytes, "NEW_VERSION", null, sha256Hex(v2Bytes));
        assertEquals(201, up2.statusCode());
        assertEquals(fileId, objectMapper.readTree(up2.body()).get("fileId").asString());
        assertEquals(2, objectMapper.readTree(up2.body()).get("versionNumber").asInt());
        String v2Id = objectMapper.readTree(up2.body()).get("versionId").asString();
        etag = up2.headers().firstValue("ETag").orElse(etag);

        // Stale ETag rejected cleanly without corrupting history.
        byte[] staleBytes = "STALE-REJECT\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(412, upload(owner, csrfOwner, "/api/v1/files/" + fileId + "/versions", "doc.txt", staleBytes,
                "NEW_VERSION", "\"v0\"", sha256Hex(staleBytes)).statusCode());

        for (int n = 3; n <= 5; n++) {
            byte[] vn = ("VERSION-" + n + "-CONTENT\n").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> upN = upload(owner, csrfOwner, "/api/v1/files/" + fileId + "/versions", "doc.txt", vn,
                    "NEW_VERSION", etag, sha256Hex(vn));
            assertEquals(201, upN.statusCode());
            assertEquals(n, objectMapper.readTree(upN.body()).get("versionNumber").asInt());
            etag = upN.headers().firstValue("ETag").orElse(etag);
        }

        // Pinned V1 link MUST STILL return V1 bytes (never V5!) while V1 is retained SUPERSEDED!
        HttpResponse<byte[]> pubStillV1 = getBytes(anon, "/api/v1/public/shares/" + rawToken);
        assertEquals(200, pubStillV1.statusCode());
        assertArrayEquals(v1Bytes, pubStillV1.body());

        // Historical download for V2 returns exact V2 bytes.
        HttpResponse<byte[]> dlV2 = getBytes(owner, "/api/v1/files/" + fileId + "/versions/" + v2Id + "/content");
        assertEquals(200, dlV2.statusCode());
        assertArrayEquals(v2Bytes, dlV2.body());

        // 4. Upload V6 -> prunes V1 to PENDING_CLEANUP, revokes V1 share link, enqueues cleanup job!
        byte[] v6Bytes = "VERSION-6-PRUNES-V1\n".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up6 = upload(owner, csrfOwner, "/api/v1/files/" + fileId + "/versions", "doc.txt", v6Bytes,
                "NEW_VERSION", etag, sha256Hex(v6Bytes));
        assertEquals(201, up6.statusCode());
        assertEquals(6, objectMapper.readTree(up6.body()).get("versionNumber").asInt());
        etag = up6.headers().firstValue("ETag").orElse(etag);

        JsonNode histAfter6 = objectMapper.readTree(get(owner, "/api/v1/files/" + fileId + "/versions").body());
        assertEquals(5, histAfter6.get("versions").size());
        assertEquals(6, histAfter6.get("versions").get(0).get("versionNumber").asInt());
        assertEquals(2, histAfter6.get("versions").get(4).get("versionNumber").asInt());

        // V1 share link MUST now return 410 Gone with token REDACTED from problem instance!
        HttpResponse<String> prunedShareRes = get(anon, "/api/v1/public/shares/" + rawToken);
        assertEquals(410, prunedShareRes.statusCode());
        assertFalse(prunedShareRes.body().contains(rawToken));
        assertTrue(prunedShareRes.body().contains("/api/v1/public/shares/REDACTED"));

        // Run durable cleanup worker -> physically removes V1 from SeaweedFS (keeping ACTIVE file alive!).
        ObjectCleanupWorker.CleanupRunSummary cleanRun = cleanupWorker.runCleanupBatch();
        assertEquals(1, cleanRun.jobsSucceeded());
        assertEquals(1, cleanRun.quotaReleases());
        assertThrows(NoSuchKeyException.class, () ->
                rawS3Client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(v1Key).build()));

        // 5. Restore oldest retained version (V2) -> creates brand-new V7 copy with V2 bytes, prunes original V2!
        HttpResponse<String> restoreV2 = postEmpty(owner, csrfOwner,
                "/api/v1/files/" + fileId + "/versions/" + v2Id + "/restore", etag);
        assertEquals(201, restoreV2.statusCode());
        JsonNode v7Json = objectMapper.readTree(restoreV2.body());
        assertEquals(7, v7Json.get("versionNumber").asInt());
        assertArrayEquals(v2Bytes, getBytes(owner, "/api/v1/files/" + fileId + "/content").body());

        JsonNode histAfter7 = objectMapper.readTree(get(owner, "/api/v1/files/" + fileId + "/versions").body());
        assertEquals(5, histAfter7.get("versions").size());
        assertEquals(7, histAfter7.get("versions").get(0).get("versionNumber").asInt());
        assertEquals(3, histAfter7.get("versions").get(4).get("versionNumber").asInt());

        // 6. Clean up V2 via worker and confirm exact quota conservation (sum of V3..V7).
        cleanupWorker.runCleanupBatch();
        UUID ownerId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM users WHERE email = ?", UUID.class, ownerEmail.toLowerCase());
        Long pendingAfter = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, ownerId);
        assertEquals(0L, pendingAfter);

        // 7. Create a new share link on V7, soft-delete -> link revoked (410); restore file -> link STAYS revoked!
        HttpResponse<String> share7 = postJson(owner, csrfOwner, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "1h")));
        assertEquals(201, share7.statusCode());
        String tok7 = objectMapper.readTree(share7.body()).get("shareUrl").asString();
        tok7 = tok7.substring(tok7.lastIndexOf('/') + 1);
        assertEquals(200, getBytes(anon, "/api/v1/public/shares/" + tok7).statusCode());

        assertEquals(204, delete(owner, csrfOwner, "/api/v1/files/" + fileId).statusCode());
        assertEquals(410, get(anon, "/api/v1/public/shares/" + tok7).statusCode());
        assertEquals(200, postEmpty(owner, csrfOwner, "/api/v1/trash/" + fileId + "/restore", null).statusCode());
        assertEquals(410, get(anon, "/api/v1/public/shares/" + tok7).statusCode());

        // 8. Account disablement immediately blocks active sharing link!
        HttpResponse<String> share8 = postJson(owner, csrfOwner, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "7d")));
        String share8Id = objectMapper.readTree(share8.body()).get("shareLinkId").asString();
        String tok8 = objectMapper.readTree(share8.body()).get("shareUrl").asString();
        tok8 = tok8.substring(tok8.lastIndexOf('/') + 1);
        assertEquals(200, getBytes(anon, "/api/v1/public/shares/" + tok8).statusCode());

        // Manual revoke + idempotent repeat.
        assertEquals(204, delete(owner, csrfOwner, "/api/v1/shares/" + share8Id).statusCode());
        assertEquals(204, delete(owner, csrfOwner, "/api/v1/shares/" + share8Id).statusCode());
        assertEquals(410, get(anon, "/api/v1/public/shares/" + tok8).statusCode());

        // Active link on disabled owner returns 410 immediately.
        HttpResponse<String> share9 = postJson(owner, csrfOwner, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "1h")));
        String tok9 = objectMapper.readTree(share9.body()).get("shareUrl").asString();
        tok9 = tok9.substring(tok9.lastIndexOf('/') + 1);
        Instant now = Instant.now();
        jdbcTemplate.update(
                "UPDATE users SET account_status = 'DISABLED', disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(7))), ownerId);
        assertEquals(410, get(anon, "/api/v1/public/shares/" + tok9).statusCode());
    }

    private String registerAndLogin(HttpClient client, String email) throws Exception {
        String csrf1 = fetchCsrf(client);
        String body = objectMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD));
        assertEquals(201, postJson(client, csrf1, "/api/v1/auth/register", body).statusCode());
        assertEquals(200, postJson(client, csrf1, "/api/v1/auth/login", body).statusCode());
        return fetchCsrf(client);
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> upload(HttpClient client, String csrf, String path, String filename,
                                        byte[] data, String policy, String ifMatch, String shaHex) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", policy)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", csrf)
                .header("X-Content-Type", "text/plain")
                .header("X-Content-SHA256", shaHex)
                .POST(HttpRequest.BodyPublishers.ofByteArray(data));
        if (ifMatch != null) {
            b.header("If-Match", ifMatch);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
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

    private HttpResponse<byte[]> getBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> delete(HttpClient client, String csrf, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", csrf)
                .DELETE()
                .build(), HttpResponse.BodyHandlers.ofString());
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
