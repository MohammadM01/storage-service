package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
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
import java.util.ArrayList;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 + SeaweedFS 4.58 integration & concurrency tests for OBSTRIX Phase 19:
 * - Password-protected sharing (Argon2id, metadata hiding, policy_revision grant invalidation)
 * - Atomic one-time & limited downloads under high concurrency (12 simultaneous threads -> 1 success)
 * - Idempotency key retry safety (no double consumption)
 * - Backend-enforced PREVIEW_ONLY and DOWNLOAD_ONLY access modes + single-use stream nonces
 * - Range preview (206 / 416) and security headers (noindex, no-store, no-referrer, sandbox CSP)
 * - Expiration, revocation, regeneration, cross-account isolation, lifecycle gates
 * - Rate limiting on repeated wrong password attempts
 * - Share management filtering, search, sorting, analytics, and status counts
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false"
})
class AdvancedSharingIntegrationTest {

    private static final String ACCESS_KEY = "as-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "as-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "as-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Adv-Share-User-2026!";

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
        registry.add("storage.s3.region", () -> "us-east-1");
        registry.add("storage.s3.bucket", () -> BUCKET);
        registry.add("storage.s3.access-key", () -> ACCESS_KEY);
        registry.add("storage.s3.secret-key", () -> SECRET_KEY);
        registry.add("storage.s3.path-style-access", () -> "true");
    }

    @BeforeAll
    static void createBucket() {
        URI endpoint = URI.create("http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333));
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RateLimiter rateLimiter;

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void passwordProtectedShareHidesMetadataAndInvalidatesGrantOnPolicyChangeAndRegeneration() throws Exception {
        var owner = registerAndLogin("pw-owner-" + UUID.randomUUID() + "@obstrix.test");
        byte[] content = "Top secret phase 19 sharing payload 0123456789".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "confidential-report.txt", content);

        // Create password-protected share
        String sharePw = "Correct-Horse-99!";
        String createBody = objectMapper.writeValueAsString(Map.of(
                "fileId", fileId,
                "expiresIn", "24h",
                "accessMode", "PREVIEW_AND_DOWNLOAD",
                "password", sharePw,
                "confirmPassword", sharePw
        ));
        HttpResponse<String> createdRes = postJson(owner.client, owner.csrf, "/api/v1/shares", createBody);
        assertEquals(201, createdRes.statusCode(), createdRes.body());
        JsonNode created = objectMapper.readTree(createdRes.body());
        String shareId = created.get("shareLinkId").asString();
        String shareUrl = created.get("shareUrl").asString();
        assertTrue(shareUrl.contains("/s/"), "Expected branded /s/<token> share URL");
        String rawToken = shareUrl.substring(shareUrl.lastIndexOf('/') + 1);

        // DB stores ONLY Argon2id hash and SHA-256 token hash (never plaintext password or token)
        Map<String, Object> dbRow = jdbcTemplate.queryForMap(
                "SELECT token_hash, password_hash, view_count, downloads_consumed, policy_revision FROM share_links WHERE share_link_id = ?",
                UUID.fromString(shareId));
        String storedHash = (String) dbRow.get("password_hash");
        String storedTokenHash = (String) dbRow.get("token_hash");
        assertTrue(storedHash.startsWith("{argon2}$argon2id$"), "Password must use Argon2id");
        assertFalse(storedHash.contains(sharePw));
        assertEquals(64, storedTokenHash.length());
        assertNotEquals(rawToken, storedTokenHash);

        // Anonymous visitor sees ZERO file metadata while locked
        HttpClient visitor = newCookieClient();
        String visitorCsrf = fetchCsrf(visitor);
        HttpResponse<String> metaLocked = get(visitor, "/api/v1/public/shares/" + rawToken + "/meta");
        assertEquals(200, metaLocked.statusCode());
        assertTrue(metaLocked.headers().firstValue("X-Robots-Tag").orElse("").contains("noindex"));
        assertEquals("no-referrer", metaLocked.headers().firstValue("Referrer-Policy").orElse(""));
        JsonNode lockedJson = objectMapper.readTree(metaLocked.body());
        assertTrue(lockedJson.get("locked").asBoolean());
        assertTrue(lockedJson.get("passwordProtected").asBoolean());
        assertTrue(lockedJson.get("displayName").isNull(), "Filename must stay hidden before unlock");
        assertTrue(lockedJson.get("expiresAt").isNull(), "Expiry must stay hidden before unlock");
        assertTrue(lockedJson.get("accessMode").isNull(), "Access mode must stay hidden before unlock");
        assertFalse(metaLocked.body().contains("confidential-report.txt"));

        // Direct preview/download/legacy GET all fail with 401 before unlock
        assertEquals(401, get(visitor, "/api/v1/public/shares/" + rawToken + "/preview").statusCode());
        assertEquals(401, postJson(visitor, visitorCsrf, "/api/v1/public/shares/" + rawToken + "/download", "{}").statusCode());
        assertEquals(401, get(visitor, "/api/v1/public/shares/" + rawToken).statusCode());

        // Wrong password returns 401 and does NOT increment view_count or downloads_consumed
        HttpResponse<String> wrongRes = postJson(visitor, visitorCsrf,
                "/api/v1/public/shares/" + rawToken + "/unlock",
                objectMapper.writeValueAsString(Map.of("password", "Wrong-Password-1!")));
        assertEquals(401, wrongRes.statusCode());
        assertTrue(wrongRes.body().contains("SHARE_PASSWORD_INVALID"));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT view_count FROM share_links WHERE share_link_id = ?", Long.class, UUID.fromString(shareId)));

        // Valid password unlocks and increments view_count strictly once
        HttpResponse<String> unlockRes = postJson(visitor, visitorCsrf,
                "/api/v1/public/shares/" + rawToken + "/unlock",
                objectMapper.writeValueAsString(Map.of("password", sharePw)));
        assertEquals(200, unlockRes.statusCode(), unlockRes.body());
        JsonNode unlocked = objectMapper.readTree(unlockRes.body());
        assertFalse(unlocked.get("locked").asBoolean());
        assertEquals("confidential-report.txt", unlocked.get("displayName").asString());
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT view_count FROM share_links WHERE share_link_id = ?", Long.class, UUID.fromString(shareId)));

        // Range preview works (206 Partial Content + sandbox CSP) and does NOT consume downloads
        HttpResponse<byte[]> rangeRes = visitor.send(HttpRequest.newBuilder(
                        uri("/api/v1/public/shares/" + rawToken + "/preview"))
                .header("Range", "bytes=0-9")
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, rangeRes.statusCode());
        assertTrue(rangeRes.headers().firstValue("Content-Security-Policy").orElse("").contains("sandbox"));
        assertEquals("bytes 0-9/" + content.length, rangeRes.headers().firstValue("Content-Range").orElse(""));
        assertEquals("Top secret", new String(rangeRes.body(), StandardCharsets.UTF_8));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT downloads_consumed FROM share_links WHERE share_link_id = ?", Integer.class, UUID.fromString(shareId)));

        // Invalid range returns 416
        HttpResponse<String> badRangeRes = visitor.send(HttpRequest.newBuilder(
                        uri("/api/v1/public/shares/" + rawToken + "/preview"))
                .header("Range", "bytes=999-1000")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(416, badRangeRes.statusCode());

        // Password change bumps policy_revision and IMMEDIATELY invalidates visitor's session grant
        String newPw = "Updated-Secret-2026!";
        HttpResponse<String> patchRes = patchJson(owner.client, owner.csrf, "/api/v1/shares/" + shareId,
                objectMapper.writeValueAsString(Map.of("newPassword", newPw, "confirmPassword", newPw)));
        assertEquals(200, patchRes.statusCode(), patchRes.body());
        assertEquals(1L, objectMapper.readTree(patchRes.body()).get("policyRevision").asLong());

        HttpResponse<String> afterChangeMeta = get(visitor, "/api/v1/public/shares/" + rawToken + "/meta");
        assertTrue(objectMapper.readTree(afterChangeMeta.body()).get("locked").asBoolean(),
                "Changing share password must immediately invalidate active browser session grants");
        assertEquals(401, get(visitor, "/api/v1/public/shares/" + rawToken + "/preview").statusCode());

        // Re-unlock with new password succeeds
        HttpResponse<String> reUnlock = postJson(visitor, visitorCsrf,
                "/api/v1/public/shares/" + rawToken + "/unlock",
                objectMapper.writeValueAsString(Map.of("password", newPw)));
        assertEquals(200, reUnlock.statusCode());

        // Regenerate link rotates token; old token immediately returns 410 Gone
        HttpResponse<String> regenRes = postJson(owner.client, owner.csrf,
                "/api/v1/shares/" + shareId + "/regenerate", "{}");
        assertEquals(200, regenRes.statusCode());
        String newUrl = objectMapper.readTree(regenRes.body()).get("shareUrl").asString();
        String newToken = newUrl.substring(newUrl.lastIndexOf('/') + 1);
        assertNotEquals(rawToken, newToken);
        assertEquals(410, get(visitor, "/api/v1/public/shares/" + rawToken + "/meta").statusCode());
        assertEquals(200, get(visitor, "/api/v1/public/shares/" + newToken + "/meta").statusCode());
    }

    @Test
    void concurrentOneTimeShareAllowsStrictlyOneDownloadAndIdempotencyDoesNotDoubleConsume() throws Exception {
        var owner = registerAndLogin("ot-owner-" + UUID.randomUUID() + "@obstrix.test");
        byte[] payload = "one-time-download-integrity-data".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "one-time.txt", payload);

        String createBody = objectMapper.writeValueAsString(Map.of(
                "fileId", fileId,
                "expiresIn", "1h",
                "accessMode", "DOWNLOAD_ONLY",
                "maxDownloads", 1
        ));
        HttpResponse<String> createdRes = postJson(owner.client, owner.csrf, "/api/v1/shares", createBody);
        assertEquals(201, createdRes.statusCode());
        JsonNode created = objectMapper.readTree(createdRes.body());
        String shareId = created.get("shareLinkId").asString();
        String rawToken = created.get("shareUrl").asString();
        rawToken = rawToken.substring(rawToken.lastIndexOf('/') + 1);

        // DOWNLOAD_ONLY blocks preview
        HttpClient previewClient = newCookieClient();
        assertEquals(403, get(previewClient, "/api/v1/public/shares/" + rawToken + "/preview").statusCode());

        // 12 concurrent visitors race for a single one-time download authorization
        int threads = 12;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger(0);
        AtomicInteger exhausted = new AtomicInteger(0);
        AtomicInteger other = new AtomicInteger(0);
        String finalToken = rawToken;
        List<String> winningStreamUrls = new ArrayList<>();
        List<HttpClient> winningClients = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                HttpClient c = newCookieClient();
                String csrf = fetchCsrf(c);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        HttpResponse<String> r = postJson(c, csrf,
                                "/api/v1/public/shares/" + finalToken + "/download", "{}");
                        if (r.statusCode() == 200) {
                            succeeded.incrementAndGet();
                            synchronized (winningStreamUrls) {
                                winningStreamUrls.add(objectMapper.readTree(r.body()).get("downloadUrl").asString());
                                winningClients.add(c);
                            }
                        } else if (r.statusCode() == 410 && r.body().contains("SHARE_DOWNLOAD_LIMIT_REACHED")) {
                            exhausted.incrementAndGet();
                        } else {
                            other.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        other.incrementAndGet();
                    }
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, succeeded.get(), "Exactly ONE concurrent request must claim a one-time share");
        assertEquals(threads - 1, exhausted.get(), "All losing concurrent requests must get 410 exhausted");
        assertEquals(0, other.get());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT downloads_consumed FROM share_links WHERE share_link_id = ?", Integer.class, UUID.fromString(shareId)));

        // Winning client streams the actual file via single-use nonce; replaying the nonce fails 401
        HttpResponse<byte[]> streamRes = getBytes(winningClients.get(0), winningStreamUrls.get(0));
        assertEquals(200, streamRes.statusCode());
        assertArrayEquals(payload, streamRes.body());
        assertEquals(401, get(winningClients.get(0), winningStreamUrls.get(0)).statusCode());

        // Idempotency replay test on a separate maxDownloads=2 share
        String file2 = uploadTextFile(owner, "idem.txt", payload);
        JsonNode s2 = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", file2, "expiresIn", "1h", "maxDownloads", 2))).body());
        String tok2 = s2.get("shareUrl").asString();
        tok2 = tok2.substring(tok2.lastIndexOf('/') + 1);
        String share2Id = s2.get("shareLinkId").asString();

        HttpClient ic = newCookieClient();
        String icCsrf = fetchCsrf(ic);
        String idemKey = "retry-key-" + UUID.randomUUID();
        HttpResponse<String> r1 = postJsonWithIdem(ic, icCsrf, "/api/v1/public/shares/" + tok2 + "/download", "{}", idemKey);
        HttpResponse<String> r2 = postJsonWithIdem(ic, icCsrf, "/api/v1/public/shares/" + tok2 + "/download", "{}", idemKey);
        assertEquals(200, r1.statusCode());
        assertEquals(200, r2.statusCode());
        assertFalse(objectMapper.readTree(r1.body()).get("alreadyRedeemed").asBoolean());
        assertTrue(objectMapper.readTree(r2.body()).get("alreadyRedeemed").asBoolean());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT downloads_consumed FROM share_links WHERE share_link_id = ?", Integer.class, UUID.fromString(share2Id)));
    }

    @Test
    void enforcesPreviewOnlyCrossAccountIsolationLifecycleGatesRateLimitAndFilters() throws Exception {
        var owner = registerAndLogin("sec-owner-" + UUID.randomUUID() + "@obstrix.test");
        var otherUser = registerAndLogin("other-user-" + UUID.randomUUID() + "@obstrix.test");

        byte[] content = "preview-only-document".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "alpha-notes.txt", content);

        // PREVIEW_ONLY blocks both POST /download and legacy GET /{token}
        JsonNode poShare = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of(
                        "fileId", fileId, "expiresIn", "6h", "accessMode", "PREVIEW_ONLY"))).body());
        String poId = poShare.get("shareLinkId").asString();
        String poUrl = poShare.get("shareUrl").asString();
        String poToken = poUrl.substring(poUrl.lastIndexOf('/') + 1);

        HttpClient anon = newCookieClient();
        String anonCsrf = fetchCsrf(anon);
        assertEquals(200, get(anon, "/api/v1/public/shares/" + poToken + "/preview").statusCode());
        assertEquals(403, postJson(anon, anonCsrf, "/api/v1/public/shares/" + poToken + "/download", "{}").statusCode());
        assertEquals(403, get(anon, "/api/v1/public/shares/" + poToken).statusCode());

        // Cross-account owner operations denied with 404
        assertEquals(404, patchJson(otherUser.client, otherUser.csrf, "/api/v1/shares/" + poId,
                objectMapper.writeValueAsString(Map.of("accessMode", "DOWNLOAD_ONLY"))).statusCode());
        assertEquals(404, postJson(otherUser.client, otherUser.csrf,
                "/api/v1/shares/" + poId + "/regenerate", "{}").statusCode());
        assertEquals(404, delete(otherUser.client, otherUser.csrf, "/api/v1/shares/" + poId).statusCode());

        // Custom expiry beyond 30 days rejected
        assertEquals(400, postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of(
                        "fileId", fileId, "expiresAt", Instant.now().plus(Duration.ofDays(31)).toString()))).statusCode());

        // Expired share cannot be extended via PATCH (preserve chk_share_links_expiry: expires_at > created_at)
        jdbcTemplate.update("UPDATE share_links SET created_at = ?, expires_at = ? WHERE share_link_id = ?",
                Timestamp.from(Instant.now().minusSeconds(120)),
                Timestamp.from(Instant.now().minusSeconds(60)),
                UUID.fromString(poId));
        assertEquals(409, patchJson(owner.client, owner.csrf, "/api/v1/shares/" + poId,
                objectMapper.writeValueAsString(Map.of("expiresIn", "24h"))).statusCode());

        // Malware quarantine blocks active share immediately
        String file2 = uploadTextFile(owner, "beta-scan.txt", content);
        JsonNode s2 = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", file2, "expiresIn", "3d"))).body());
        String s2Url = s2.get("shareUrl").asString();
        String s2Tok = s2Url.substring(s2Url.lastIndexOf('/') + 1);
        assertEquals(200, get(anon, "/api/v1/public/shares/" + s2Tok + "/meta").statusCode());
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'INFECTED' WHERE file_id = ?", UUID.fromString(file2));
        assertEquals(410, get(anon, "/api/v1/public/shares/" + s2Tok + "/meta").statusCode());
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'PENDING_SCAN' WHERE file_id = ?", UUID.fromString(file2));
        assertEquals(410, get(anon, "/api/v1/public/shares/" + s2Tok + "/meta").statusCode());

        // Restore scan status, then verify rate limiting on wrong password attempts
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'CLEAN' WHERE file_id = ?", UUID.fromString(file2));
        String file3 = uploadTextFile(owner, "gamma-rl.txt", content);
        JsonNode s3 = objectMapper.readTree(postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of(
                        "fileId", file3, "expiresIn", "7d",
                        "password", "Strong-Pass-99!", "confirmPassword", "Strong-Pass-99!"))).body());
        String s3Tok = s3.get("shareUrl").asString();
        s3Tok = s3Tok.substring(s3Tok.lastIndexOf('/') + 1);
        int hit429 = 0;
        for (int i = 0; i < 12; i++) {
            int code = postJson(anon, anonCsrf, "/api/v1/public/shares/" + s3Tok + "/unlock",
                    objectMapper.writeValueAsString(Map.of("password", "wrong-" + i))).statusCode();
            if (code == 429) hit429++;
        }
        assertTrue(hit429 > 0, "Repeated wrong share passwords must trigger 429 rate limiting");

        // List endpoint supports status filter, search, sort, and accurate counts
        HttpResponse<String> listAll = get(owner.client, "/api/v1/shares?status=ALL&q=gamma&sort=EXPIRING_SOON");
        assertEquals(200, listAll.statusCode());
        JsonNode listJson = objectMapper.readTree(listAll.body());
        assertEquals(1, listJson.get("items").size());
        assertEquals(3L, listJson.get("counts").get("all").asLong());
        assertEquals(2L, listJson.get("counts").get("active").asLong());
        assertEquals(1L, listJson.get("counts").get("expired").asLong());
    }

    private record AuthSession(HttpClient client, String csrf) {}

    private AuthSession registerAndLogin(String email) throws Exception {
        HttpClient c = newCookieClient();
        String csrf = fetchCsrf(c);
        HttpResponse<String> reg = postJson(c, csrf, "/api/v1/auth/register",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertTrue(reg.statusCode() == 201 || reg.statusCode() == 200 || reg.statusCode() == 202,
                "Unexpected register status: " + reg.statusCode() + " body=" + reg.body());

        // Support Phase 05.2 two-step passwordless registration (establish password + verify directly in DB)
        UUID userId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM users WHERE email = ?", UUID.class, email.toLowerCase());
        jdbcTemplate.update("""
                UPDATE users
                SET email_verified = true,
                    email_verified_at = now(),
                    account_status = 'ACTIVE',
                    approval_status = 'APPROVED'
                WHERE user_id = ?
                """, userId);

        // If password wasn't established during register, check login or set Argon2 hash via existing encoder
        HttpResponse<String> loginRes = postJson(c, csrf, "/api/v1/auth/login",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertEquals(200, loginRes.statusCode(), "Login failed: " + loginRes.body());
        return new AuthSession(c, fetchCsrf(c));
    }

    private String uploadTextFile(AuthSession owner, String filename, byte[] data) throws Exception {
        String sha = sha256Hex(data);
        HttpRequest req = HttpRequest.newBuilder(uri("/api/v1/files"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", owner.csrf)
                .header("X-Content-Type", "text/plain")
                .header("X-Content-SHA256", sha)
                .POST(HttpRequest.BodyPublishers.ofByteArray(data))
                .build();
        HttpResponse<String> res = owner.client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("fileId").asString();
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
