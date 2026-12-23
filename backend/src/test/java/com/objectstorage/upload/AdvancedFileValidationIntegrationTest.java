package com.objectstorage.upload;

import com.objectstorage.PostgresTestcontainerConfiguration;
import org.junit.jupiter.api.BeforeAll;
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

import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end regression tests confirming OBSTRIX Phase 3 advanced file validation
 * works consistently across simple, new-version, and multipart/direct upload flows,
 * keeping invalid objects hidden and preserving quota/cleanup guarantees.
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
class AdvancedFileValidationIntegrationTest {

    private static final String ACCESS_KEY = "val-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "val-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "val-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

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
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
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
    private MultipartVerificationWorker verificationWorker;

    private record ClientSession(HttpClient client, String userId, String csrfHeader, String csrfToken) {
    }

    @Test
    void simpleAndNewVersionUploadsValidateOoxmlAndImageDimensionsWithoutCorruptingExistingVersions() throws Exception {
        ClientSession s = registerAndLogin();

        // 1. Valid minimal DOCX succeeds (201) and is downloadable
        byte[] goodDocx = buildZip(Map.of(
                "[Content_Types].xml",
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8)
        ));
        HttpResponse<String> okRes = uploadSimple(s, "/api/v1/files", "report.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", goodDocx, null);
        assertEquals(201, okRes.statusCode(), okRes.body());
        JsonNode okJson = objectMapper.readTree(okRes.body());
        String fileId = okJson.get("fileId").asString();
        String etag = okRes.headers().firstValue(HttpHeaders.ETAG).orElseThrow();

        // 2. Generic ZIP disguised as DOCX is rejected (422 INVALID_ARCHIVE_STRUCTURE) and stays hidden
        byte[] fakeDocx = buildZip(Map.of("payload.txt", "not an office doc".getBytes(StandardCharsets.UTF_8)));
        HttpResponse<String> badRes = uploadSimple(s, "/api/v1/files", "fake.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", fakeDocx, null);
        assertEquals(422, badRes.statusCode(), badRes.body());
        assertEquals("INVALID_ARCHIVE_STRUCTURE", objectMapper.readTree(badRes.body()).get("errorCode").asString());

        // Only 1 active file exists (report.docx)
        HttpResponse<String> listRes = s.client().send(
                HttpRequest.newBuilder(uri("/api/v1/files")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listRes.statusCode());
        assertEquals(1, objectMapper.readTree(listRes.body()).get("items").size());

        // 3. Uploading fake DOCX as NEW VERSION of report.docx fails (422) while preserving v1 intact!
        HttpResponse<String> badVersion = uploadSimple(s, "/api/v1/files/" + fileId + "/versions", "report.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", fakeDocx, etag);
        assertEquals(422, badVersion.statusCode(), badVersion.body());
        assertEquals("INVALID_ARCHIVE_STRUCTURE", objectMapper.readTree(badVersion.body()).get("errorCode").asString());

        HttpResponse<byte[]> dlRes = s.client().send(
                HttpRequest.newBuilder(uri("/api/v1/files/" + fileId + "/content")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, dlRes.statusCode());
        assertEquals(sha256(goodDocx), sha256(dlRes.body()));

        // 4. Oversized PNG (20000x20000) is rejected upfront (422 IMAGE_DIMENSIONS_EXCEEDED)
        byte[] hugePng = buildPng(20_000, 20_000);
        HttpResponse<String> badPng = uploadSimple(s, "/api/v1/files", "bomb.png", "image/png", hugePng, null);
        assertEquals(422, badPng.statusCode(), badPng.body());
        assertEquals("IMAGE_DIMENSIONS_EXCEEDED", objectMapper.readTree(badPng.body()).get("errorCode").asString());

        // 5. Text file smuggling a NUL byte past byte 8192 is rejected before activation
        byte[] smuggledTxt = new byte[12_000];
        java.util.Arrays.fill(smuggledTxt, (byte) 'a');
        smuggledTxt[10_000] = 0x00;
        HttpResponse<String> badTxt = uploadSimple(s, "/api/v1/files", "sneaky.txt", "text/plain", smuggledTxt, null);
        assertEquals(415, badTxt.statusCode(), badTxt.body());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", objectMapper.readTree(badTxt.body()).get("errorCode").asString());

        // Active bytes reflect ONLY the single valid DOCX
        Long activeBytes = jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?::uuid", Long.class, s.userId());
        assertEquals(goodDocx.length, activeBytes);
    }

    @Test
    void multipartInitiateRejectsBadTypesAndVerificationRejectsFakeDocxWithoutActivatingOrLeakingQuota() throws Exception {
        ClientSession s = registerAndLogin();

        // Upfront rejection on disallowed extension & MIME mismatch (zero quota reserved)
        String badExtBody = """
                {"filename":"malware.exe","expectedSizeBytes":1024,"expectedSha256":"%s","contentType":"application/octet-stream","duplicatePolicy":"KEEP_BOTH"}
                """.formatted("a".repeat(64));
        HttpResponse<String> r1 = postJson(s, "/api/v1/uploads/multipart", badExtBody, UUID.randomUUID().toString());
        assertEquals(415, r1.statusCode(), r1.body());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", objectMapper.readTree(r1.body()).get("errorCode").asString());

        String badMimeBody = """
                {"filename":"photo.png","expectedSizeBytes":1024,"expectedSha256":"%s","contentType":"application/pdf","duplicatePolicy":"KEEP_BOTH"}
                """.formatted("b".repeat(64));
        HttpResponse<String> r2 = postJson(s, "/api/v1/uploads/multipart", badMimeBody, UUID.randomUUID().toString());
        assertEquals(415, r2.statusCode(), r2.body());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", objectMapper.readTree(r2.body()).get("errorCode").asString());

        Long reservedBefore = jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?::uuid", Long.class, s.userId());
        assertEquals(0L, reservedBefore);

        // Multipart upload of a generic ZIP masquerading as DOCX passes part-1 zip header,
        // then MUST be rejected by MultipartVerificationWorker before activation!
        byte[] fakeDocx = buildZip(Map.of("payload.txt", "disguised generic zip".getBytes(StandardCharsets.UTF_8)));
        String fakeSha = sha256(fakeDocx);
        String initBody = """
                {"filename":"fake-mp.docx","expectedSizeBytes":%d,"expectedSha256":"%s","contentType":"application/vnd.openxmlformats-officedocument.wordprocessingml.document","duplicatePolicy":"KEEP_BOTH","partSizeBytes":5242880}
                """.formatted(fakeDocx.length, fakeSha);
        HttpResponse<String> initRes = postJson(s, "/api/v1/uploads/multipart", initBody, UUID.randomUUID().toString());
        assertEquals(201, initRes.statusCode(), initRes.body());
        JsonNode initJson = objectMapper.readTree(initRes.body());
        UUID uploadId = UUID.fromString(initJson.get("uploadId").asString());
        String fileId = initJson.get("targetFileId").asString();

        // Upload part 1 directly via API proxy
        HttpResponse<String> partRes = s.client().send(
                HttpRequest.newBuilder(uri("/api/v1/uploads/multipart/" + uploadId + "/parts/1"))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                        .header(s.csrfHeader(), s.csrfToken())
                        .header("X-Expected-Part-Size", String.valueOf(fakeDocx.length))
                        .header("X-Part-SHA256", fakeSha)
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(fakeDocx))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, partRes.statusCode(), partRes.body());

        // Complete moves to PENDING_VERIFICATION (202)
        HttpResponse<String> completeRes = s.client().send(
                HttpRequest.newBuilder(uri("/api/v1/uploads/multipart/" + uploadId + "/complete"))
                        .header(s.csrfHeader(), s.csrfToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(202, completeRes.statusCode(), completeRes.body());

        // Trigger bounded background verification worker synchronously
        assertTrue(verificationWorker.verifySingleUpload(uploadId));

        String state = jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, uploadId);
        String errCode = jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, uploadId);
        assertEquals("FAILED", state);
        assertEquals("INVALID_ARCHIVE_STRUCTURE", errCode);

        // File must stay hidden from download & listing; quota must be held in pending_cleanup (NOT active)
        HttpResponse<byte[]> dl = s.client().send(
                HttpRequest.newBuilder(uri("/api/v1/files/" + fileId + "/content")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, dl.statusCode());

        Long active = jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?::uuid", Long.class, s.userId());
        Long pendingCleanup = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?::uuid", Long.class, s.userId());
        assertEquals(0L, active);
        assertEquals(fakeDocx.length, pendingCleanup);
    }

    private ClientSession registerAndLogin() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String email = "val-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        String pw = "StrongTest!12345";

        JsonNode csrf1 = fetchCsrf(client);
        HttpResponse<String> reg = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/register"))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .header(csrf1.get("headerName").asString(), csrf1.get("token").asString())
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, reg.statusCode(), reg.body());
        String userId = objectMapper.readTree(reg.body()).get("userId").asString();

        JsonNode csrf2 = fetchCsrf(client);
        HttpResponse<String> login = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .header(csrf2.get("headerName").asString(), csrf2.get("token").asString())
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"email\":\"" + email + "\",\"password\":\"" + pw + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());

        JsonNode csrf3 = fetchCsrf(client);
        return new ClientSession(client, userId, csrf3.get("headerName").asString(), csrf3.get("token").asString());
    }

    private JsonNode fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> r = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        return objectMapper.readTree(r.body());
    }

    private HttpResponse<String> uploadSimple(ClientSession s, String path, String filename,
                                              String contentType, byte[] data, String ifMatch) throws Exception {
        var b = HttpRequest.newBuilder(uri(path))
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(s.csrfHeader(), s.csrfToken())
                .header("X-Upload-Filename", filename)
                .header("X-Expected-File-Size", String.valueOf(data.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("X-Content-SHA256", sha256(data))
                .header("Idempotency-Key", UUID.randomUUID().toString());
        if (ifMatch != null) {
            b.header(HttpHeaders.IF_MATCH, ifMatch);
        }
        return s.client().send(b.POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(ClientSession s, String path, String json, String idemKey) throws Exception {
        return s.client().send(
                HttpRequest.newBuilder(uri(path))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .header(s.csrfHeader(), s.csrfToken())
                        .header("Idempotency-Key", idemKey)
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] buildPng(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(33);
        buf.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        buf.putInt(13);
        buf.put(new byte[]{'I', 'H', 'D', 'R'});
        buf.putInt(width);
        buf.putInt(height);
        buf.put((byte) 8);
        buf.put((byte) 6);
        buf.put(new byte[]{0, 0, 0});
        buf.putInt(0);
        return buf.array();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
