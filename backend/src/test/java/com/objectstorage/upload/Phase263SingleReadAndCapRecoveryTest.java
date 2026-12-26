package com.objectstorage.upload;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.maintenance.CloudMaintenanceService;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanOutcome;
import com.objectstorage.scanning.ScanResult;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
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
import java.time.ZoneOffset;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 26.3 verification suite (disposable PostgreSQL 17 + SeaweedFS 4.58):
 * - Single-download pipeline for MP4/PDF with remote ephemeral scanners (8 KiB range sniff only).
 * - Full Java deep validation retained for DOCX, PNG, and TXT/CSV.
 * - Immediate rejection & cleanup for spoofed header, SHA-256 mismatch, and malware detection.
 * - Provider cap exhaustion (STORAGE_CAP_EXCEEDED) preserves object in quarantine, preserves
 *   ordinary retry budget, schedules next_run_at after 00:05 UTC, blocks poll bypass, recovers
 *   cleanly via maintenance without duplicate activation, and expires cleanly past 48h retention.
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
        "malware.scan.base-backoff-seconds=1",
        "app.maintenance.cron-secret=phase264-test-cron-secret"
})
class Phase263SingleReadAndCapRecoveryTest {

    private static final String ACCESS_KEY = "p263-ak-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "p263-sk-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "p263-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Phase263-Test-User-2026!";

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
    @Autowired private MultipartVerificationWorker verificationWorker;
    @Autowired private MalwareScanWorker scanWorker;
    @Autowired private ObjectCleanupWorker cleanupWorker;
    @Autowired private CloudMaintenanceService maintenanceService;

    private final AtomicInteger fullGetCalls = new AtomicInteger();
    private final AtomicInteger rangeGetCalls = new AtomicInteger();

    @BeforeEach
    void resetMocks() {
        reset(malwareScanner);
        reset(objectStoragePort);
        fullGetCalls.set(0);
        rangeGetCalls.set(0);
        when(malwareScanner.usesRemoteObjectScan()).thenReturn(true);
        when(malwareScanner.checkHealth()).thenReturn(new ScannerHealth(
                "UP", "Mock remote scanner ready", 1L, "ClamAV 1.4.7", "28222", Instant.now(), 1L, true));
        doAnswer(inv -> {
            fullGetCalls.incrementAndGet();
            return inv.callRealMethod();
        }).when(objectStoragePort).getObject(anyString());
        doAnswer(inv -> {
            rangeGetCalls.incrementAndGet();
            return inv.callRealMethod();
        }).when(objectStoragePort).getObjectRange(anyString(), anyLong(), anyLong());
    }

    @Test
    void mp4AndPdfUseSingleRemoteDownloadWhileDocxPngAndTxtRetainFullValidation() throws Exception {
        var user = seedAndLogin("p263-single-" + shortId() + "@obstrix.test");
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.clean("ClamAV 1.4.7/28222", Instant.now(), 100L, 5L));

        byte[] mp4 = minimalMp4Bytes(64 * 1024);
        byte[] pdf = ("%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n" + " ".repeat(16 * 1024))
                .getBytes(StandardCharsets.US_ASCII);
        byte[] docx = minimalDocxBytes();
        byte[] png = minimalPngBytes();
        byte[] txt = "Plain text requiring full NUL-byte validation.\n".getBytes(StandardCharsets.UTF_8);

        for (var c : List.of(
                new Fixture("lecture.mp4", "video/mp4", mp4, true),
                new Fixture("notes.pdf", "application/pdf", pdf, true),
                new Fixture("spec.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", docx, false),
                new Fixture("img.png", "image/png", png, false),
                new Fixture("readme.txt", "text/plain", txt, false))) {
            fullGetCalls.set(0);
            rangeGetCalls.set(0);
            var up = uploadMultipartAndComplete(user, c.name, c.mime, c.data);
            assertTrue(verificationWorker.verifySingleUpload(up.uploadId));

            String state = jdbcTemplate.queryForObject(
                    "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId);
            assertEquals("COMPLETED", state, "Expected COMPLETED for " + c.name);
            if (c.expectRangeOnly) {
                assertEquals(1, rangeGetCalls.get(), "Expected exactly 1 header range GET for " + c.name);
                assertEquals(0, fullGetCalls.get(), "Expected 0 full getObject() calls for " + c.name);
            } else {
                assertEquals(0, rangeGetCalls.get(), "Expected 0 range GETs for deep-validated " + c.name);
                assertTrue(fullGetCalls.get() >= 1, "Expected full getObject() for deep-validated " + c.name);
            }
        }
    }

    @Test
    void spoofedExecutableHeaderRejectedBeforePendingScan() throws Exception {
        var user = seedAndLogin("p263-spoof-" + shortId() + "@obstrix.test");
        // Upload a valid MP4 first (proxy part upload rejects MZ upfront), then overwrite the
        // assembled object in storage to simulate a direct-to-B2 spoofed executable payload.
        byte[] validMp4 = minimalMp4Bytes(1024);
        var up = uploadMultipartAndComplete(user, "trojan.mp4", "video/mp4", validMp4);
        String objectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId);
        byte[] fakeMp4 = new byte[1024];
        fakeMp4[0] = 'M';
        fakeMp4[1] = 'Z';
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            s3.putObject(
                    software.amazon.awssdk.services.s3.model.PutObjectRequest.builder()
                            .bucket(BUCKET)
                            .key(objectKey)
                            .contentType("video/mp4")
                            .build(),
                    software.amazon.awssdk.core.sync.RequestBody.fromBytes(fakeMp4));
        }
        fullGetCalls.set(0);
        rangeGetCalls.set(0);

        assertTrue(verificationWorker.verifySingleUpload(up.uploadId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals("UNSUPPORTED_MEDIA_TYPE", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM background_jobs WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Integer.class, up.versionId));
        assertEquals(0, fullGetCalls.get());
        assertEquals(1, rangeGetCalls.get());

        cleanupWorker.runCleanupBatch();
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
    }

    @Test
    void remoteSha256MismatchAndMalwareRejectedImmediatelyAndQuotaReleasedOnce() throws Exception {
        var user = seedAndLogin("p263-rej-" + shortId() + "@obstrix.test");
        byte[] mp4 = minimalMp4Bytes(16 * 1024);

        // 1. Remote SHA-256 mismatch -> permanent rejection on attempt 1 (zero retries).
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.failure(ScanOutcome.INCONCLUSIVE_RESULT, "SHA256_MISMATCH",
                        "ClamAV 1.4.7/28222", Instant.now(), mp4.length, 5L));
        var shaMismatch = uploadMultipartAndComplete(user, "corrupt.mp4", "video/mp4", mp4);
        assertTrue(verificationWorker.verifySingleUpload(shaMismatch.uploadId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, shaMismatch.uploadId));
        assertEquals("SHA256_MISMATCH", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, shaMismatch.uploadId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT attempts FROM background_jobs WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Integer.class, shaMismatch.versionId));

        // 2. Malware detected -> permanent rejection + quarantine cleanup.
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.infected("Eicar-Test-Signature", "ClamAV 1.4.7/28222",
                        Instant.now(), mp4.length, 5L));
        var infected = uploadMultipartAndComplete(user, "infected.mp4", "video/mp4", mp4);
        assertTrue(verificationWorker.verifySingleUpload(infected.uploadId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, infected.uploadId));
        assertEquals("MALWARE_DETECTED", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, infected.uploadId));
        assertEquals("INFECTED", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, infected.versionId));

        cleanupWorker.runCleanupBatch();
        cleanupWorker.runCleanupBatch();
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
    }

    @Test
    void storageCapDuringVerificationPreservesObjectAndRetryBudgetThenRecoversAfterReset() throws Exception {
        var user = seedAndLogin("p263-cap-" + shortId() + "@obstrix.test");
        byte[] mp4 = minimalMp4Bytes(32 * 1024);
        var up = uploadMultipartAndComplete(user, "cap-paused.mp4", "video/mp4", mp4);

        // Simulate Backblaze B2 daily download cap exhaustion on range GET.
        doReturn(StorageResult.failure(
                StorageOutcome.TRANSIENT_FAILURE, 403, "STORAGE_CAP_EXCEEDED",
                "Storage provider daily download bandwidth or transaction cap exceeded"))
                .when(objectStoragePort).getObjectRange(anyString(), anyLong(), anyLong());

        Instant beforeDefer = Instant.now();
        assertTrue(verificationWorker.verifySingleUpload(up.uploadId));

        // Object preserved in quarantine, retry budget preserved (attempts == 0), error code preserved.
        assertEquals("PENDING_VERIFICATION", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals("STORAGE_CAP_EXCEEDED", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT version_state FROM file_versions WHERE version_id = ?", String.class, up.versionId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT attempts FROM background_jobs WHERE target_id = ? AND job_type = 'UPLOAD_VERIFICATION'",
                Integer.class, up.uploadId));
        assertEquals(mp4.length, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));

        Timestamp nextRunTs = jdbcTemplate.queryForObject(
                "SELECT next_run_at FROM background_jobs WHERE target_id = ? AND job_type = 'UPLOAD_VERIFICATION'",
                Timestamp.class, up.uploadId);
        Instant expectedMinNextRun = beforeDefer.atZone(ZoneOffset.UTC).toLocalDate()
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).plusMinutes(5).toInstant();
        assertFalse(nextRunTs.toInstant().isBefore(expectedMinNextRun),
                "Expected next_run_at >= " + expectedMinNextRun + " but was " + nextRunTs.toInstant());

        // File must NOT be accessible while paused.
        assertEquals(404, get(user, "/api/v1/files/" + up.fileId + "/content").statusCode());

        // Repeated browser polling MUST NOT bypass backoff!
        rangeGetCalls.set(0);
        assertFalse(verificationWorker.verifySingleUpload(up.uploadId));
        assertEquals(0, rangeGetCalls.get(), "Polling before next_run_at must not hit storage provider");

        // Cap resets -> make job due & restore real SeaweedFS read + clean remote scan.
        doAnswer(inv -> {
            rangeGetCalls.incrementAndGet();
            return inv.callRealMethod();
        }).when(objectStoragePort).getObjectRange(anyString(), anyLong(), anyLong());
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.clean("ClamAV 1.4.7/28222", Instant.now(), mp4.length, 4L));
        jdbcTemplate.update(
                "UPDATE background_jobs SET next_run_at = ? WHERE target_id = ? AND job_type = 'UPLOAD_VERIFICATION'",
                Timestamp.from(Instant.now().minusSeconds(5)), up.uploadId);

        // Race maintenance runAll() against direct verifySingleUpload -> zero duplicate activation!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            Future<CloudMaintenanceService.MaintenanceReport> f1 = pool.submit(() -> {
                gate.await();
                return maintenanceService.runAll();
            });
            Future<Boolean> f2 = pool.submit(() -> {
                gate.await();
                return verificationWorker.verifySingleUpload(up.uploadId);
            });
            gate.countDown();
            f1.get();
            f2.get();
        } finally {
            pool.shutdownNow();
        }

        // Complete scan if maintenance claimed verify without inline scan handoff.
        scanWorker.runScanBatch();

        assertEquals("COMPLETED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, up.fileId));
        assertEquals("CLEAN", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, up.versionId));
        assertEquals(mp4.length, jdbcTemplate.queryForObject(
                "SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'",
                Integer.class, up.fileId));
    }

    @Test
    void storageCapDuringRemoteScanDefersWithoutConsumingAttemptsAndExpiresAfter48Hours() throws Exception {
        var user = seedAndLogin("p263-scancap-" + shortId() + "@obstrix.test");
        byte[] mp4 = minimalMp4Bytes(16 * 1024);

        // 1. Cap hits during remote malware scan -> deferred in PENDING_SCAN with attempts preserved.
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.failure(ScanOutcome.SCANNER_UNAVAILABLE, "STORAGE_CAP_EXCEEDED",
                        "ClamAV 1.4.7/28222", Instant.now(), 0L, 5L));
        var deferred = uploadMultipartAndComplete(user, "scan-cap.mp4", "video/mp4", mp4);
        assertTrue(verificationWorker.verifySingleUpload(deferred.uploadId));
        assertEquals("PENDING_SCAN", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, deferred.uploadId));
        assertEquals("STORAGE_CAP_EXCEEDED", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, deferred.uploadId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT attempts FROM background_jobs WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Integer.class, deferred.versionId));

        // 2. Cap persisting past 48h retention -> cleanly fails and schedules cleanup.
        jdbcTemplate.update("UPDATE upload_sessions SET created_at = ? WHERE upload_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofHours(49))), deferred.uploadId);
        jdbcTemplate.update(
                "UPDATE background_jobs SET next_run_at = ? WHERE target_id = ? AND job_type = 'MALWARE_SCAN'",
                Timestamp.from(Instant.now().minusSeconds(5)), deferred.versionId);
        assertTrue(scanWorker.scanSingleVersion(deferred.versionId));
        assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, deferred.uploadId));
        assertEquals("STORAGE_CAP_EXCEEDED", jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM upload_sessions WHERE upload_id = ?", String.class, deferred.uploadId));

        cleanupWorker.runCleanupBatch();
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, user.userId));
    }

    @Test
    void pausedCapUploadSurvivesPast24hAndLogoutAndRecoversViaMaintenanceCronEndpoint() throws Exception {
        var user = seedAndLogin("p264-cron-" + shortId() + "@obstrix.test");
        byte[] mp4 = minimalMp4Bytes(16 * 1024);
        var up = uploadMultipartAndComplete(user, "cron-recover.mp4", "video/mp4", mp4);

        // Defer due to storage cap.
        doReturn(StorageResult.failure(
                StorageOutcome.TRANSIENT_FAILURE, 403, "STORAGE_CAP_EXCEEDED",
                "Storage provider daily download bandwidth or transaction cap exceeded"))
                .when(objectStoragePort).getObjectRange(anyString(), anyLong(), anyLong());
        assertTrue(verificationWorker.verifySingleUpload(up.uploadId));

        // Simulate > 24h elapsed since session creation (within 48h retention window).
        jdbcTemplate.update(
                "UPDATE upload_sessions SET created_at = ?, last_activity_at = ?, expires_at = ? WHERE upload_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofHours(26))),
                Timestamp.from(Instant.now().minus(Duration.ofHours(26))),
                Timestamp.from(Instant.now().minus(Duration.ofHours(2))),
                up.uploadId);

        // Daily maintenance expiry sweep MUST NOT expire PENDING_VERIFICATION paused uploads.
        var expiry = maintenanceService.runAll().multipartExpiry();
        assertEquals(0, expiry.expiredTransitioned(), "Paused PENDING_VERIFICATION upload must not be expired");

        // Logout & fresh login (simulates browser closure, logout, and backend restart).
        HttpResponse<String> logoutRes = user.client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/logout"))
                        .header("X-XSRF-TOKEN", user.csrf)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(logoutRes.statusCode() == 200 || logoutRes.statusCode() == 204);

        HttpClient freshClient = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String freshCsrf = fetchCsrf(freshClient);
        HttpResponse<String> loginRes = freshClient.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", freshCsrf)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(Map.of("email", user.email, "password", USER_PASSWORD))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loginRes.statusCode());

        // Still visible in GET /api/v1/uploads/multipart with STORAGE_CAP_EXCEEDED!
        HttpResponse<String> listRes = freshClient.send(
                HttpRequest.newBuilder(uri("/api/v1/uploads/multipart")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listRes.statusCode());
        var listJson = objectMapper.readTree(listRes.body());
        boolean foundPaused = false;
        for (var n : listJson) {
            if (up.uploadId.toString().equals(n.get("uploadId").asString())
                    && "PENDING_VERIFICATION".equals(n.get("sessionState").asString())
                    && "STORAGE_CAP_EXCEEDED".equals(n.get("errorCode").asString())) {
                foundPaused = true;
            }
        }
        assertTrue(foundPaused, "Paused cap upload must remain visible past 24h and across logout: " + listRes.body());

        // Unauthorized cron call rejected with 401.
        HttpResponse<String> unauthCron = freshClient.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthCron.statusCode());

        // Provider cap resets -> authorized Vercel Cron GET /api/internal/maintenance recovers cleanly!
        doAnswer(inv -> {
            rangeGetCalls.incrementAndGet();
            return inv.callRealMethod();
        }).when(objectStoragePort).getObjectRange(anyString(), anyLong(), anyLong());
        when(malwareScanner.scanObject(anyString(), anyLong(), anyString(), any()))
                .thenReturn(ScanResult.clean("ClamAV 1.4.7/28222", Instant.now(), mp4.length, 4L));
        jdbcTemplate.update(
                "UPDATE background_jobs SET next_run_at = ? WHERE target_id = ? AND job_type = 'UPLOAD_VERIFICATION'",
                Timestamp.from(Instant.now().minusSeconds(5)), up.uploadId);

        HttpResponse<String> cronRes = freshClient.send(
                HttpRequest.newBuilder(uri("/api/internal/maintenance"))
                        .header("Authorization", "Bearer phase264-test-cron-secret")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, cronRes.statusCode(), cronRes.body());
        assertEquals("COMPLETED", jdbcTemplate.queryForObject(
                "SELECT session_state FROM upload_sessions WHERE upload_id = ?", String.class, up.uploadId));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, up.fileId));
        assertEquals("CLEAN", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, up.versionId));
    }

    @Test
    void folderPropertiesReturns200ForOwnerAnd404ForNonexistentDeletedAndUnauthorizedFolders() throws Exception {
        var owner = seedAndLogin("p264-own-" + shortId() + "@obstrix.test");
        var other = seedAndLogin("p264-oth-" + shortId() + "@obstrix.test");

        // Create folder
        HttpResponse<String> createRes = postJson(owner, "/api/v1/folders", Map.of("name", "Alpha"));
        assertEquals(201, createRes.statusCode(), createRes.body());
        var created = objectMapper.readTree(createRes.body());
        UUID folderId = UUID.fromString(created.get("folderId").asString());
        long lockVer = created.get("lockVersion").asLong();

        // Owner active folder -> 200
        assertEquals(200, get(owner, "/api/v1/folders/" + folderId + "/properties").statusCode());
        // Other user -> 404 (no existence leak)
        assertEquals(404, get(other, "/api/v1/folders/" + folderId + "/properties").statusCode());
        // Nonexistent folder -> 404
        assertEquals(404, get(owner, "/api/v1/folders/" + UUID.randomUUID() + "/properties").statusCode());

        // Soft-delete folder -> 404
        HttpResponse<String> delRes = owner.client.send(
                HttpRequest.newBuilder(uri("/api/v1/folders/" + folderId))
                        .header("X-XSRF-TOKEN", owner.csrf)
                        .header("If-Match", "\"v" + lockVer + "\"")
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, delRes.statusCode(), delRes.body());
        assertEquals(404, get(owner, "/api/v1/folders/" + folderId + "/properties").statusCode());
    }

    // --- Helpers ---

    private record Fixture(String name, String mime, byte[] data, boolean expectRangeOnly) {}
    private record UploadRef(UUID uploadId, UUID fileId, UUID versionId) {}
    private record SessionClient(UUID userId, String email, HttpClient client, String csrf) {}

    private UploadRef uploadMultipartAndComplete(SessionClient user, String name, String mime, byte[] data) throws Exception {
        String sha = sha256Hex(data);
        HttpResponse<String> init = postJsonWithIdem(user, "/api/v1/uploads/multipart", Map.of(
                "filename", name,
                "expectedSizeBytes", data.length,
                "expectedSha256", sha,
                "contentType", mime,
                "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init.statusCode(), init.body());
        var initJson = objectMapper.readTree(init.body());
        UUID uploadId = UUID.fromString(initJson.get("uploadId").asString());
        UUID fileId = UUID.fromString(initJson.get("targetFileId").asString());
        UUID versionId = UUID.fromString(initJson.get("targetVersionId").asString());
        int partSize = initJson.get("partSizeBytes").asInt();

        int partNo = 1;
        for (int off = 0; off < data.length; off += partSize) {
            int len = Math.min(partSize, data.length - off);
            byte[] chunk = new byte[len];
            System.arraycopy(data, off, chunk, 0, len);
            HttpResponse<String> pr = putBytes(user,
                    "/api/v1/uploads/multipart/" + uploadId + "/parts/" + partNo,
                    chunk, sha256Hex(chunk));
            assertEquals(200, pr.statusCode(), pr.body());
            partNo++;
        }

        HttpResponse<String> comp = postJson(user, "/api/v1/uploads/multipart/" + uploadId + "/complete", Map.of());
        assertTrue(comp.statusCode() == 200 || comp.statusCode() == 202, comp.body());
        return new UploadRef(uploadId, fileId, versionId);
    }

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

    private static byte[] minimalMp4Bytes(int totalSize) {
        byte[] out = new byte[Math.max(32, totalSize)];
        // ftyp box (20 bytes): size=20, "ftyp", major="isom", minor=0, compat="isom"
        out[3] = 20;
        out[4] = 'f'; out[5] = 't'; out[6] = 'y'; out[7] = 'p';
        out[8] = 'i'; out[9] = 's'; out[10] = 'o'; out[11] = 'm';
        out[16] = 'i'; out[17] = 's'; out[18] = 'o'; out[19] = 'm';
        return out;
    }

    private static byte[] minimalPngBytes() {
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
