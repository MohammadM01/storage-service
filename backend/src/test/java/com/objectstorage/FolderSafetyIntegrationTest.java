package com.objectstorage;

import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.file.FolderService;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Final Phase 12 safety verification using REAL disposable PostgreSQL 17 and REAL disposable
 * SeaweedFS 4.58 Testcontainers (zero touch to dev buckets, volumes, or user accounts).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.folders.max-depth=50",
        "app.account-deletion.enabled=true",
        "app.account-deletion.recovery-window-days=7",
        "storage.s3.enabled=true",
        "storage.s3.region=us-east-1",
        "storage.s3.path-style-access=true",
        "storage.s3.auto-configure-cors=false"
})
class FolderSafetyIntegrationTest {

    private static final String PW = "Strong-P12-Safety-123!";
    private static final String S3_KEY = "test-p12-access";
    private static final String S3_SECRET = "test-p12-secret-disposable";
    private static final String TEST_BUCKET = "obstrix-p12-safety-test";
    private static final String SHA_ZERO = "0000000000000000000000000000000000000000000000000000000000000000";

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

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate tx;
    @Autowired FolderService folderService;
    @Autowired FolderHierarchyService hierarchyService;
    @Autowired FileLifecycleService fileLifecycleService;
    @Autowired ObjectCleanupWorker cleanupWorker;
    @Autowired AccountDeletionService accountDeletionService;
    @Autowired ObjectStoragePort storagePort;
    @Autowired S3Client s3Client;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;

    @BeforeEach
    void reset() {
        rateLimiter.clearAll();
    }

    @Test
    void concurrentFileVsFolderCreationSameNameAllowsStrictlyOneWinner() throws Exception {
        UUID owner = createUser("cross-table-" + UUID.randomUUID() + "@example.test");
        UUID parent = folderService.createFolder(owner, null, "Workspace").folderId();

        // Test BOTH inside a nested folder AND at virtual root (NULL parent).
        for (UUID dir : new UUID[]{parent, null}) {
            String collisionName = "SharedName.txt";
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger succeeded = new AtomicInteger();
            AtomicInteger rejected = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> folderFuture = pool.submit(() -> {
                    await(start);
                    try {
                        folderService.createFolder(owner, dir, collisionName);
                        succeeded.incrementAndGet();
                    } catch (RuntimeException ex) {
                        rejected.incrementAndGet();
                    }
                });
                Future<?> fileFuture = pool.submit(() -> {
                    await(start);
                    try {
                        tx.executeWithoutResult(status -> {
                            String resolved = fileLifecycleService.resolveDisplayName(owner, dir, collisionName, false);
                            var pending = fileLifecycleService.createPendingFileAndVersion(
                                    owner, dir, resolved, 64L, "text/plain", SHA_ZERO);
                            fileLifecycleService.finalizeSimpleUpload(owner, pending.fileId(), pending.versionId(), SHA_ZERO);
                        });
                        succeeded.incrementAndGet();
                    } catch (RuntimeException ex) {
                        rejected.incrementAndGet();
                    }
                });
                start.countDown();
                folderFuture.get(15, TimeUnit.SECONDS);
                fileFuture.get(15, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, succeeded.get(), "Exactly one of file/folder may win for dir=" + dir);
            assertEquals(1, rejected.get(), "Exactly one of file/folder must be rejected for dir=" + dir);
        }
    }

    @Test
    void realSeaweedFsPermanentRecursiveFolderDeletionPreservesSiblingAndOtherAccount() {
        UUID owner = createUser("fdel-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("fkeep-" + UUID.randomUUID() + "@example.test");

        var targetRoot = folderService.createFolder(owner, null, "ToDelete");
        var targetChild = folderService.createFolder(owner, targetRoot.folderId(), "Nested");
        var sibling = folderService.createFolder(owner, null, "KeepSibling");

        String kActive = putRealObject(owner, "target-active");
        String kHist = putRealObject(owner, "target-historical");
        String kQuar = putRealObject(owner, "target-quarantined");
        String kSibling = putRealObject(owner, "sibling-intact");
        String kOther = putRealObject(other, "other-account-intact");

        // File in nested folder with ACTIVE (100) + SUPERSEDED (80)
        UUID fNested = UUID.randomUUID();
        UUID vActive = UUID.randomUUID();
        UUID vHist = UUID.randomUUID();
        insertFile(fNested, owner, targetChild.folderId(), "report.txt", "ACTIVE");
        insertVersion(vActive, fNested, owner, 2, kActive, 100L, "ACTIVE", "CLEAN");
        insertVersion(vHist, fNested, owner, 1, kHist, 80L, "SUPERSEDED", "CLEAN");

        // Quarantined file in targetRoot (PENDING, 40 bytes accounted in pending_cleanup_bytes)
        UUID fQuar = UUID.randomUUID();
        UUID vQuar = UUID.randomUUID();
        insertFile(fQuar, owner, targetRoot.folderId(), "quar.txt", "PENDING_CREATION");
        insertVersion(vQuar, fQuar, owner, 1, kQuar, 40L, "PENDING", "PENDING_SCAN");

        // Sibling file (60 bytes ACTIVE) & unrelated account file (50 bytes ACTIVE)
        UUID fSib = UUID.randomUUID();
        UUID vSib = UUID.randomUUID();
        insertFile(fSib, owner, sibling.folderId(), "sib.txt", "ACTIVE");
        insertVersion(vSib, fSib, owner, 1, kSibling, 60L, "ACTIVE", "CLEAN");

        UUID fOther = UUID.randomUUID();
        UUID vOther = UUID.randomUUID();
        insertFile(fOther, other, null, "other.txt", "ACTIVE");
        insertVersion(vOther, fOther, other, 1, kOther, 50L, "ACTIVE", "CLEAN");

        jdbcTemplate.update("""
                UPDATE storage_quotas
                SET active_bytes = 160, historical_bytes = 80, pending_cleanup_bytes = 40
                WHERE user_id = ?
                """, owner);
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = 50 WHERE user_id = ?", other);

        // Soft-delete and permanently delete targetRoot
        folderService.softDeleteFolder(owner, targetRoot.folderId(), null);
        var perm = folderService.permanentlyDeleteFolder(owner, targetRoot.folderId(), null);
        assertEquals("PENDING_PURGE", perm.folderState());
        assertTrue(perm.cleanupJobsEnqueued() >= 2);

        // Execute real SeaweedFS cleanup batch
        cleanupWorker.runCleanupBatch();

        // Physical deletion confirmed via GET (NoSuchKey -> CONFIRMED_ABSENT) on real SeaweedFS
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, storagePort.getObject(kActive).outcome());
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, storagePort.getObject(kHist).outcome());

        // Sibling folder & unrelated account objects remain intact on real SeaweedFS
        assertTrue(storagePort.headObject(kSibling).isSuccess(), "Sibling object must remain intact");
        assertTrue(storagePort.headObject(kOther).isSuccess(), "Other account object must remain intact");

        // Owner quota retains strictly sibling's 60 active bytes (target's 100+80 released exactly once)
        var q = jdbcTemplate.queryForMap("""
                SELECT active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes
                FROM storage_quotas WHERE user_id = ?
                """, owner);
        assertEquals(60L, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("historical_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("recycle_bin_bytes")).longValue());
    }

    @Test
    void revokedShareStaysRevokedAfterFolderRestoreAndAccountPurgeRemovesFolders() {
        UUID owner = createUser("share-purge-" + UUID.randomUUID() + "@example.test");
        var root = folderService.createFolder(owner, null, "SharedDir");
        UUID fId = UUID.randomUUID();
        UUID vId = UUID.randomUUID();
        insertFile(fId, owner, root.folderId(), "doc.txt", "ACTIVE");
        insertVersion(vId, fId, owner, 1, "objects/" + owner + "/" + vId, 32L, "ACTIVE", "CLEAN");
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = 32 WHERE user_id = ?", owner);

        UUID shareId = UUID.randomUUID();
        String hash = String.format("%064x", shareId.getMostSignificantBits() & Long.MAX_VALUE);
        jdbcTemplate.update("""
                INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, ?, now() + interval '1 day', now())
                """, shareId, owner, vId, hash);

        folderService.softDeleteFolder(owner, root.folderId(), null);
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM share_links WHERE share_link_id = ?", Timestamp.class, shareId));

        folderService.restoreFolder(owner, root.folderId(), null);
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM share_links WHERE share_link_id = ?", Timestamp.class, shareId),
                "Previously revoked share link must NEVER reactivate after folder restore");

        // Account purge removes folder metadata safely after physical deletion
        accountDeletionService.requestDeletion(owner, PW, null, null, "DELETE");
        Instant past = Instant.now().minus(Duration.ofDays(8));
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(past.minus(Duration.ofDays(7))), Timestamp.from(past), owner);
        var purge = accountDeletionService.sweepAndPurgeDueAccounts();
        assertTrue(purge.accountsPurged() >= 1);
        Long remainingFolders = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM folders WHERE owner_user_id = ?", Long.class, owner);
        assertEquals(0L, remainingFolders, "Account purge must delete all folder metadata");
    }

    private String putRealObject(UUID ownerId, String payload) {
        String key = "p12-safety/" + ownerId + "/" + UUID.randomUUID();
        s3Client.putObject(b -> b.bucket(TEST_BUCKET).key(key).contentType("text/plain"),
                RequestBody.fromString(payload, StandardCharsets.UTF_8));
        return key;
    }

    private UUID createUser(String email) {
        UUID id = UUID.randomUUID();
        String hash = passwordHasher.encode(PW).value();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, account_status, approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'USER', 'ACTIVE', 'APPROVED', TRUE, now(), now(), now())
                """, id, email, hash);
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1048576, 0, 0, 0, 0, 0, now())
                """, id);
        return id;
    }

    private void insertFile(UUID fid, UUID owner, UUID folderId, String name, String state) {
        jdbcTemplate.update("""
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, now(), now())
                """, fid, owner, folderId, name, state);
    }

    private void insertVersion(UUID vid, UUID fid, UUID owner, int num, String key, long size, String state, String scan) {
        jdbcTemplate.update("""
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'text/plain', ?, ?, ?, 0, now())
                """, vid, fid, owner, num, key, size, SHA_ZERO, state, scan);
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
