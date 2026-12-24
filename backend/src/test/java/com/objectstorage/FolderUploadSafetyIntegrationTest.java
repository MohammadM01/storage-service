package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FolderService;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScanResult;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.upload.MalwareScanWorker;
import com.objectstorage.upload.MultipartUploadService;
import com.objectstorage.upload.SimpleUploadService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 14.1 reliability & safety verification against REAL PostgreSQL 17 and REAL SeaweedFS 4.58
 * Testcontainers (zero touch to development buckets or accounts). Uses a deterministic mocked
 * {@link MalwareScanner} bean with harmless text markers (never real malware).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import({PostgresTestcontainerConfiguration.class, FolderUploadSafetyIntegrationTest.StubScannerConfig.class})
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.bulk.worker-enabled=false",
        "app.folders.max-depth=50",
        "malware.scan.enabled=true",
        "malware.scan.worker-enabled=false",
        "storage.s3.enabled=true",
        "storage.s3.region=us-east-1",
        "storage.s3.path-style-access=true",
        "storage.s3.auto-configure-cors=false",
        "upload.direct.enabled=false",
        "upload.direct.required=false"
})
class FolderUploadSafetyIntegrationTest {

    private static final String PW = "Strong-P141-Safe-123!";
    private static final String S3_KEY = "test-p141-access";
    private static final String S3_SECRET = "test-p141-secret-disposable";
    private static final String TEST_BUCKET = "obstrix-p141-safety-test";
    private static final String INFECTED_MARKER = "HARMLESS_OBSTRIX_TEST_QUARANTINE_MARKER";

    @Container
    static final GenericContainer<?> SEAWEEDFS = new GenericContainer<>("chrislusf/seaweedfs:4.58")
            .withCommand("mini", "-dir=/data", "-s3.port=8333")
            .withEnv("AWS_ACCESS_KEY_ID", S3_KEY)
            .withEnv("AWS_SECRET_ACCESS_KEY", S3_SECRET)
            .withExposedPorts(8333)
            .waitingFor(Wait.forHttp("/").forStatusCodeMatching(s -> s == 200 || s == 403)
                    .withStartupTimeout(Duration.ofSeconds(60)));

    @DynamicPropertySource
    static void registerStorageProps(DynamicPropertyRegistry registry) {
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        registry.add("storage.s3.endpoint", () -> endpoint);
        registry.add("storage.s3.public-endpoint", () -> endpoint);
        registry.add("storage.s3.bucket", () -> TEST_BUCKET);
        registry.add("storage.s3.access-key", () -> S3_KEY);
        registry.add("storage.s3.secret-key", () -> S3_SECRET);
    }

    @BeforeAll
    static void createTempBucket() {
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(S3_KEY, S3_SECRET)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            s3.createBucket(CreateBucketRequest.builder().bucket(TEST_BUCKET).build());
        }
    }

    @TestConfiguration
    static class StubScannerConfig {
        @Bean
        @Primary
        MalwareScanner testMalwareScanner() {
            return new MalwareScanner() {
                @Override
                public ScanResult scan(InputStream contentStream, long maxExpectedBytes) {
                    try {
                        byte[] bytes = contentStream.readAllBytes();
                        String text = new String(bytes, StandardCharsets.UTF_8);
                        if (text.contains(INFECTED_MARKER)) {
                            return ScanResult.infected("Test.Harmless.Marker", "stub-1.0", Instant.now(), bytes.length, 5L);
                        }
                        return ScanResult.clean("stub-1.0", Instant.now(), bytes.length, 5L);
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                }

                @Override
                public ScannerHealth checkHealth() {
                    return new ScannerHealth("UP", "ok", 1L, "stub-1.0", "1", Instant.now(), 0L, true);
                }
            };
        }
    }

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired FolderService folderService;
    @Autowired SimpleUploadService simpleUploadService;
    @Autowired MultipartUploadService multipartUploadService;
    @Autowired FileLifecycleService fileLifecycleService;
    @Autowired MalwareScanWorker malwareScanWorker;
    @Autowired ObjectCleanupWorker cleanupWorker;
    @Autowired ObjectStoragePort storagePort;
    @Autowired S3Client s3Client;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;

    @BeforeEach
    void reset() {
        rateLimiter.clearAll();
    }

    @Test
    void destinationDeletedMidGroupRejectsSubsequentUploadsWithoutRedirectingToRoot() {
        UUID owner = createUser("p141-destdel-" + UUID.randomUUID() + "@example.test", 1_048_576L);
        var batch = folderService.ensureFolderPaths(owner, null, List.of("Proj/Sub"), List.of(), "MERGE", false);
        UUID subId = batch.mappings().stream()
                .filter(m -> m.relativePath().equals("Proj/Sub")).findFirst().orElseThrow().folderId();

        // First file succeeds while destination is ACTIVE.
        byte[] okBytes = "hello-ok".getBytes(StandardCharsets.UTF_8);
        var first = simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "first.txt", String.valueOf(okBytes.length), okBytes.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(okBytes), "text/plain",
                new ByteArrayInputStream(okBytes), subId));
        assertNotNull(first.response().fileId());

        // Destination deleted mid-upload -> subsequent upload MUST fail (never redirect to root!).
        folderService.softDeleteFolder(owner, subId, null);

        byte[] secondBytes = "hello-after-delete".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class, () -> simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "second.txt", String.valueOf(secondBytes.length), secondBytes.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(secondBytes), "text/plain",
                new ByteArrayInputStream(secondBytes), subId)));

        Long rootFiles = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND folder_id IS NULL", Long.class, owner);
        assertEquals(0L, rootFiles, "Upload must NEVER silently redirect to root when destination is deleted");
    }

    @Test
    void insufficientQuotaMidGroupPreservesCompletedFileAndLeavesZeroReservedOrOrphans() {
        byte[] f1 = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8); // 32 bytes
        byte[] f2 = "x".repeat(64).getBytes(StandardCharsets.UTF_8); // 64 bytes -> exceeds 50 byte quota!
        UUID owner = createUser("p141-quota-" + UUID.randomUUID() + "@example.test", 50L);
        var batch = folderService.ensureFolderPaths(owner, null, List.of("QuotaGroup"), List.of(), "MERGE", false);
        UUID folderId = batch.mappings().get(0).folderId();

        var ok = simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "small.txt", String.valueOf(f1.length), f1.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(f1), "text/plain",
                new ByteArrayInputStream(f1), folderId));
        assertTrue(ok.quarantined());
        malwareScanWorker.scanSingleVersion(ok.response().versionId());

        // Second file fails with quota exceeded -> reservation rolled back cleanly!
        ApiException ex = assertThrows(ApiException.class, () -> simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "toobig.txt", String.valueOf(f2.length), f2.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(f2), "text/plain",
                new ByteArrayInputStream(f2), folderId)));
        assertTrue(ex.getMessage().toLowerCase().contains("quota") || ex.getErrorCode().contains("QUOTA"));

        var q = jdbcTemplate.queryForMap(
                "SELECT active_bytes, reserved_bytes, pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", owner);
        assertEquals(32L, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("reserved_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("pending_cleanup_bytes")).longValue());
    }

    @Test
    void cancelGroupAbortsMultipartReleasesQuotaOnceAndPreservesPreExistingEmptyFolder() {
        UUID owner = createUser("p141-cancel-" + UUID.randomUUID() + "@example.test", 50 * 1024 * 1024L);

        // Pre-existing empty folder belonging to the SAME user.
        UUID preExistingEmpty = folderService.createFolder(owner, null, "KeepMeEmpty").folderId();

        var batch = folderService.ensureFolderPaths(
                owner, null, List.of("CancelGroup/Done", "CancelGroup/PendingEmpty"), List.of(), "MERGE", false);
        UUID doneFolderId = batch.mappings().stream()
                .filter(m -> m.relativePath().equals("CancelGroup/Done")).findFirst().orElseThrow().folderId();

        // File 1 completes normally.
        byte[] okBytes = "completed-sibling".getBytes(StandardCharsets.UTF_8);
        var doneRes = simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "done.txt", String.valueOf(okBytes.length), okBytes.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(okBytes), "text/plain",
                new ByteArrayInputStream(okBytes), doneFolderId));
        malwareScanWorker.scanSingleVersion(doneRes.response().versionId());

        // File 2 is an unfinished multipart upload (5 MiB + 1 KiB -> 2 parts, only part 1 uploaded).
        int partSize = 5 * 1024 * 1024;
        int totalSize = partSize + 1024;
        byte[] part1 = new byte[partSize];
        java.util.Arrays.fill(part1, (byte) 'A');
        byte[] full = new byte[totalSize];
        java.util.Arrays.fill(full, (byte) 'A');
        String fullSha = sha256(full);
        var init = multipartUploadService.initiate(new MultipartUploadService.InitiateCommand(
                owner, "big.txt", totalSize, fullSha, "text/plain",
                "KEEP_BOTH", null, null, UUID.randomUUID().toString(), partSize, doneFolderId));
        UUID uploadId = init.session().uploadId();

        multipartUploadService.uploadPart(new MultipartUploadService.UploadPartCommand(
                owner, uploadId, 1, String.valueOf(part1.length), part1.length,
                sha256(part1), "text/plain", new ByteArrayInputStream(part1)));

        // Cancel unfinished multipart upload & clean up empty folders from this exact batch!
        multipartUploadService.cancel(owner, uploadId);
        multipartUploadService.cleanupTerminalSessionNow(uploadId);

        List<UUID> cleanupAttempt = new java.util.ArrayList<>(batch.createdFolderIds());
        cleanupAttempt.add(preExistingEmpty); // MUST NOT delete!
        var cleaned = folderService.cleanupEmptyFolders(owner, batch.batchId(), cleanupAttempt);
        assertEquals(1, cleaned.deletedCount()); // Strictly CancelGroup/PendingEmpty!

        // Pre-existing empty folder & completed sibling folder/file remain intact.
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, preExistingEmpty));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, doneFolderId));

        // Zero active multipart uploads left on real SeaweedFS!
        var mpuList = s3Client.listMultipartUploads(ListMultipartUploadsRequest.builder().bucket(TEST_BUCKET).build());
        assertTrue(mpuList.uploads().isEmpty(), "All aborted multipart uploads must be cleared on SeaweedFS");

        // Exact-once quota: strictly okBytes remains active, reserved_bytes == 0!
        var q = jdbcTemplate.queryForMap(
                "SELECT active_bytes, reserved_bytes, pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", owner);
        assertEquals(okBytes.length, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("reserved_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("pending_cleanup_bytes")).longValue());

        // Completed file object still exists physically on real SeaweedFS.
        String doneKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE version_id = ?", String.class, doneRes.response().versionId());
        assertTrue(storagePort.headObject(doneKey).isSuccess());
    }

    @Test
    void malwareQuarantineBlocksInfectedFileAndCleansUpPhysicallyWhileCleanSiblingSucceeds() {
        UUID owner = createUser("p141-scan-" + UUID.randomUUID() + "@example.test", 1_048_576L);
        var batch = folderService.ensureFolderPaths(owner, null, List.of("ScanGroup"), List.of(), "MERGE", false);
        UUID folderId = batch.mappings().get(0).folderId();

        byte[] cleanBytes = "completely harmless report content".getBytes(StandardCharsets.UTF_8);
        byte[] badBytes = ("prefix " + INFECTED_MARKER + " suffix").getBytes(StandardCharsets.UTF_8);

        var cleanRes = simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "clean.txt", String.valueOf(cleanBytes.length), cleanBytes.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(cleanBytes), "text/plain",
                new ByteArrayInputStream(cleanBytes), folderId));
        var badRes = simpleUploadService.upload(new SimpleUploadService.UploadCommand(
                owner, "flagged.txt", String.valueOf(badBytes.length), badBytes.length,
                "KEEP_BOTH", UUID.randomUUID().toString(), sha256(badBytes), "text/plain",
                new ByteArrayInputStream(badBytes), folderId));

        assertTrue(cleanRes.quarantined());
        assertTrue(badRes.quarantined());

        // Before scan completes, BOTH quarantined files are strictly blocked from download!
        assertThrows(ApiException.class, () -> fileLifecycleService.getActiveDownloadInfo(owner, badRes.response().fileId()));

        // Run scanner worker on both versions.
        malwareScanWorker.scanSingleVersion(cleanRes.response().versionId());
        malwareScanWorker.scanSingleVersion(badRes.response().versionId());

        // Clean sibling is ACTIVE and downloadable.
        assertEquals("CLEAN", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, cleanRes.response().versionId()));
        assertDoesNotThrow(() -> fileLifecycleService.getActiveDownloadInfo(owner, cleanRes.response().fileId()));

        // Infected file is rejected, scheduled for cleanup, physically removed from SeaweedFS, and quota released exact-once!
        String badKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE version_id = ?", String.class, badRes.response().versionId());
        assertEquals("INFECTED", jdbcTemplate.queryForObject(
                "SELECT scan_status FROM file_versions WHERE version_id = ?", String.class, badRes.response().versionId()));
        assertThrows(ApiException.class, () -> fileLifecycleService.getActiveDownloadInfo(owner, badRes.response().fileId()));

        cleanupWorker.runCleanupBatch();
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, storagePort.getObject(badKey).outcome());

        var q = jdbcTemplate.queryForMap(
                "SELECT active_bytes, reserved_bytes, pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", owner);
        assertEquals(cleanBytes.length, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("reserved_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("pending_cleanup_bytes")).longValue());

        // Confirm SeaweedFS still holds the clean object only for this prefix (no leftover flagged blob).
        var objects = s3Client.listObjectsV2(ListObjectsV2Request.builder().bucket(TEST_BUCKET).build());
        assertTrue(objects.contents().stream().noneMatch(o -> o.key().equals(badKey)));
    }

    private UUID createUser(String email, long maxQuotaBytes) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (
                    user_id, email, password_hash, role, account_status, approval_status,
                    email_verified, email_verified_at, created_at, updated_at
                ) VALUES (?, ?, ?, 'USER', 'ACTIVE', 'APPROVED', TRUE, now(), now(), now())
                """, id, email, passwordHasher.encode(PW).value());
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (
                    user_id, max_quota_bytes, active_bytes, historical_bytes,
                    recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at
                ) VALUES (?, ?, 0, 0, 0, 0, 0, now())
                """, id, maxQuotaBytes);
        return id;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }
}
