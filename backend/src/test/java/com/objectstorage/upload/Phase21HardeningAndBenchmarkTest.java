package com.objectstorage.upload;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.maintenance.CloudMaintenanceService;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanOutcome;
import com.objectstorage.scanning.ScanResult;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 21.1 verification & benchmark suite (disposable PostgreSQL 17 + SeaweedFS 4.58):
 * - Confirms {@link CloudMaintenanceService#runAll()} recovers stuck PENDING_SCAN jobs cleanly
 *   and concurrent maintenance + scan invocations cannot double-activate a version.
 * - Proves single-pass {@link VerifiedObjectSpool} reduces remote object GETs from 3 -> 1
 *   (DOCX/PNG) and 2 -> 1 (PDF/10 MB text fixture) with zero leaked temp files.
 * - Records actual localhost timings, storage GET counts, and JVM heap measurements.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "spring.session.jdbc.cleanup-cron=-",
        "app.cleanup.enabled=false",
        "app.multipart.worker-enabled=false",
        "malware.scan.enabled=true",
        "malware.scan.worker-enabled=false",
        "malware.scan.max-attempts=3",
        "malware.scan.base-backoff-seconds=1"
})
class Phase21HardeningAndBenchmarkTest {

    private static final String ACCESS_KEY = "p21-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "p21-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "p21-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Phase21-Test-User-2026!";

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

    @MockitoBean
    private MalwareScanner malwareScanner;

    @MockitoSpyBean
    private ObjectStoragePort objectStoragePort;

    @LocalServerPort
    private int port;

    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private CloudMaintenanceService maintenanceService;
    @Autowired private MultipartVerificationWorker verificationWorker;
    @Autowired private MalwareScanWorker scanWorker;
    @Autowired private VerifiedObjectSpool spool;

    private final AtomicInteger getObjectCalls = new AtomicInteger();

    @BeforeEach
    void resetMocks() {
        reset(malwareScanner);
        getObjectCalls.set(0);
        when(malwareScanner.checkHealth()).thenReturn(new ScannerHealth(
                "UP", "Mock ClamAV ready", 1L, "ClamAV 1.5.5", "28220", Instant.now(), 1L, true));
        doAnswer(inv -> {
            getObjectCalls.incrementAndGet();
            return inv.callRealMethod();
        }).when(objectStoragePort).getObject(anyString());
    }

    @Test
    void maintenanceRecoversPendingScansAndPreventsDuplicateActivationUnderConcurrency() throws Exception {
        var user = seedAndLogin("p21-maint-" + shortId() + "@obstrix.test");
        byte[] payload = "Harmless payload awaiting maintenance recovery\n".getBytes(StandardCharsets.UTF_8);

        // First scan hits temporary outage -> remains PENDING_SCAN (inaccessible!)
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.failure(ScanOutcome.SCANNER_UNAVAILABLE, "SCANNER_UNAVAILABLE", null, null, 0L, 1L));

        HttpRequest upReq = HttpRequest.newBuilder(uri("/api/v1/files"))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", "maint-recover.txt")
                .header("X-Expected-File-Size", String.valueOf(payload.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<String> up = user.client.send(upReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, up.statusCode(), up.body());
        UUID fileId = UUID.fromString(objectMapper.readTree(up.body()).get("fileId").asString());
        UUID versionId = UUID.fromString(objectMapper.readTree(up.body()).get("versionId").asString());

        assertTrue(scanWorker.scanSingleVersion(versionId));
        assertEquals("PENDING_SCAN", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, versionId));
        assertEquals(404, get(user, "/api/v1/files/" + fileId + "/content").statusCode());

        // Make retry job due and simulate ClamAV recovering to CLEAN.
        jdbcTemplate.update("UPDATE background_jobs SET next_run_at = ? WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Timestamp.from(Instant.now().minusSeconds(5)), versionId);
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), payload.length, 3L));

        // Race CloudMaintenanceService.runAll() against direct scanSingleVersion!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            Future<CloudMaintenanceService.MaintenanceReport> f1 = pool.submit(() -> {
                gate.await();
                return maintenanceService.runAll();
            });
            Future<Boolean> f2 = pool.submit(() -> {
                gate.await();
                return scanWorker.scanSingleVersion(versionId);
            });
            gate.countDown();
            var report = f1.get();
            assertNotNull(report.malwareScans());
            f2.get();
        } finally {
            pool.shutdownNow();
        }

        // Exactly ONE active version, CLEAN, quota charged EXACTLY ONCE!
        assertEquals("CLEAN", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, versionId));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, fileId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                Integer.class, fileId));
        assertEquals(payload.length, jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
    }

    @Test
    void singlePassSpoolReducesRemoteGetsToOneAcrossPngPdfDocxAndTenMbFixture() throws Exception {
        var user = seedAndLogin("p21-bench-" + shortId() + "@obstrix.test");
        when(malwareScanner.scan(any(InputStream.class), anyLong())).thenReturn(
                ScanResult.clean("ClamAV 1.5.5/28220", Instant.now(), 1L, 2L));

        byte[] png = minimalPngBytes();
        byte[] pdf = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        byte[] docx = minimalDocxBytes();
        byte[] tenMb = "0123456789ABCDEF".repeat(655_360).getBytes(StandardCharsets.US_ASCII); // exactly 10,485,760 bytes (10 MiB)

        record Case(String name, String mime, byte[] data) {}
        List<Case> cases = List.of(
                new Case("sample.png", "image/png", png),
                new Case("sample.pdf", "application/pdf", pdf),
                new Case("sample.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", docx),
                new Case("bench-10mb.txt", "text/plain", tenMb)
        );

        for (Case c : cases) {
            getObjectCalls.set(0);
            String sha = sha256Hex(c.data);
            long tInit0 = System.nanoTime();
            HttpResponse<String> init = postJsonWithIdem(user, "/api/v1/uploads/multipart", Map.of(
                    "filename", c.name,
                    "expectedSizeBytes", c.data.length,
                    "expectedSha256", sha,
                    "contentType", c.mime,
                    "duplicatePolicy", "KEEP_BOTH"));
            assertEquals(201, init.statusCode(), init.body());
            long initMs = (System.nanoTime() - tInit0) / 1_000_000L;
            UUID uploadId = UUID.fromString(objectMapper.readTree(init.body()).get("uploadId").asString());

            // Upload parts (8 MiB max default part size -> 10 MiB splits cleanly into 2 parts)
            int partSize = objectMapper.readTree(init.body()).get("partSizeBytes").asInt();
            int partNo = 1;
            for (int off = 0; off < c.data.length; off += partSize) {
                int len = Math.min(partSize, c.data.length - off);
                byte[] chunk = new byte[len];
                System.arraycopy(c.data, off, chunk, 0, len);
                HttpResponse<String> pr = putBytes(user,
                        "/api/v1/uploads/multipart/" + uploadId + "/parts/" + partNo,
                        chunk, sha256Hex(chunk));
                assertEquals(200, pr.statusCode(), pr.body());
                partNo++;
            }

            long tComp0 = System.nanoTime();
            HttpResponse<String> comp = postJson(user, "/api/v1/uploads/multipart/" + uploadId + "/complete", Map.of());
            assertTrue(comp.statusCode() == 200 || comp.statusCode() == 202, comp.body());
            assertTrue(verificationWorker.verifySingleUpload(uploadId));
            long verifyAndScanMs = (System.nanoTime() - tComp0) / 1_000_000L;
            int gets = getObjectCalls.get();

            String state = jdbcTemplate.queryForObject(
                    "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, uploadId);
            assertEquals("COMPLETED", state, "Expected COMPLETED after single-pass verify+scan for " + c.name);
            assertEquals(1, gets, "Expected strictly 1 remote getObject() for " + c.name + " (was 2-3 before Phase 21.1!)");
            assertEquals(0L, spool.activeBytes(), "No leaked spool reservation bytes after " + c.name);

            long heapUsedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
            System.out.printf("BENCH file=%s size=%d initMs=%d verifyScanMs=%d remoteGets=%d bytesRead=%d heapUsedMb=%d%n",
                    c.name, c.data.length, initMs, verifyAndScanMs, gets, (long) c.data.length * gets, heapUsedMb);
        }
    }

    @Test
    void spoolRejectsMismatchedIdentityAndDeletesTempFileOnClose() throws Exception {
        Path tmpDir = Files.createTempDirectory("obstrix-spool-test-");
        try {
            VerifiedObjectSpool localSpool = new VerifiedObjectSpool(1024, 1024, tmpDir);
            UUID v1 = UUID.randomUUID();
            Path created;
            try (var handle = localSpool.tryAllocate(10, v1, "objects/u/f/v1")) {
                assertNotNull(handle);
                created = handle.path();
                Files.writeString(created, "0123456789");
                handle.markVerified("abc123", 10);
                assertTrue(handle.matchesIdentity(v1, "objects/u/f/v1", 10, "abc123"));
                assertFalse(handle.matchesIdentity(UUID.randomUUID(), "objects/u/f/v1", 10, "abc123"));
                assertFalse(handle.matchesIdentity(v1, "objects/u/f/other", 10, "abc123"));
                assertFalse(handle.matchesIdentity(v1, "objects/u/f/v1", 10, "wrongsha"));
                // Exceeding global cap cleanly returns null (caller streams instead)
                assertEquals(null, localSpool.tryAllocate(1024, v1, "objects/u/f/v2"));
            }
            assertFalse(Files.exists(created), "Temp spool file must be deleted on close()");
            assertEquals(0L, localSpool.activeBytes());
        } finally {
            Files.deleteIfExists(tmpDir);
        }
    }

    // --- Helpers ---

    private record SessionClient(UUID userId, String email, HttpClient client, String csrf) {}

    private SessionClient seedAndLogin(String email) throws Exception {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, approval_status, account_status,
                                   email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'USER', 'APPROVED', 'ACTIVE', TRUE, now(), now(), now())
                """, userId, email, passwordEncoder.encode(USER_PASSWORD));
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes,
                                            recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1073741824, 0, 0, 0, 0, 0, now())
                """, userId);
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginRes = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loginRes.statusCode());
        return new SessionClient(userId, email, client, fetchCsrf(client));
    }

    private HttpResponse<String> postJsonWithIdem(SessionClient u, String path, Object body) throws Exception {
        return u.client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", u.csrf)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(SessionClient u, String path, Object body) throws Exception {
        return u.client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", u.csrf)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putBytes(SessionClient u, String path, byte[] body, String shaHex) throws Exception {
        return u.client.send(HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", u.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Expected-Part-Size", String.valueOf(body.length))
                .header("X-Part-SHA256", shaHex)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(SessionClient u, String path) throws Exception {
        return u.client.send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }

    private static byte[] minimalPngBytes() {
        // Valid 1x1 transparent PNG
        return HexFormat.of().parseHex(
                "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
                        + "0000000d49444154789c6360000000020001e221bc330000000049454e44ae426082");
    }

    private static byte[] minimalDocxBytes() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write(("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Override PartName=\"/word/document.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("_rels/.rels"));
            zos.write(("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" "
                    + "Target=\"word/document.xml\"/></Relationships>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body/></w:document>"
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String shortId() { return UUID.randomUUID().toString().substring(0, 8); }
}
