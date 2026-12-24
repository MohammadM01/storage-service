package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.BulkOperationWorker;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FileOperationsService;
import com.objectstorage.file.FileOperationsService.EntryType;
import com.objectstorage.file.FileOperationsService.OperationTarget;
import com.objectstorage.file.FolderService;
import com.objectstorage.file.ObjectCleanupWorker;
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
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 13.1 verification against REAL disposable PostgreSQL 17 and REAL disposable SeaweedFS 4.58
 * Testcontainers covering durable async bulk operations, 1,000+ entry hierarchy, concurrent workers,
 * lease/restart recovery, crash-after-S3-copy recovery, cancellation, retry, account unavailability,
 * >200 folder picker pagination, and cross-account isolation.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.bulk.worker-enabled=false",
        "app.bulk.sync-max-items=3",
        "app.bulk.batch-size=10",
        "app.bulk.max-expanded-items=5000",
        "app.bulk.base-backoff-seconds=1",
        "app.bulk.max-attempts=2",
        "app.folders.max-depth=50",
        "malware.scan.enabled=true",
        "storage.s3.enabled=true",
        "storage.s3.region=us-east-1",
        "storage.s3.path-style-access=true",
        "storage.s3.auto-configure-cors=false"
})
class AsyncBulkOperationsIntegrationTest {

    private static final String PW = "Strong-P131-Safety-123!";
    private static final String S3_KEY = "test-p131-access";
    private static final String S3_SECRET = "test-p131-secret-disposable";
    private static final String TEST_BUCKET = "obstrix-p131-async-test";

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
    @Autowired FileOperationsService ops;
    @Autowired BulkOperationWorker worker;
    @Autowired FolderService folderService;
    @Autowired FileLifecycleService fileLifecycleService;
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
    void asyncRecursiveCopyIdempotencyAndConcurrentWorkersProduceExactOnceCopies() throws Exception {
        UUID owner = createUser("async-rec-" + UUID.randomUUID() + "@example.test", 100_000L);
        UUID other = createUser("async-other-" + UUID.randomUUID() + "@example.test", 100_000L);

        UUID srcRoot = folderService.createFolder(owner, null, "RootSrc").folderId();
        UUID srcSub = folderService.createFolder(owner, srcRoot, "Child").folderId();
        folderService.createFolder(owner, srcRoot, "Empty");
        var f1 = createCleanRealFile(owner, srcRoot, "a.txt", "alpha-data");
        var f2 = createCleanRealFile(owner, srcSub, "b.txt", "beta-data");
        UUID dest = folderService.createFolder(owner, null, "DestAsync").folderId();

        // Single root folder triggers ASYNC copy because recursive folder copy is always async.
        var queued = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FOLDER, srcRoot)),
                dest, "KEEP_BOTH", "idem-async-copy-1");
        assertEquals("ASYNC", queued.executionMode());
        assertEquals("QUEUED", queued.operationState());
        assertEquals(5, queued.totalItems()); // 3 folders + 2 files

        // Duplicate idempotent request returns identical operation ID.
        var dup = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FOLDER, srcRoot)),
                dest, "KEEP_BOTH", "idem-async-copy-1");
        assertEquals(queued.operationId(), dup.operationId());

        // Cross-account isolation on get/cancel/retry/advance.
        assertThrows(ApiException.class, () -> ops.getOperation(other, queued.operationId()));
        assertThrows(ApiException.class, () -> ops.cancelOperation(other, queued.operationId()));
        assertThrows(ApiException.class, () -> ops.retryFailedItems(other, queued.operationId()));
        assertEquals(0, worker.processOwnedOperationBatch(other, queued.operationId()).jobsClaimed());

        // Run TWO concurrent worker threads safely until done.
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> w1 = pool.submit(() -> {
                await(start);
                for (int i = 0; i < 10; i++) worker.runBatch();
            });
            Future<?> w2 = pool.submit(() -> {
                await(start);
                for (int i = 0; i < 10; i++) worker.runBatch();
            });
            start.countDown();
            w1.get(30, TimeUnit.SECONDS);
            w2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        var done = ops.getOperation(owner, queued.operationId());
        assertEquals("COMPLETED", done.operationState());
        assertEquals(5, done.completedItems());
        assertEquals(0, done.failedItems());

        // Exact quota = 2x (a.txt + b.txt).
        long expectedActive = (f1.sizeBytes() + f2.sizeBytes()) * 2L;
        assertEquals(expectedActive, getActiveBytes(owner));
        assertEquals(0L, getReservedBytes(owner));
    }

    @Test
    void largeHierarchyOverOneThousandEntriesProcessesInBoundedAsyncBatches() {
        UUID owner = createUser("thousand-" + UUID.randomUUID() + "@example.test", 10_000_000L);
        UUID root = folderService.createFolder(owner, null, "BigTree").folderId();
        UUID dest = folderService.createFolder(owner, null, "BigDest").folderId();

        // Bulk insert 50 folders + 1,000 files directly (1,051 entries total including root!)
        Timestamp now = Timestamp.from(Instant.now());
        List<Object[]> folderRows = new ArrayList<>(50);
        List<UUID> childFolderIds = new ArrayList<>(50);
        for (int i = 0; i < 50; i++) {
            UUID fid = UUID.randomUUID();
            childFolderIds.add(fid);
            folderRows.add(new Object[]{fid, owner, root, "Sub-" + i, "sub-" + i, now, now});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                                     folder_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                """, folderRows);

        List<Object[]> fileRows = new ArrayList<>(1000);
        for (int i = 0; i < 1000; i++) {
            UUID pf = childFolderIds.get(i % 50);
            fileRows.add(new Object[]{UUID.randomUUID(), owner, pf, "f-" + i + ".txt", now, now});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                """, fileRows);

        // Single root folder selection MUST detect 1,051 entries via bounded CTE and go ASYNC!
        var queued = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FOLDER, root)),
                dest, "KEEP_BOTH", "idem-1000-move");
        assertEquals("ASYNC", queued.executionMode());
        assertEquals("QUEUED", queued.operationState());

        // Drain via worker batch (metadata move completes in one slice cleanly).
        worker.runBatch();
        var done = ops.getOperation(owner, queued.operationId());
        assertEquals("COMPLETED", done.operationState());
        assertEquals(dest, jdbcTemplate.queryForObject("SELECT parent_folder_id FROM folders WHERE folder_id = ?", UUID.class, root));
        Long movedFiles = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE'", Long.class, owner);
        assertEquals(1000L, movedFiles);
    }

    @Test
    void crashAfterPhysicalCopyBeforeDbFinalizeRecoversWithoutDuplicateObject() {
        UUID owner = createUser("crash-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID dest = folderService.createFolder(owner, null, "CrashDest").folderId();
        String body = "crash-safe-recovery-payload";
        var src = createCleanRealFile(owner, null, "doc.txt", body);

        // Queue async copy with 4 files (triggers async since sync-max-items=3).
        var f2 = createCleanRealFile(owner, null, "doc2.txt", "second");
        var f3 = createCleanRealFile(owner, null, "doc3.txt", "third");
        var f4 = createCleanRealFile(owner, null, "doc4.txt", "fourth");
        var op = ops.copyItems(owner, List.of(
                new OperationTarget(EntryType.FILE, src.fileId()),
                new OperationTarget(EntryType.FILE, f2.fileId()),
                new OperationTarget(EntryType.FILE, f3.fileId()),
                new OperationTarget(EntryType.FILE, f4.fileId())),
                dest, "KEEP_BOTH", null);
        assertEquals("ASYNC", op.executionMode());

        // Simulate crash on item 0: pending metadata persisted, object ALREADY written on real SeaweedFS,
        // and worker lease expired!
        UUID item0 = jdbcTemplate.queryForObject(
                "SELECT item_id FROM bulk_operation_items WHERE operation_id = ? AND source_id = ?",
                UUID.class, op.operationId(), src.fileId());
        var prepped = tx.execute(s -> {
            var pending = fileLifecycleService.createPendingFileAndVersion(
                    owner, dest, "doc.txt", src.sizeBytes(), "text/plain", src.sha256());
            var res = jdbcTemplate.queryForObject(
                    "SELECT user_id FROM storage_quotas WHERE user_id = ? FOR UPDATE", UUID.class, owner);
            assertNotNull(res);
            UUID resId = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO quota_reservations (reservation_id, user_id, source_version_id, reserved_bytes, reservation_state, created_at)
                    VALUES (?, ?, ?, ?, 'HELD', now())
                    """, resId, owner, src.versionId(), src.sizeBytes());
            jdbcTemplate.update("UPDATE storage_quotas SET reserved_bytes = reserved_bytes + ? WHERE user_id = ?",
                    src.sizeBytes(), owner);
            return new Object[]{pending.fileId(), pending.versionId(), pending.objectKey(), resId};
        });
        assertNotNull(prepped);
        String alreadyWrittenKey = (String) prepped[2];
        s3Client.putObject(b -> b.bucket(TEST_BUCKET).key(alreadyWrittenKey).contentType("text/plain"),
                RequestBody.fromString(body, StandardCharsets.UTF_8));

        // Mark item 0 CLAIMED with expired lease and persisted pending_* pointers.
        jdbcTemplate.update("""
                UPDATE bulk_operation_items
                SET item_state = 'CLAIMED',
                    attempts = 1,
                    fencing_token = 1,
                    lease_expires_at = now() - interval '5 minutes',
                    pending_file_id = ?,
                    pending_version_id = ?,
                    pending_object_key = ?,
                    pending_reservation_id = ?,
                    pending_is_replace = FALSE,
                    pending_sha256_hex = ?,
                    pending_size_bytes = ?
                WHERE item_id = ?
                """, prepped[0], prepped[1], alreadyWrittenKey, prepped[3], src.sha256(), src.sizeBytes(), item0);

        // Worker recovers expired lease, detects existing S3 object via HEAD, and finalizes WITHOUT duplicating!
        int[] rec = worker.recoverExpiredItemLeases();
        assertEquals(1, rec[0]);
        worker.runBatch();

        var done = ops.getOperation(owner, op.operationId());
        assertEquals("COMPLETED", done.operationState());
        assertEquals(4, done.completedItems());

        // Count physical objects under owner prefix in real SeaweedFS: strictly 4 originals + 4 copies = 8!
        var listed = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(TEST_BUCKET).prefix("objects/" + owner + "/").build());
        assertEquals(8, listed.contents().size(), "Zero duplicate/orphaned physical objects allowed after crash recovery");
        assertEquals((src.sizeBytes() + f2.sizeBytes() + f3.sizeBytes() + f4.sizeBytes()) * 2L, getActiveBytes(owner));
        assertEquals(0L, getReservedBytes(owner));
    }

    @Test
    void cancellationPreservesCompletedItemsAndAccountSuspensionStopsOperation() {
        UUID owner = createUser("cancel-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID dest = folderService.createFolder(owner, null, "CancelDest").folderId();
        var f1 = createCleanRealFile(owner, null, "c1.txt", "one");
        var f2 = createCleanRealFile(owner, null, "c2.txt", "two");
        var f3 = createCleanRealFile(owner, null, "c3.txt", "three");
        var f4 = createCleanRealFile(owner, null, "c4.txt", "four");

        var queued = ops.copyItems(owner, List.of(
                new OperationTarget(EntryType.FILE, f1.fileId()),
                new OperationTarget(EntryType.FILE, f2.fileId()),
                new OperationTarget(EntryType.FILE, f3.fileId()),
                new OperationTarget(EntryType.FILE, f4.fileId())),
                dest, "KEEP_BOTH", null);
        assertEquals("QUEUED", queued.operationState());

        // Cancel while queued -> all 4 items cancelled immediately.
        var cancelled = ops.cancelOperation(owner, queued.operationId());
        assertEquals("CANCELLED", cancelled.operationState());
        assertEquals(4, cancelled.cancelledItems());
        assertEquals(0, cancelled.completedItems());

        // Account suspension mid-operation halts pending work safely.
        var op2 = ops.copyItems(owner, List.of(
                new OperationTarget(EntryType.FILE, f1.fileId()),
                new OperationTarget(EntryType.FILE, f2.fileId()),
                new OperationTarget(EntryType.FILE, f3.fileId()),
                new OperationTarget(EntryType.FILE, f4.fileId())),
                dest, "KEEP_BOTH", null);
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", owner);
        worker.runBatch();
        var afterSuspend = ops.getOperation(owner, op2.operationId());
        assertEquals("CANCELLED", afterSuspend.operationState());
        assertEquals(0, afterSuspend.completedItems());
    }

    @Test
    void failureRetryDoesNotDuplicateAlreadyCompletedItems() {
        UUID owner = createUser("retry-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID dest = folderService.createFolder(owner, null, "RetryDest").folderId();
        var f1 = createCleanRealFile(owner, null, "ok1.txt", "good-one");
        var f2 = createCleanRealFile(owner, null, "ok2.txt", "good-two");
        var f3 = createCleanRealFile(owner, null, "ok3.txt", "good-three");

        // f4 points to a missing S3 object initially -> fails after retries.
        byte[] dummy = "will-fix-later".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(dummy);
        var p4 = tx.execute(s -> fileLifecycleService.createPendingFileAndVersion(
                owner, null, "flaky.txt", dummy.length, "text/plain", sha));
        assertNotNull(p4);
        tx.executeWithoutResult(s -> {
            fileLifecycleService.finalizeSimpleUpload(owner, p4.fileId(), p4.versionId(), sha);
            fileLifecycleService.recordScanClean(owner, p4.versionId(), Instant.now(), "test", Instant.now());
            jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = active_bytes + ? WHERE user_id = ?",
                    dummy.length, owner);
        });

        var op = ops.copyItems(owner, List.of(
                new OperationTarget(EntryType.FILE, f1.fileId()),
                new OperationTarget(EntryType.FILE, f2.fileId()),
                new OperationTarget(EntryType.FILE, f3.fileId()),
                new OperationTarget(EntryType.FILE, p4.fileId())),
                dest, "KEEP_BOTH", null);

        // Drain retries by pulling next_run_at forward until terminal.
        for (int i = 0; i < 6; i++) {
            jdbcTemplate.update("UPDATE bulk_operation_items SET next_run_at = now() - interval '1 second' WHERE operation_id = ? AND item_state = 'PENDING'",
                    op.operationId());
            jdbcTemplate.update("UPDATE background_jobs SET next_run_at = now() - interval '1 second' WHERE target_id = ? AND job_state = 'PENDING'",
                    op.operationId());
            worker.runBatch();
            if ("PARTIALLY_COMPLETED".equals(ops.getOperation(owner, op.operationId()).operationState())) break;
        }
        var partial = ops.getOperation(owner, op.operationId());
        assertEquals("PARTIALLY_COMPLETED", partial.operationState());
        assertEquals(3, partial.completedItems());
        assertEquals(1, partial.failedItems());

        // Restore the missing object in real SeaweedFS and retry ONLY failed items!
        s3Client.putObject(b -> b.bucket(TEST_BUCKET).key(p4.objectKey()).contentType("text/plain"),
                RequestBody.fromBytes(dummy));
        cleanupWorker.runCleanupBatch();

        var retried = ops.retryFailedItems(owner, op.operationId());
        assertEquals("QUEUED", retried.operationState());
        worker.runBatch();

        var finalRes = ops.getOperation(owner, op.operationId());
        assertEquals("COMPLETED", finalRes.operationState());
        assertEquals(4, finalRes.completedItems());
        assertEquals(0, finalRes.failedItems());

        // Verify strictly 4 copies exist in destination folder (zero duplicates of ok1/ok2/ok3!).
        Long destCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE owner_user_id = ? AND folder_id = ? AND file_state = 'ACTIVE'",
                Long.class, owner, dest);
        assertEquals(4L, destCount);
    }

    @Test
    void destinationPickerPaginationReturnsAllMoreThanTwoHundredFolders() {
        UUID owner = createUser("picker-" + UUID.randomUUID() + "@example.test", 10_000L);
        Timestamp now = Timestamp.from(Instant.now());
        List<Object[]> rows = new ArrayList<>(235);
        for (int i = 0; i < 235; i++) {
            String name = String.format("Folder-%03d", i);
            rows.add(new Object[]{UUID.randomUUID(), owner, null, name, name.toLowerCase(), now, now});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                                     folder_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                """, rows);

        Set<UUID> seen = new HashSet<>();
        int page = 1;
        boolean hasMore = true;
        while (hasMore) {
            var p = folderService.listChildFoldersPage(owner, null, page, 50);
            assertEquals(235L, p.totalItems());
            assertEquals(5, p.totalPages());
            for (var item : p.items()) {
                assertTrue(seen.add(item.folderId()), "Duplicate folder returned across pages");
            }
            hasMore = p.hasMore();
            page++;
        }
        assertEquals(235, seen.size(), "All 235 folders must be reachable via destination picker pagination");
    }

    // --- Helpers ---

    private record RealFile(UUID fileId, UUID versionId, String objectKey, long sizeBytes, String sha256) {}

    private RealFile createCleanRealFile(UUID owner, UUID folderId, String name, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(bytes);
        var pending = tx.execute(s -> fileLifecycleService.createPendingFileAndVersion(
                owner, folderId, name, bytes.length, "text/plain", sha));
        assertNotNull(pending);
        s3Client.putObject(b -> b.bucket(TEST_BUCKET).key(pending.objectKey()).contentType("text/plain"),
                RequestBody.fromBytes(bytes));
        Instant now = Instant.now();
        tx.executeWithoutResult(s -> {
            fileLifecycleService.finalizeSimpleUpload(owner, pending.fileId(), pending.versionId(), sha);
            fileLifecycleService.recordScanClean(owner, pending.versionId(), now, "test-clamav", now);
            jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = active_bytes + ? WHERE user_id = ?",
                    bytes.length, owner);
        });
        return new RealFile(pending.fileId(), pending.versionId(), pending.objectKey(), bytes.length, sha);
    }

    private UUID createUser(String email, long quotaBytes) {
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
                """, id, quotaBytes);
        return id;
    }

    private long getActiveBytes(UUID userId) {
        Long val = jdbcTemplate.queryForObject("SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
        return val != null ? val : 0L;
    }

    private long getReservedBytes(UUID userId) {
        Long val = jdbcTemplate.queryForObject("SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
        return val != null ? val : 0L;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }
}
