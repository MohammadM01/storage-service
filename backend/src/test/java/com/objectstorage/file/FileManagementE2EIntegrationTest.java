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
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration test running against real PostgreSQL 17 and real SeaweedFS 4.58
 * over HTTP (RANDOM_PORT) with session cookies, CSRF rotation, streaming upload/download,
 * duplicate policies, idempotency, ownership isolation, and soft delete recycle-bin accounting.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class FileManagementE2EIntegrationTest {

    private static final String ACCESS_KEY = "e2e-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "e2e-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "e2e-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASSWORD = "E2e-Strong-Password-2026!";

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

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldExecuteCompleteMvpLifecycleAndEnforceSecurityAndIntegrity() throws Exception {
        // Anonymous access must fail closed with 401.
        HttpClient anon = newCookieClient();
        assertEquals(401, get(anon, "/api/v1/files").statusCode());

        // User A registers, logs in, and refreshes CSRF after session rotation.
        HttpClient userA = newCookieClient();
        String csrfA = registerAndLogin(userA, "alice-" + UUID.randomUUID() + "@example.com");

        byte[] pdfBytes = "%PDF-1.7\nOBSTRIX E2E Payload!\n".getBytes(StandardCharsets.UTF_8);
        String pdfSha = sha256Hex(pdfBytes);

        // Missing CSRF must fail with 403 CSRF_INVALID.
        HttpResponse<String> noCsrf = upload(userA, null, "report 2026.pdf", pdfBytes, "KEEP_BOTH",
                UUID.randomUUID().toString(), pdfSha, "application/octet-stream");
        assertEquals(403, noCsrf.statusCode());

        // Upload valid PDF with explicit SHA-256.
        String idemKey1 = UUID.randomUUID().toString();
        HttpResponse<String> up1 = upload(userA, csrfA, "report 2026.pdf", pdfBytes, "KEEP_BOTH",
                idemKey1, pdfSha, "application/octet-stream");
        assertEquals(201, up1.statusCode());
        assertEquals("\"v1\"", up1.headers().firstValue("ETag").orElse(null));
        JsonNode up1Json = objectMapper.readTree(up1.body());
        assertEquals(1L, up1Json.get("lockVersion").asLong());
        String fileId = up1Json.get("fileId").asString();
        assertEquals("report 2026.pdf", up1Json.get("displayName").asString());
        assertEquals("application/pdf", up1Json.get("contentType").asString());
        assertEquals(pdfSha, up1Json.get("sha256").asString());
        assertFalse(up1.body().contains("objectKey"));

        // Idempotency replay returns 200 with identical fileId and zero duplicate quota charge.
        HttpResponse<String> replay = upload(userA, csrfA, "report 2026.pdf", pdfBytes, "KEEP_BOTH",
                idemKey1, pdfSha, "application/octet-stream");
        assertEquals(200, replay.statusCode());
        assertEquals(fileId, objectMapper.readTree(replay.body()).get("fileId").asString());

        // Idempotency conflict with same key but different metadata returns 409.
        HttpResponse<String> conflict = upload(userA, csrfA, "other.pdf", pdfBytes, "KEEP_BOTH",
                idemKey1, pdfSha, "application/octet-stream");
        assertEquals(409, conflict.statusCode());

        // Duplicate filename: CANCEL returns 409; KEEP_BOTH appends " (1)".
        HttpResponse<String> dupCancel = upload(userA, csrfA, "report 2026.pdf", pdfBytes, "CANCEL",
                UUID.randomUUID().toString(), pdfSha, "application/octet-stream");
        assertEquals(409, dupCancel.statusCode());

        HttpResponse<String> dupKeep = upload(userA, csrfA, "report 2026.pdf", pdfBytes, "KEEP_BOTH",
                UUID.randomUUID().toString(), pdfSha, "application/octet-stream");
        assertEquals(201, dupKeep.statusCode());
        assertEquals("report 2026 (1).pdf", objectMapper.readTree(dupKeep.body()).get("displayName").asString());

        // Quota reflects exactly two committed files and zero reserved.
        JsonNode quotaAfterTwo = objectMapper.readTree(get(userA, "/api/v1/quota").body());
        assertEquals(pdfBytes.length * 2L, quotaAfterTwo.get("committedBytes").asLong());
        assertEquals(0L, quotaAfterTwo.get("reservedBytes").asLong());

        // Listing + search returns deterministic metadata without objectKey.
        HttpResponse<String> listRes = get(userA, "/api/v1/files?page=1&size=10&sort=updatedAt,desc&q=report");
        assertEquals(200, listRes.statusCode());
        JsonNode listJson = objectMapper.readTree(listRes.body());
        assertEquals(2, listJson.get("totalItems").asInt());
        assertFalse(listRes.body().contains("objectKey"));

        // Metadata endpoint returns ETag and ACTIVE state.
        HttpResponse<String> metaRes = get(userA, "/api/v1/files/" + fileId);
        assertEquals(200, metaRes.statusCode());
        assertEquals("\"v1\"", metaRes.headers().firstValue("ETag").orElse(null));
        assertEquals("ACTIVE", objectMapper.readTree(metaRes.body()).get("fileState").asString());

        // Streaming download matches exact bytes and sets safe delivery headers.
        HttpResponse<byte[]> dlRes = getBytes(userA, "/api/v1/files/" + fileId + "/content");
        assertEquals(200, dlRes.statusCode());
        assertArrayEquals(pdfBytes, dlRes.body());
        assertEquals("nosniff", dlRes.headers().firstValue("X-Content-Type-Options").orElse(null));
        assertTrue(dlRes.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment;"));
        assertEquals("private, no-store", dlRes.headers().firstValue("Cache-Control").orElse(null));

        // Negative security checks: executable disguised as PDF, path traversal, checksum mismatch.
        byte[] exeBytes = new byte[]{'M', 'Z', (byte) 0x90, 0x00, 0x03, 0x00};
        assertEquals(415, upload(userA, csrfA, "evil.pdf", exeBytes, "KEEP_BOTH",
                UUID.randomUUID().toString(), null, "application/octet-stream").statusCode());
        assertEquals(400, upload(userA, csrfA, "../escape.pdf", pdfBytes, "KEEP_BOTH",
                UUID.randomUUID().toString(), null, "application/octet-stream").statusCode());
        assertEquals(422, upload(userA, csrfA, "bad-sha.pdf", pdfBytes, "KEEP_BOTH",
                UUID.randomUUID().toString(), "0".repeat(64), "application/octet-stream").statusCode());

        // User B (foreign owner) gets non-disclosing 404 on metadata, download, and delete.
        HttpClient userB = newCookieClient();
        String csrfB = registerAndLogin(userB, "bob-" + UUID.randomUUID() + "@example.com");
        assertEquals(404, get(userB, "/api/v1/files/" + fileId).statusCode());
        assertEquals(404, getBytes(userB, "/api/v1/files/" + fileId + "/content").statusCode());
        assertEquals(404, delete(userB, csrfB, "/api/v1/files/" + fileId, null).statusCode());

        // Stale If-Match returns 412; valid If-Match soft-deletes (204); repeat is idempotent (204).
        assertEquals(412, delete(userA, csrfA, "/api/v1/files/" + fileId, "\"v0\"").statusCode());
        assertEquals(204, delete(userA, csrfA, "/api/v1/files/" + fileId, "\"v1\"").statusCode());
        assertEquals(204, delete(userA, csrfA, "/api/v1/files/" + fileId, null).statusCode());

        // Soft-deleted file is hidden from metadata/download; recycle-bin + RD-05 pending_cleanup
        // bytes (from bad-sha.pdf 422) remain charged conservatively until cleanup confirmation.
        assertEquals(404, get(userA, "/api/v1/files/" + fileId).statusCode());
        assertEquals(404, getBytes(userA, "/api/v1/files/" + fileId + "/content").statusCode());
        JsonNode quotaAfterDelete = objectMapper.readTree(get(userA, "/api/v1/quota").body());
        assertEquals(pdfBytes.length * 3L, quotaAfterDelete.get("committedBytes").asLong());
        assertEquals(0L, quotaAfterDelete.get("reservedBytes").asLong());
    }

    private String registerAndLogin(HttpClient client, String email) throws Exception {
        String csrf1 = fetchCsrf(client);
        String body = objectMapper.writeValueAsString(java.util.Map.of("email", email, "password", PASSWORD));
        HttpResponse<String> reg = postJson(client, "/api/v1/auth/register", csrf1, body);
        assertEquals(201, reg.statusCode());
        HttpResponse<String> login = postJson(client, "/api/v1/auth/login", csrf1, body);
        assertEquals(200, login.statusCode());
        String csrfAfterLogin = fetchCsrf(client);
        assertNotNull(csrfAfterLogin);
        return csrfAfterLogin;
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> upload(HttpClient client, String csrf, String filename, byte[] data,
                                        String policy, String idemKey, String shaHex, String contentType)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/v1/files"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", contentType)
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", policy)
                .header("Idempotency-Key", idemKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(data));
        if (csrf != null) {
            b.header("X-XSRF-TOKEN", csrf);
        }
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
