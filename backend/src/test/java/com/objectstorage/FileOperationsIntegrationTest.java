package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.BulkOperationWorker;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FileOperationsService;
import com.objectstorage.file.FileOperationsService.EntryType;
import com.objectstorage.file.FileOperationsService.OperationTarget;
import com.objectstorage.file.FolderHierarchyService;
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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 13 integration tests against REAL disposable PostgreSQL 17 and REAL disposable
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
        "app.bulk.max-items=100",
        "malware.scan.enabled=true",
        "storage.s3.enabled=true",
        "storage.s3.region=us-east-1",
        "storage.s3.path-style-access=true",
        "storage.s3.auto-configure-cors=false"
})
class FileOperationsIntegrationTest {

    private static final String PW = "Strong-P13-Safety-123!";
    private static final String S3_KEY = "test-p13-access";
    private static final String S3_SECRET = "test-p13-secret-disposable";
    private static final String TEST_BUCKET = "obstrix-p13-ops-test";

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
    @Autowired BulkOperationWorker bulkWorker;
    @Autowired FolderService folderService;
    @Autowired FolderHierarchyService hierarchyService;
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
    void metadataOnlyMovePreservesObjectKeyQuotaAndShareLink() {
        UUID owner = createUser("move-" + UUID.randomUUID() + "@example.test", 10_000L);
        UUID dest = folderService.createFolder(owner, null, "Dest").folderId();
        var src = createCleanRealFile(owner, null, "report.txt", "hello move world");

        // Attach an active share link to verify it survives metadata-only move.
        UUID shareId = UUID.randomUUID();
        String tokenHash = String.format("%064x", shareId.getMostSignificantBits() & Long.MAX_VALUE);
        jdbcTemplate.update("""
                INSERT INTO share_links (
                    share_link_id, owner_user_id, file_version_id, token_hash,
                    expires_at, created_at
                ) VALUES (?, ?, ?, ?, ?, now())
                """, shareId, owner, src.versionId(), tokenHash, Timestamp.from(Instant.now().plus(Duration.ofDays(2))));

        long activeBefore = getActiveBytes(owner);

        // Move into Dest
        var moved = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", "idem-move-1");
        assertEquals("COMPLETED", moved.operationState());
        assertEquals(1, moved.completedItems());

        // Same object_key, updated folder_id, zero quota delta, share link untouched.
        assertEquals(dest, jdbcTemplate.queryForObject("SELECT folder_id FROM files WHERE file_id = ?", UUID.class, src.fileId()));
        assertEquals(src.objectKey(), jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'", String.class, src.fileId()));
        assertEquals(activeBefore, getActiveBytes(owner));
        assertNull(jdbcTemplate.queryForObject("SELECT revoked_at FROM share_links WHERE share_link_id = ?", Timestamp.class, shareId));

        // Same-directory move is a safe no-op (SKIPPED).
        var noop = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", "idem-move-noop");
        assertEquals(1, noop.skippedItems());
        assertEquals("SAME_DIRECTORY", noop.items().get(0).errorCode());

        // Idempotency retry returns exact same operation without re-running.
        var retry = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", "idem-move-1");
        assertEquals(moved.operationId(), retry.operationId());
    }

    @Test
    void opposingConcurrentFolderMovesPreventCycleAndDeadlock() throws Exception {
        UUID owner = createUser("oppose-" + UUID.randomUUID() + "@example.test", 10_000L);
        UUID a = folderService.createFolder(owner, null, "Alpha").folderId();
        UUID b = folderService.createFolder(owner, null, "Beta").folderId();

        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<FileOperationsService.OperationResultDto> f1 = pool.submit(() -> {
                await(latch);
                return ops.moveItems(owner, List.of(new OperationTarget(EntryType.FOLDER, a)), b, "KEEP_BOTH", null);
            });
            Future<FileOperationsService.OperationResultDto> f2 = pool.submit(() -> {
                await(latch);
                return ops.moveItems(owner, List.of(new OperationTarget(EntryType.FOLDER, b)), a, "KEEP_BOTH", null);
            });
            latch.countDown();
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);

            // At least one must fail (cannot create A->B->A cycle). Strictly NOT both COMPLETED.
            assertFalse("COMPLETED".equals(r1.operationState()) && "COMPLETED".equals(r2.operationState()),
                    "Opposing folder moves must never create a cycle");

            UUID pA = jdbcTemplate.queryForObject("SELECT parent_folder_id FROM folders WHERE folder_id = ?", UUID.class, a);
            UUID pB = jdbcTemplate.queryForObject("SELECT parent_folder_id FROM folders WHERE folder_id = ?", UUID.class, b);
            assertFalse(b.equals(pA) && a.equals(pB), "Cycle detected in database!");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void invalidDescendantAndMaxDepthMoveRejected() {
        UUID owner = createUser("depth-" + UUID.randomUUID() + "@example.test", 10_000L);
        UUID root = folderService.createFolder(owner, null, "R").folderId();
        UUID child = folderService.createFolder(owner, root, "C").folderId();

        // Moving folder into its own child must fail.
        var selfDesc = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FOLDER, root)), child, "KEEP_BOTH", null);
        assertEquals("FAILED", selfDesc.operationState());

        // Build chain of depth 49 and try moving a 2-level subtree into it (exceeds max depth 50).
        UUID tail = null;
        for (int i = 1; i <= 49; i++) {
            tail = folderService.createFolder(owner, tail, "D" + i).folderId();
        }
        UUID subRoot = folderService.createFolder(owner, null, "Sub").folderId();
        folderService.createFolder(owner, subRoot, "Leaf");

        var tooDeep = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FOLDER, subRoot)), tail, "KEEP_BOTH", null);
        assertEquals("FAILED", tooDeep.operationState());
    }

    @Test
    void realSeaweedFsIndependentCopySurvivesSourceDeletionAndBlocksShareAndQuarantine() {
        UUID owner = createUser("copy-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID dest = folderService.createFolder(owner, null, "Copies").folderId();
        String content = "OBSTRIX independent S3 CopyObject payload 2026!";
        var src = createCleanRealFile(owner, null, "spec.txt", content);

        // Attach share link to source (copy must NOT inherit it).
        UUID shareId = UUID.randomUUID();
        String tokenHash = String.format("%064x", shareId.getMostSignificantBits() & Long.MAX_VALUE);
        jdbcTemplate.update("""
                INSERT INTO share_links (
                    share_link_id, owner_user_id, file_version_id, token_hash,
                    expires_at, created_at
                ) VALUES (?, ?, ?, ?, ?, now())
                """, shareId, owner, src.versionId(), tokenHash, Timestamp.from(Instant.now().plus(Duration.ofDays(2))));

        // Quarantined file must NOT be copyable.
        var quar = createQuarantinedFile(owner, null, "unscanned.txt", "suspect");
        var quarCopy = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, quar)), dest, "KEEP_BOTH", null);
        assertEquals("FAILED", quarCopy.operationState());

        // Copy clean file into dest.
        var copied = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", "idem-copy-1");
        assertEquals("COMPLETED", copied.operationState());
        UUID copyId = copied.items().get(0).resultId();
        assertNotNull(copyId);
        assertNotEquals(src.fileId(), copyId);

        String copyKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'", String.class, copyId);
        UUID copyVersionId = jdbcTemplate.queryForObject(
                "SELECT version_id FROM file_versions WHERE file_id = ? AND version_state = 'ACTIVE'", UUID.class, copyId);
        assertNotEquals(src.objectKey(), copyKey, "Copy must use an independent physical object key");

        // Verify bytes on REAL SeaweedFS match identically.
        assertEquals(content, readRealObject(copyKey));

        // Verify copy did NOT inherit share links.
        Integer copyShares = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM share_links WHERE file_version_id = ?", Integer.class, copyVersionId);
        assertEquals(0, copyShares);

        // Verify quota doubled (independent storage).
        assertEquals(src.sizeBytes() * 2L, getActiveBytes(owner));

        // Delete & physically purge source; copy MUST remain intact on REAL SeaweedFS!
        fileLifecycleService.softDeleteFile(owner, src.fileId(), null);
        fileLifecycleService.permanentlyDeleteTrashFile(owner, src.fileId(), null);
        cleanupWorker.runCleanupBatch();

        assertEquals(StorageOutcome.CONFIRMED_ABSENT, storagePort.getObject(src.objectKey()).outcome());
        assertEquals(content, readRealObject(copyKey), "Independent copy must survive physical deletion of source");

        // Retry with same idempotency key produces ZERO duplicate copies.
        var idemRetry = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", "idem-copy-1");
        assertEquals(copied.operationId(), idemRetry.operationId());
    }

    @Test
    void conflictPoliciesKeepBothSkipAndReplacePreserveVersionHistory() {
        UUID owner = createUser("conflict-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID dest = folderService.createFolder(owner, null, "Target").folderId();
        var existing = createCleanRealFile(owner, dest, "notes.txt", "version-one-content");
        var src = createCleanRealFile(owner, null, "notes.txt", "version-two-from-copy");

        // SKIP leaves existing untouched.
        var skipped = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "SKIP", null);
        assertEquals(1, skipped.skippedItems());

        // KEEP_BOTH generates numeric suffix "notes (1).txt".
        var kept = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "KEEP_BOTH", null);
        assertEquals("notes (1).txt", kept.items().get(0).resultName());

        // REPLACE creates new ACTIVE version on existing file while preserving old version as SUPERSEDED.
        var replaced = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, src.fileId())),
                dest, "REPLACE", null);
        assertEquals("COMPLETED", replaced.operationState());
        assertEquals(existing.fileId(), replaced.items().get(0).resultId());

        Integer supersededCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM file_versions WHERE file_id = ? AND version_state = 'SUPERSEDED'
                """, Integer.class, existing.fileId());
        assertEquals(1, supersededCount, "Previous active version must be preserved in version history");
    }

    @Test
    void recursiveFolderCopyPreservesEmptyFoldersAndLeavesSourceUntouched() {
        UUID owner = createUser("rec-" + UUID.randomUUID() + "@example.test", 50_000L);
        UUID srcRoot = folderService.createFolder(owner, null, "Projects").folderId();
        UUID srcSub = folderService.createFolder(owner, srcRoot, "Docs").folderId();
        folderService.createFolder(owner, srcRoot, "EmptyDir");
        var f1 = createCleanRealFile(owner, srcSub, "readme.txt", "recursive copy ok");

        UUID dest = folderService.createFolder(owner, null, "Backups").folderId();
        var queued = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FOLDER, srcRoot)),
                dest, "KEEP_BOTH", null);
        assertEquals("ASYNC", queued.executionMode());
        assertEquals("QUEUED", queued.operationState());
        for (int i = 0; i < 5 && queued.isAsyncPending(); i++) {
            bulkWorker.processOwnedOperationBatch(owner, queued.operationId());
            queued = ops.getOperation(owner, queued.operationId());
        }
        var res = queued;
        assertEquals("COMPLETED", res.operationState());
        UUID copiedRoot = res.items().get(0).resultId();
        assertNotEquals(srcRoot, copiedRoot);

        // Verify copied subtree contains both Docs (with readme.txt) AND EmptyDir.
        var childNames = jdbcTemplate.query("""
                SELECT display_name FROM folders WHERE owner_user_id = ? AND parent_folder_id = ? AND folder_state = 'ACTIVE'
                """, (rs, i) -> rs.getString(1), owner, copiedRoot);
        assertTrue(childNames.contains("Docs"));
        assertTrue(childNames.contains("EmptyDir"));

        UUID copiedDocs = jdbcTemplate.queryForObject("""
                SELECT folder_id FROM folders WHERE owner_user_id = ? AND parent_folder_id = ? AND display_name = 'Docs'
                """, UUID.class, owner, copiedRoot);
        String copiedKey = jdbcTemplate.queryForObject("""
                SELECT fv.object_key FROM files f JOIN file_versions fv ON fv.file_id = f.file_id
                WHERE f.folder_id = ? AND f.display_name = 'readme.txt' AND fv.version_state = 'ACTIVE'
                """, String.class, copiedDocs);
        assertNotEquals(f1.objectKey(), copiedKey);
        assertEquals("recursive copy ok", readRealObject(copiedKey));
    }

    @Test
    void quotaEnforcementDeduplicationCrossAccountIsolationAndPartialCompletion() throws Exception {
        UUID owner = createUser("quota-" + UUID.randomUUID() + "@example.test", 150L);
        UUID other = createUser("other-" + UUID.randomUUID() + "@example.test", 10_000L);

        // Owner uploads 60-byte file (90 bytes available -> only ONE more 60-byte copy may fit!).
        var f = createCleanRealFile(owner, null, "big.txt", "x".repeat(60));
        UUID d1 = folderService.createFolder(owner, null, "D1").folderId();
        UUID d2 = folderService.createFolder(owner, null, "D2").folderId();

        // Concurrent copies: strictly ONE succeeds under quota, the other fails cleanly.
        CountDownLatch latch = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<FileOperationsService.OperationResultDto> c1 = pool.submit(() -> {
                await(latch);
                return ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, f.fileId())), d1, "KEEP_BOTH", null);
            });
            Future<FileOperationsService.OperationResultDto> c2 = pool.submit(() -> {
                await(latch);
                return ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, f.fileId())), d2, "KEEP_BOTH", null);
            });
            latch.countDown();
            var r1 = c1.get(15, TimeUnit.SECONDS);
            var r2 = c2.get(15, TimeUnit.SECONDS);
            int winners = ("COMPLETED".equals(r1.operationState()) ? 1 : 0) + ("COMPLETED".equals(r2.operationState()) ? 1 : 0);
            assertEquals(1, winners, "Strictly one concurrent copy may succeed within quota");
            assertEquals(120L, getActiveBytes(owner));
        } finally {
            pool.shutdownNow();
        }

        // Cross-account isolation: owner cannot move/copy/delete other's file.
        var otherFile = createCleanRealFile(other, null, "secret.txt", "private");
        var cross = ops.moveItems(owner, List.of(new OperationTarget(EntryType.FILE, otherFile.fileId())), d1, "KEEP_BOTH", null);
        assertEquals("FAILED", cross.operationState());
        assertThrows(ApiException.class, () -> ops.getOperation(other, cross.operationId()));

        // Partial completion: valid file + foreign file in one bulk delete.
        var partial = ops.bulkSoftDelete(owner, List.of(
                new OperationTarget(EntryType.FILE, f.fileId()),
                new OperationTarget(EntryType.FILE, otherFile.fileId())));
        assertEquals("PARTIALLY_COMPLETED", partial.operationState());
        assertEquals(1, partial.completedItems());
        assertEquals(1, partial.failedItems());

        // Deduplicate parent folder + descendant file selection (counts as 1 item).
        UUID parent = folderService.createFolder(owner, null, "Parent").folderId();
        var nested = createCleanRealFile(owner, parent, "inside.txt", "hi");
        var bulkDel = ops.bulkSoftDelete(owner, List.of(
                new OperationTarget(EntryType.FOLDER, parent),
                new OperationTarget(EntryType.FILE, nested.fileId())));
        assertEquals(1, bulkDel.totalItems(), "Descendant file must be deduplicated under selected parent folder");
        assertEquals("COMPLETED", bulkDel.operationState());

        // Bulk restore restores parent cleanly.
        var bulkRes = ops.bulkRestore(owner, List.of(
                new OperationTarget(EntryType.FOLDER, parent),
                new OperationTarget(EntryType.FILE, f.fileId())));
        assertEquals("COMPLETED", bulkRes.operationState());
        assertEquals(2, bulkRes.completedItems());
    }

    @Test
    void copyFailureOnMissingSourceObjectCompensatesQuotaAndCancelEnforcesOwnership() {
        UUID owner = createUser("failcomp-" + UUID.randomUUID() + "@example.test", 10_000L);
        UUID other = createUser("failother-" + UUID.randomUUID() + "@example.test", 10_000L);
        UUID dest = folderService.createFolder(owner, null, "DestFail").folderId();

        // Create metadata pointing to an object key that does NOT exist in real SeaweedFS.
        String missingKey = "missing/" + owner + "/" + UUID.randomUUID();
        byte[] dummy = "placeholder".getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(dummy);
        var pending = tx.execute(s -> fileLifecycleService.createPendingFileAndVersion(
                owner, null, "ghost.txt", dummy.length, "text/plain", sha));
        assertNotNull(pending);
        tx.executeWithoutResult(s -> {
            jdbcTemplate.update("UPDATE file_versions SET object_key = ? WHERE version_id = ?", missingKey, pending.versionId());
            fileLifecycleService.finalizeSimpleUpload(owner, pending.fileId(), pending.versionId(), sha);
            fileLifecycleService.recordScanClean(owner, pending.versionId(), Instant.now(), "test-clamav", Instant.now());
            jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = ? WHERE user_id = ?", dummy.length, owner);
        });

        var failed = ops.copyItems(owner, List.of(new OperationTarget(EntryType.FILE, pending.fileId())),
                dest, "KEEP_BOTH", null);
        assertEquals("FAILED", failed.operationState());
        assertEquals("STORAGE_COPY_FAILED", failed.items().get(0).errorCode());

        // Quota reserved_bytes must be back to 0 and active_bytes must remain strictly the source size (no leak!).
        var q = jdbcTemplate.queryForMap(
                "SELECT active_bytes, reserved_bytes FROM storage_quotas WHERE user_id = ?", owner);
        assertEquals((long) dummy.length, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("reserved_bytes")).longValue());

        // Cross-account cancelOperation must throw 404.
        assertThrows(ApiException.class, () -> ops.cancelOperation(other, failed.operationId()));
        assertDoesNotThrow(() -> ops.cancelOperation(owner, failed.operationId()));
    }

    // --- Helpers ---

    private record RealFile(UUID fileId, UUID versionId, String objectKey, long sizeBytes) {}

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
        return new RealFile(pending.fileId(), pending.versionId(), pending.objectKey(), bytes.length);
    }

    private UUID createQuarantinedFile(UUID owner, UUID folderId, String name, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(bytes);
        var pending = tx.execute(s -> fileLifecycleService.createPendingFileAndVersion(
                owner, folderId, name, bytes.length, "text/plain", sha));
        assertNotNull(pending);
        return pending.fileId();
    }

    private String readRealObject(String key) {
        var res = storagePort.getObject(key);
        assertTrue(res.isSuccess(), "Expected real SeaweedFS object to exist: " + key + " outcome=" + res.outcome());
        try (var handle = res.value()) {
            return new String(handle.inputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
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
