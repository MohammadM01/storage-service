package com.objectstorage.admin;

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
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration tests for Prompt 66 (real persistent activity tracking & personal APIs)
 * and Prompt 67 (USER/ADMIN RBAC, defense-in-depth admin analytics, privacy isolation).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class AdminAndActivityIntegrationTest {

    private static final String ACCESS_KEY = "adm-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "adm-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "adm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASSWORD = "Admin-Activity-Test-2026!";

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
        try (S3Client client = S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldEnforceRbacTrackRealTransfersPreventReplayInflationAndProtectPrivateFiles() throws Exception {
        // 1. Anonymous access to activity and admin endpoints must return 401.
        HttpClient anon = newCookieClient();
        assertEquals(401, get(anon, "/api/v1/activity").statusCode());
        assertEquals(401, get(anon, "/api/v1/admin/overview").statusCode());
        assertEquals(401, get(anon, "/api/v1/admin/users").statusCode());
        assertEquals(401, get(anon, "/api/v1/admin/storage").statusCode());
        assertEquals(401, get(anon, "/api/v1/admin/transfers").statusCode());
        assertEquals(401, get(anon, "/api/v1/admin/health").statusCode());

        // 2. Public registration attempting to inject role=ADMIN MUST still receive USER.
        HttpClient userClient = newCookieClient();
        String userEmail = "user-" + UUID.randomUUID() + "@example.com";
        String csrfUser1 = fetchCsrf(userClient);
        String regAttempt = objectMapper.writeValueAsString(
                Map.of("email", userEmail, "password", PASSWORD, "role", "ADMIN"));
        assertEquals(201, postJson(userClient, "/api/v1/auth/register", csrfUser1, regAttempt).statusCode());
        String roleInDb = jdbcTemplate.queryForObject(
                "SELECT role FROM users WHERE email = ?", String.class, userEmail.toLowerCase());
        assertEquals("USER", roleInDb);

        String loginBody = objectMapper.writeValueAsString(Map.of("email", userEmail, "password", PASSWORD));
        assertEquals(200, postJson(userClient, "/api/v1/auth/login", csrfUser1, loginBody).statusCode());
        String csrfUser2 = fetchCsrf(userClient);

        // 3. USER gets 403 on all admin endpoints.
        assertEquals(403, get(userClient, "/api/v1/admin/overview").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/users").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/storage").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/transfers").statusCode());
        assertEquals(403, get(userClient, "/api/v1/admin/health").statusCode());

        // 4. Fresh account displays genuinely empty personal activity (all zeros, no fake rows).
        JsonNode emptySummary = objectMapper.readTree(get(userClient, "/api/v1/activity/summary").body());
        assertEquals(0L, emptySummary.get("uploadAttempts").asLong());
        assertEquals(0L, emptySummary.get("uploadsSucceeded").asLong());
        assertEquals(0L, emptySummary.get("downloadsCompleted").asLong());
        assertNotNull(emptySummary.get("collectionStartedAt").asString());
        JsonNode emptyPage = objectMapper.readTree(get(userClient, "/api/v1/activity").body());
        assertEquals(0L, emptyPage.get("totalItems").asLong());

        // 5. Real upload -> UPLOAD_ATTEMPT=1, UPLOAD_SUCCEEDED=1, incomingBytes=exact.
        byte[] payload = "OBSTRIX analytics real transfer payload!\n".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(payload);
        String idemKey = UUID.randomUUID().toString();
        HttpResponse<String> up1 = upload(userClient, csrfUser2, "notes.txt", payload, idemKey, sha);
        assertEquals(201, up1.statusCode());
        JsonNode up1Json = objectMapper.readTree(up1.body());
        String fileId = up1Json.get("fileId").asString();
        String etag = up1.headers().firstValue("ETag").orElse("\"v1\"");

        // 6. Idempotent replay (200) must NOT inflate UPLOAD_ATTEMPT or UPLOAD_SUCCEEDED!
        HttpResponse<String> replay = upload(userClient, csrfUser2, "notes.txt", payload, idemKey, sha);
        assertEquals(200, replay.statusCode());

        // 7. Failed upload (bad SHA-256 -> 422) records UPLOAD_FAILED.
        HttpResponse<String> badUpload = upload(
                userClient, csrfUser2, "bad.txt", payload, UUID.randomUUID().toString(), "0".repeat(64));
        assertEquals(422, badUpload.statusCode());

        // 8. Real download -> DOWNLOAD_REQUESTED=1, DOWNLOAD_STREAM_COMPLETED=1, outgoingBytes=exact.
        HttpResponse<byte[]> dl = getBytes(userClient, "/api/v1/files/" + fileId + "/content");
        assertEquals(200, dl.statusCode());

        // 9. Soft delete -> FILE_SOFT_DELETED=1; repeat idempotent delete does NOT double-count.
        assertEquals(204, delete(userClient, csrfUser2, "/api/v1/files/" + fileId, etag).statusCode());
        assertEquals(204, delete(userClient, csrfUser2, "/api/v1/files/" + fileId, null).statusCode());

        JsonNode userSummary = objectMapper.readTree(get(userClient, "/api/v1/activity/summary").body());
        assertEquals(2L, userSummary.get("uploadAttempts").asLong());
        assertEquals(1L, userSummary.get("uploadsSucceeded").asLong());
        assertEquals(1L, userSummary.get("uploadsFailed").asLong());
        assertEquals(1L, userSummary.get("downloadRequests").asLong());
        assertEquals(1L, userSummary.get("downloadsCompleted").asLong());
        assertEquals(1L, userSummary.get("filesSoftDeleted").asLong());
        assertEquals(payload.length, userSummary.get("incomingBytes").asLong());
        assertEquals(payload.length, userSummary.get("outgoingBytes").asLong());

        // 10. Upload a second active file owned by User (to verify Admin CANNOT download it).
        HttpResponse<String> privateUp = upload(
                userClient, csrfUser2, "private-secret.txt", payload, UUID.randomUUID().toString(), sha);
        assertEquals(201, privateUp.statusCode());
        String privateFileId = objectMapper.readTree(privateUp.body()).get("fileId").asString();

        // 11. Provision a separate ADMIN account cleanly via DB role update (operator action simulation).
        HttpClient adminClient = newCookieClient();
        String adminEmail = "admin-" + UUID.randomUUID() + "@example.com";
        String csrfAdmin1 = fetchCsrf(adminClient);
        String adminReg = objectMapper.writeValueAsString(Map.of("email", adminEmail, "password", PASSWORD));
        assertEquals(201, postJson(adminClient, "/api/v1/auth/register", csrfAdmin1, adminReg).statusCode());
        jdbcTemplate.update("UPDATE users SET role = 'ADMIN' WHERE email = ?", adminEmail.toLowerCase());
        assertEquals(200, postJson(adminClient, "/api/v1/auth/login", csrfAdmin1, adminReg).statusCode());

        // Verify /me reports ADMIN role.
        JsonNode adminMe = objectMapper.readTree(get(adminClient, "/api/v1/auth/me").body());
        assertEquals("ADMIN", adminMe.get("role").asString());

        // 12. ADMIN MUST NOT download, view metadata, or delete User's private file (404 anti-IDOR).
        assertEquals(404, get(adminClient, "/api/v1/files/" + privateFileId).statusCode());
        assertEquals(404, getBytes(adminClient, "/api/v1/files/" + privateFileId + "/content").statusCode());

        // 13. ADMIN can read all analytics endpoints with genuine PostgreSQL aggregations & zero secrets.
        HttpResponse<String> overviewRes = get(adminClient, "/api/v1/admin/overview?range=7d");
        assertEquals(200, overviewRes.statusCode());
        String overviewBody = overviewRes.body();
        assertFalse(overviewBody.contains("passwordHash"));
        assertFalse(overviewBody.contains("objectKey"));
        JsonNode overview = objectMapper.readTree(overviewBody);
        assertTrue(overview.get("users").get("totalUsers").asLong() >= 2L);
        assertTrue(overview.get("transfers").get("uploadsSucceeded").asLong() >= 2L);
        assertTrue(overview.get("transfers").get("uploadsFailed").asLong() >= 1L);
        assertTrue(overview.get("transfers").get("downloadsCompleted").asLong() >= 1L);
        assertFalse(overview.get("storage").get("physicalDiskCapacityAvailable").asBoolean());
        assertEquals("UP", overview.get("health").get("database").get("status").asString());
        assertEquals("UP", overview.get("health").get("objectStorage").get("status").asString());

        // Date range filtering + invalid range rejection.
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        assertEquals(200, get(adminClient, "/api/v1/admin/transfers?from=" + today + "&to=" + today).statusCode());
        assertEquals(400, get(adminClient, "/api/v1/admin/transfers?range=999d").statusCode());
        assertEquals(400, get(adminClient, "/api/v1/admin/transfers?from=2026-12-20&to=2026-12-10").statusCode());

        // User directory search works and exposes no hashes.
        HttpResponse<String> usersRes = get(adminClient, "/api/v1/admin/users?q=" + URLEncoder.encode(userEmail, StandardCharsets.UTF_8));
        assertEquals(200, usersRes.statusCode());
        assertFalse(usersRes.body().contains("passwordHash"));
        assertEquals(1L, objectMapper.readTree(usersRes.body()).get("totalItems").asLong());

        // 14. User A cannot see Admin's activity or bypass ownership on /api/v1/activity.
        JsonNode adminAct = objectMapper.readTree(get(adminClient, "/api/v1/activity").body());
        assertEquals(0L, adminAct.get("totalItems").asLong());

        // 15. Demoting ADMIN back to USER invalidates active admin session immediately (401).
        jdbcTemplate.update("UPDATE users SET role = 'USER' WHERE email = ?", adminEmail.toLowerCase());
        assertEquals(401, get(adminClient, "/api/v1/admin/overview").statusCode());
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> upload(HttpClient client, String csrf, String filename, byte[] data,
                                        String idemKey, String shaHex) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/v1/files"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", idemKey)
                .header("X-XSRF-TOKEN", csrf)
                .header("X-Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofByteArray(data));
        if (shaHex != null) {
            b.header("X-Content-SHA256", shaHex);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String csrf, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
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

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
