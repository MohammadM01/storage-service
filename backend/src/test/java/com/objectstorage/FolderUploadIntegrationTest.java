package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.RelativePathValidator;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FolderService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 14 integration tests against real PostgreSQL 17 Testcontainer covering batch directory
 * creation, idempotency, relative path security validation, Unicode NFC names, max depth,
 * MERGE / KEEP_BOTH / SKIP conflict policies, file-vs-folder collision safety, concurrent folder
 * ensure, empty-folder cleanup safety, and cross-account isolation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.bulk.worker-enabled=false",
        "app.folders.max-depth=50"
})
class FolderUploadIntegrationTest {

    private static final String PW = "Strong-P14-Test-123!";
    private static final String SHA_ZERO = "0000000000000000000000000000000000000000000000000000000000000000";

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate tx;
    @Autowired FolderService folderService;
    @Autowired FileLifecycleService fileLifecycleService;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;

    @BeforeEach
    void reset() {
        rateLimiter.clearAll();
    }

    @Test
    void relativePathValidatorRejectsMaliciousAndInvalidPaths() {
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("/etc/passwd", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("\\windows\\system32", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("C:/Users/secret", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("\\\\server\\share", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a/../b", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a/./b", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a\\b", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a\0b/c", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a//b", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("a/b/", 50));
        assertThrows(ApiException.class, () -> RelativePathValidator.validate("", 50));

        // Depth > 50 rejected cleanly.
        String tooDeep = "d/".repeat(50) + "leaf";
        assertThrows(ApiException.class, () -> RelativePathValidator.validate(tooDeep, 50));

        // Valid nested Unicode path passes cleanly.
        var ok = RelativePathValidator.validate("Projets/Café/2026", 50);
        assertEquals(3, ok.depth());
        assertEquals("Projets/Café/2026", ok.canonicalDisplayPath());
    }

    @Test
    void ensureFolderPathsCreatesNestedHierarchyEmptyFoldersAndIsIdempotent() {
        UUID owner = createUser("fup-nested-" + UUID.randomUUID() + "@example.test");

        List<String> paths = List.of(
                "Workspace/Docs/Reports",
                "Workspace/EmptyFolder",
                "Workspace/Café"
        );
        var first = folderService.ensureFolderPaths(owner, null, paths, List.of(), "MERGE", false);
        assertEquals(3, first.mappings().size());
        assertTrue(first.createdFolderIds().size() >= 4); // Workspace + Docs + Reports + EmptyFolder + Café
        assertTrue(first.skippedPaths().isEmpty());

        // Re-running with MERGE is strictly idempotent: zero new folders created, identical IDs returned!
        var second = folderService.ensureFolderPaths(owner, null, paths, List.of(), "MERGE", false);
        assertTrue(second.createdFolderIds().isEmpty());
        assertTrue(second.mappings().stream().allMatch(FolderService.EnsureFolderPathResult::merged));
        assertEquals(first.mappings().get(0).folderId(), second.mappings().get(0).folderId());
    }

    @Test
    void conflictPoliciesMergeKeepBothSkipAndPreflightZeroSideEffects() {
        UUID owner = createUser("fup-conflict-" + UUID.randomUUID() + "@example.test");
        UUID existing = folderService.createFolder(owner, null, "Photos").folderId();
        UUID existingFile = tx.execute(s -> {
            var p = fileLifecycleService.createPendingFileAndVersion(owner, null, "Notes", 32L, "text/plain", SHA_ZERO);
            fileLifecycleService.finalizeSimpleUpload(owner, p.fileId(), p.versionId(), SHA_ZERO);
            return p.fileId();
        });
        assertNotNull(existingFile);

        // Preflight conflict check MUST report conflicts without creating ANY folder!
        var preflight = folderService.ensureFolderPaths(
                owner, null, List.of("Photos/Vacation", "FreshDir"), List.of("Notes"), "MERGE", true);
        assertTrue(preflight.createdFolderIds().isEmpty());
        assertTrue(preflight.existingTopLevelFolderConflicts().contains("Photos"));
        assertTrue(preflight.existingRootFileConflicts().contains("Notes"));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id = ?", Long.class, owner));

        // KEEP_BOTH creates "Photos (1)" and nests "Vacation" inside it, leaving original untouched.
        var kept = folderService.ensureFolderPaths(owner, null, List.of("Photos/Vacation"), List.of(), "KEEP_BOTH", false);
        assertNotEquals(existing, kept.mappings().get(0).folderId());
        assertEquals("Vacation", kept.mappings().get(0).displayName());

        // SKIP skips existing folder subtree entirely.
        var skipped = folderService.ensureFolderPaths(owner, null, List.of("Photos/SkipChild"), List.of(), "SKIP", false);
        assertTrue(skipped.skippedPaths().contains("Photos/SkipChild"));
        assertTrue(skipped.mappings().get(0).skipped());

        // MERGE against an existing FILE rejects cleanly (never overwrites file with folder!).
        assertThrows(ApiException.class, () ->
                folderService.ensureFolderPaths(owner, null, List.of("Notes"), List.of(), "MERGE", false));
    }

    @Test
    void cleanupEmptyFoldersDeletesOnlyOwnedEmptyFoldersAndPreservesNonEmpty() {
        UUID owner = createUser("fup-clean-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("fup-other-" + UUID.randomUUID() + "@example.test");

        var batch = folderService.ensureFolderPaths(
                owner, null, List.of("CancelRoot/NonEmpty", "CancelRoot/EmptyLeaf/DeepEmpty"), List.of(), "MERGE", false);
        UUID nonEmptyId = batch.mappings().stream()
                .filter(m -> m.relativePath().endsWith("NonEmpty")).findFirst().orElseThrow().folderId();
        UUID otherFolder = folderService.createFolder(other, null, "ForeignEmpty").folderId();

        // Put a real file inside NonEmpty so NonEmpty AND CancelRoot MUST survive cleanup!
        tx.executeWithoutResult(s -> {
            var p = fileLifecycleService.createPendingFileAndVersion(owner, nonEmptyId, "keep.txt", 16L, "text/plain", SHA_ZERO);
            fileLifecycleService.finalizeSimpleUpload(owner, p.fileId(), p.versionId(), SHA_ZERO);
        });

        List<UUID> cleanupList = new ArrayList<>(batch.createdFolderIds());
        cleanupList.add(otherFolder); // Attempt cross-account delete (must NOT delete!)

        var cleaned = folderService.cleanupEmptyFolders(owner, batch.batchId(), cleanupList);
        assertEquals(2, cleaned.deletedCount()); // Only DeepEmpty and EmptyLeaf deleted!
        assertTrue(cleaned.skippedCount() >= 3); // CancelRoot, NonEmpty, ForeignEmpty preserved!

        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, otherFolder));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, nonEmptyId));
    }

    @Test
    void cleanupEmptyFoldersNeverDeletesPreExistingEmptyOrConcurrentlyModifiedOrOtherBatchFolders() {
        UUID owner = createUser("fup-prov-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("fup-prov-other-" + UUID.randomUUID() + "@example.test");

        // Pre-existing empty folder belonging to the SAME user — must NEVER be deleted by batch cleanup!
        UUID preExistingEmpty = folderService.createFolder(owner, null, "PreExistingEmpty").folderId();
        UUID anotherBatchFolder = folderService.ensureFolderPaths(
                owner, null, List.of("OtherBatchDir"), List.of(), "MERGE", false).createdFolderIds().get(0);

        var batch = folderService.ensureFolderPaths(
                owner, null, List.of("PreExistingEmpty/ChildInPre", "BatchCreatedRenamed", "BatchCreatedEmpty"), List.of(), "MERGE", false);

        // Concurrently rename one folder created by this batch -> lock_version increments to 1!
        UUID renamedId = batch.mappings().stream()
                .filter(m -> m.relativePath().equals("BatchCreatedRenamed"))
                .findFirst().orElseThrow().folderId();
        folderService.renameFolder(owner, renamedId, "RenamedByUser", null);

        UUID emptyCreatedId = batch.mappings().stream()
                .filter(m -> m.relativePath().equals("BatchCreatedEmpty"))
                .findFirst().orElseThrow().folderId();
        UUID childInPreId = batch.mappings().stream()
                .filter(m -> m.relativePath().equals("PreExistingEmpty/ChildInPre"))
                .findFirst().orElseThrow().folderId();

        // Cross-account caller using owner's batchId deletes ZERO folders!
        var crossCleanup = folderService.cleanupEmptyFolders(other, batch.batchId(), List.of(emptyCreatedId));
        assertEquals(0, crossCleanup.deletedCount());
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, emptyCreatedId));

        // Explicitly pass preExistingEmpty + anotherBatchFolder + renamedId + emptyCreatedId + childInPreId!
        var cleaned = folderService.cleanupEmptyFolders(
                owner, batch.batchId(), List.of(preExistingEmpty, anotherBatchFolder, renamedId, emptyCreatedId, childInPreId));
        assertEquals(2, cleaned.deletedCount()); // Strictly emptyCreatedId and childInPreId!
        assertEquals(3, cleaned.skippedCount()); // preExistingEmpty, anotherBatchFolder, renamedId all preserved!

        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, preExistingEmpty));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, anotherBatchFolder));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, renamedId));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, emptyCreatedId));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE folder_id = ?", Long.class, childInPreId));
    }

    @Test
    void multiBatchEnsureOver500PathsMaintainsConsistentKeepBothMergeAndSkip() {
        UUID owner = createUser("fup-550-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("fup-550-other-" + UUID.randomUUID() + "@example.test");

        // Existing "Photos" folder triggers KEEP_BOTH suffixing ("Photos (1)").
        UUID existingPhotos = folderService.createFolder(owner, null, "Photos").folderId();

        // Build 550 nested paths under "Photos/..." split across two ensure-batch calls.
        List<String> chunk1 = new ArrayList<>(400);
        for (int i = 0; i < 400; i++) {
            chunk1.add("Photos/Dir" + String.format("%03d", i));
        }
        List<String> chunk2 = new ArrayList<>(150);
        for (int i = 400; i < 550; i++) {
            chunk2.add("Photos/Dir" + String.format("%03d", i));
        }

        UUID batchId = UUID.randomUUID();
        var r1 = folderService.ensureFolderPaths(owner, batchId, null, chunk1, List.of(), "KEEP_BOTH", false);
        var r2 = folderService.ensureFolderPaths(owner, batchId, null, chunk2, List.of(), "KEEP_BOTH", false);

        assertEquals(batchId, r1.batchId());
        assertEquals(batchId, r2.batchId());
        // Cross-account reuse of same batchId is rejected with 404!
        assertThrows(ApiException.class, () ->
                folderService.ensureFolderPaths(other, batchId, null, List.of("Hijack"), List.of(), "MERGE", false));

        // Strictly ONE new top-level root ("Photos (1)") created alongside existing "Photos" — NO "Photos (2)"!
        Long topLevelCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND parent_folder_id IS NULL", Long.class, owner);
        assertEquals(2L, topLevelCount, "Expected only Photos and Photos (1) at root across 550 paths");

        UUID photos1Id = jdbcTemplate.queryForObject(
                "SELECT folder_id FROM folders WHERE owner_user_id = ? AND parent_folder_id IS NULL AND folder_id <> ?",
                UUID.class, owner, existingPhotos);
        Long childrenInPhotos1 = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND parent_folder_id = ?", Long.class, owner, photos1Id);
        Long childrenInOriginal = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND parent_folder_id = ?", Long.class, owner, existingPhotos);
        assertEquals(550L, childrenInPhotos1, "All 550 subfolders from both chunks must nest under Photos (1)");
        assertEquals(0L, childrenInOriginal, "Original Photos folder must remain untouched");

        // Verify SKIP policy consistency across two chunks for the same batchId.
        UUID skipBatchId = UUID.randomUUID();
        var s1 = folderService.ensureFolderPaths(owner, skipBatchId, null, List.of("Photos/SkipA"), List.of(), "SKIP", false);
        var s2 = folderService.ensureFolderPaths(owner, skipBatchId, null, List.of("Photos/SkipB"), List.of(), "SKIP", false);
        assertTrue(s1.skippedPaths().contains("Photos/SkipA"));
        assertTrue(s2.skippedPaths().contains("Photos/SkipB"));
        assertTrue(s2.createdFolderIds().isEmpty());
    }

    @Test
    void concurrentEnsureSameFolderPathsAndCrossAccountDestinationIsolation() throws Exception {
        UUID owner = createUser("fup-conc-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("fup-iso-" + UUID.randomUUID() + "@example.test");
        UUID otherRoot = folderService.createFolder(other, null, "OtherPrivate").folderId();

        // Cross-account parent destination MUST fail with 404.
        assertThrows(ApiException.class, () ->
                folderService.ensureFolderPaths(owner, otherRoot, List.of("Injected"), List.of(), "MERGE", false));

        // Ambiguous NFC case-collision rejected.
        assertThrows(ApiException.class, () ->
                folderService.ensureFolderPaths(owner, null, List.of("Docs", "docs"), List.of(), "MERGE", false));

        // Two concurrent MERGE calls creating the same nested tree converge on identical IDs!
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<FolderService.EnsureFolderBatchResult> f1 = pool.submit(() -> {
                await(start);
                return folderService.ensureFolderPaths(owner, null, List.of("Shared/Sub/Leaf"), List.of(), "MERGE", false);
            });
            Future<FolderService.EnsureFolderBatchResult> f2 = pool.submit(() -> {
                await(start);
                return folderService.ensureFolderPaths(owner, null, List.of("Shared/Sub/Leaf"), List.of(), "MERGE", false);
            });
            start.countDown();
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            assertEquals(r1.mappings().get(0).folderId(), r2.mappings().get(0).folderId());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id = ?", Long.class, owner));
    }

    private UUID createUser(String email) {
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
                ) VALUES (?, 1048576, 0, 0, 0, 0, 0, now())
                """, id);
        return id;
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

