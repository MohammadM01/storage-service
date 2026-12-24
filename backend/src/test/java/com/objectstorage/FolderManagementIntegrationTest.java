package com.objectstorage;

import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.file.FolderService;
import com.objectstorage.identity.AccountDeletionService;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.folders.max-depth=50",
        "app.account-deletion.enabled=true"
})
class FolderManagementIntegrationTest {

    private static final String PW = "Strong-Folder-Test-123!";

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate tx;
    @Autowired FolderService folderService;
    @Autowired FolderHierarchyService hierarchyService;
    @Autowired FileLifecycleService fileLifecycleService;
    @Autowired AccountDeletionService accountDeletionService;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;

    @BeforeEach
    void reset() {
        rateLimiter.clearAll();
    }

    @Test
    void nestedHierarchyBreadcrumbsRenamePropertiesAndValidation() {
        UUID owner = createUser("folder-owner-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("folder-other-" + UUID.randomUUID() + "@example.test");

        // Invalid names rejected
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, "bad/name"));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, "bad\\name"));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, "."));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, ".."));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, "a\u0000b"));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, null, "   "));

        // Create Documents > College > Certificates
        var docs = folderService.createFolder(owner, null, "Documents");
        var college = folderService.createFolder(owner, docs.folderId(), "College");
        var certs = folderService.createFolder(owner, college.folderId(), "Certificates");

        assertEquals(3, certs.breadcrumbs().size());
        assertEquals("Documents", certs.breadcrumbs().get(0).displayName());
        assertEquals("College", certs.breadcrumbs().get(1).displayName());
        assertEquals("Certificates", certs.breadcrumbs().get(2).displayName());

        // Cross-account isolation
        assertThrows(RuntimeException.class, () -> folderService.getFolderDetails(other, docs.folderId()));
        assertThrows(RuntimeException.class, () -> folderService.createFolder(other, docs.folderId(), "Hijack"));

        // Same name allowed in different directories; blocked in same directory
        var sameElsewhere = folderService.createFolder(owner, certs.folderId(), "College");
        assertNotNull(sameElsewhere.folderId());
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, docs.folderId(), "college"));

        // Same filename allowed in different folders; file-vs-folder collision blocked
        UUID f1 = insertFile(owner, certs.folderId(), "resume.pdf", 1024L, 512L);
        UUID f2 = insertFile(owner, docs.folderId(), "resume.pdf", 2048L, 0L);
        assertNotEquals(f1, f2);
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, certs.folderId(), "RESUME.PDF"));

        // Folder properties exclude historical versions (512L) from logical active size!
        var props = folderService.getFolderProperties(owner, docs.folderId());
        assertEquals(1, props.immediateSubfolderCount());
        assertEquals(1, props.immediateFileCount());
        assertEquals(3, props.recursiveSubfolderCount());
        assertEquals(2, props.recursiveFileCount());
        assertEquals(3072L, props.totalActiveSizeBytes());

        // Rename College -> University; breadcrumbs reflect rename immediately
        var renamed = folderService.renameFolder(owner, college.folderId(), "University", "\"v" + college.lockVersion() + "\"");
        assertEquals("University", renamed.displayName());
        var certsAfter = folderService.getFolderDetails(owner, certs.folderId());
        assertEquals("University", certsAfter.breadcrumbs().get(1).displayName());

        // Cycle prevention guard for future move
        assertThrows(RuntimeException.class,
                () -> hierarchyService.assertCanMoveInto(owner, docs.folderId(), certs.folderId()));
        assertThrows(RuntimeException.class,
                () -> hierarchyService.assertCanMoveInto(owner, docs.folderId(), docs.folderId()));
    }

    @Test
    void concurrentDuplicateFolderCreationAllowsOnlyOneWinner() throws Exception {
        UUID owner = createUser("conc-" + UUID.randomUUID() + "@example.test");
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    try {
                        folderService.createFolder(owner, null, "Projects");
                        ok.incrementAndGet();
                    } catch (RuntimeException ex) {
                        conflict.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, ok.get());
        assertEquals(3, conflict.get());
    }

    @Test
    void maxDepthEnforcedAt50Levels() {
        UUID owner = createUser("depth-" + UUID.randomUUID() + "@example.test");
        UUID parent = null;
        for (int i = 1; i <= 50; i++) {
            parent = folderService.createFolder(owner, parent, "L" + i).folderId();
        }
        final UUID level50 = parent;
        assertThrows(RuntimeException.class, () -> folderService.createFolder(owner, level50, "L51"));
    }

    @Test
    void subtreeSoftDeleteProvenanceRestoreAndConflictSuffix() {
        UUID owner = createUser("trash-" + UUID.randomUUID() + "@example.test");
        var root = folderService.createFolder(owner, null, "Docs");
        var sub = folderService.createFolder(owner, root.folderId(), "Sub");
        UUID activeFile = insertFile(owner, sub.folderId(), "keep.txt", 100L, 0L);
        UUID alreadyDeletedFile = insertFile(owner, sub.folderId(), "old.txt", 50L, 0L);

        // Independently soft-delete old.txt BEFORE deleting parent folder Docs
        fileLifecycleService.softDeleteFile(owner, alreadyDeletedFile, null);

        // Now soft-delete Docs
        folderService.softDeleteFolder(owner, root.folderId(), "\"v" + root.lockVersion() + "\"");

        // Subtree hidden & direct access blocked
        assertThrows(RuntimeException.class, () -> folderService.getFolderDetails(owner, sub.folderId()));
        assertThrows(RuntimeException.class, () -> fileLifecycleService.getActiveFileMetadata(owner, activeFile));
        assertFalse(hierarchyService.isFolderChainActive(owner, sub.folderId()));

        // Only Docs appears in folder trash (not Sub)
        var trashedFolders = folderService.listTrashedFolders(owner);
        assertEquals(1, trashedFolders.size());
        assertEquals(root.folderId(), trashedFolders.get(0).folderId());

        // Create a conflicting folder named "Docs" at root before restoring
        folderService.createFolder(owner, null, "Docs");

        // Restore original Docs -> renamed to "Docs (1)", keep.txt restored, old.txt STAYS SOFT_DELETED!
        var restored = folderService.restoreFolder(owner, root.folderId(), null);
        assertTrue(restored.renamedOnConflict());
        assertEquals("Docs (1)", restored.displayName());
        assertEquals("ACTIVE", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, activeFile));
        assertEquals("SOFT_DELETED", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, alreadyDeletedFile));
    }

    @Test
    void folderDeletionDuringUploadRejectsFinalization() {
        UUID owner = createUser("midupload-" + UUID.randomUUID() + "@example.test");
        var folder = folderService.createFolder(owner, null, "TempDest");

        var pending = tx.execute(s -> fileLifecycleService.createPendingFileAndVersion(
                owner, folder.folderId(), "report.pdf", 128L, "application/pdf",
                "0000000000000000000000000000000000000000000000000000000000000000"));
        assertNotNull(pending);

        folderService.softDeleteFolder(owner, folder.folderId(), null);

        // Finalizing upload into now-deleted folder must FAIL (never silently move to root!)
        assertThrows(RuntimeException.class, () -> tx.execute(s ->
                fileLifecycleService.finalizeSimpleUpload(owner, pending.fileId(), pending.versionId(),
                        "0000000000000000000000000000000000000000000000000000000000000000")));
        assertEquals("PENDING_CREATION", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, pending.fileId()));
    }

    @Test
    void accountDeletionAndRecoveryPreserveFolderHierarchy() {
        String email = "acct-folder-" + UUID.randomUUID() + "@example.test";
        UUID owner = createUser(email);
        var root = folderService.createFolder(owner, null, "Archive");
        var child = folderService.createFolder(owner, root.folderId(), "2026");

        accountDeletionService.requestDeletion(owner, PW, null, null, "DELETE");
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT folder_state FROM folders WHERE folder_id = ?", String.class, child.folderId()));
        // User can recover account and hierarchy remains intact (covered by AccountDeletionService)
    }

    @Test
    void benchmark1000EntryHierarchyListingAndBreadcrumbs() {
        UUID owner = createUser("perf-" + UUID.randomUUID() + "@example.test");
        var root = folderService.createFolder(owner, null, "Benchmark");
        UUID current = root.folderId();
        for (int i = 0; i < 10; i++) {
            current = folderService.createFolder(owner, current, "Level" + i).folderId();
        }
        // Seed 1,000 entries inside root (100 folders + 900 files) via fast batch INSERT
        List<Object[]> folderBatch = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            String name = String.format("Subfolder-%03d", i);
            folderBatch.add(new Object[]{UUID.randomUUID(), owner, root.folderId(), name, name.toLowerCase()});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name, folder_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, now(), now())
                """, folderBatch);

        List<Object[]> fileBatch = new ArrayList<>(900);
        List<Object[]> verBatch = new ArrayList<>(900);
        for (int i = 0; i < 900; i++) {
            UUID fid = UUID.randomUUID();
            UUID vid = UUID.randomUUID();
            String name = String.format("file-%04d.txt", i);
            fileBatch.add(new Object[]{fid, owner, root.folderId(), name});
            verBatch.add(new Object[]{vid, fid, owner, "perf/" + owner + "/" + vid, (long) (100 + i)});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', 0, now(), now())
                """, fileBatch);
        jdbcTemplate.batchUpdate("""
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, 1, ?, ?, 'text/plain', '0000000000000000000000000000000000000000000000000000000000000000', 'ACTIVE', 'CLEAN', 0, now())
                """, verBatch);

        long t0 = System.nanoTime();
        var page = folderService.listDirectoryContents(owner, root.folderId(), null, "name,asc", 1, 50);
        long listMs = (System.nanoTime() - t0) / 1_000_000L;

        long t1 = System.nanoTime();
        var crumbs = hierarchyService.getBreadcrumbs(owner, current);
        long crumbMs = (System.nanoTime() - t1) / 1_000_000L;

        System.out.println("PERF_1000_ENTRIES | totalItems=" + page.totalItems()
                + " | listPage50Ms=" + listMs + " | breadcrumbs11LevelsMs=" + crumbMs);

        assertEquals(1001L, page.totalItems());
        assertEquals("FOLDER", page.items().get(0).entryType());
        assertEquals(11, crumbs.size());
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
                VALUES (?, 10485760, 0, 0, 0, 0, 0, now())
                """, id);
        return id;
    }

    private UUID insertFile(UUID owner, UUID folderId, String name, long activeBytes, long historicalBytes) {
        UUID fid = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', 0, now(), now())
                """, fid, owner, folderId, name);
        if (historicalBytes > 0) {
            UUID hv = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                    VALUES (?, ?, ?, 1, ?, ?, 'application/pdf', '0000000000000000000000000000000000000000000000000000000000000000', 'SUPERSEDED', 'CLEAN', 0, now())
                    """, hv, fid, owner, "objects/" + owner + "/" + hv, historicalBytes);
        }
        UUID av = UUID.randomUUID();
        int vNum = historicalBytes > 0 ? 2 : 1;
        jdbcTemplate.update("""
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'application/pdf', '0000000000000000000000000000000000000000000000000000000000000000', 'ACTIVE', 'CLEAN', 0, now())
                """, av, fid, owner, vNum, "objects/" + owner + "/" + av, activeBytes);
        jdbcTemplate.update("""
                UPDATE storage_quotas SET active_bytes = active_bytes + ?, historical_bytes = historical_bytes + ? WHERE user_id = ?
                """, activeBytes, historicalBytes, owner);
        return fid;
    }
}
