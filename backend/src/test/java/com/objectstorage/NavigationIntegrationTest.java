package com.objectstorage;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FolderService;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.navigation.NavigationService;
import com.objectstorage.navigation.NavigationService.AccessSource;
import com.objectstorage.navigation.NavigationService.BulkStarItem;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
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

/**
 * Phase 15 comprehensive integration tests + 1,000-entry performance benchmark against real
 * PostgreSQL 17 Testcontainer covering stars, recent access, pinned folders, preferences,
 * Quick Access, concurrency, lifecycle integration, cross-account isolation, quarantine gating,
 * and zero quota impact.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.bulk.worker-enabled=false",
        "app.account-deletion.enabled=true",
        "app.account-deletion.recovery-window-days=7",
        "app.navigation.max-pinned-folders=10",
        "app.navigation.max-recent-items=500",
        "app.navigation.recent-retention-days=90"
})
class NavigationIntegrationTest {

    private static final String PW = "Strong-P15-Nav-123!";
    private static final String SHA_ZERO = "0000000000000000000000000000000000000000000000000000000000000000";

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate tx;
    @Autowired NavigationService navigationService;
    @Autowired FolderService folderService;
    @Autowired FileLifecycleService fileLifecycleService;
    @Autowired AccountDeletionService accountDeletionService;
    @Autowired PasswordHasher passwordHasher;

    @Test
    void starsSupportFilesFoldersBulkConcurrencyRenameAndNeverGrantAccessOrMutateTimestamps() throws Exception {
        UUID owner = createUser("p15-star-" + UUID.randomUUID() + "@example.test");
        UUID other = createUser("p15-other-" + UUID.randomUUID() + "@example.test");

        UUID folder = folderService.createFolder(owner, null, "Projects").folderId();
        UUID childFile = insertActiveFile(owner, folder, "spec.txt", 128L, "CLEAN");
        UUID copyFile = insertActiveFile(owner, folder, "spec-copy.txt", 128L, "CLEAN");
        Instant originalUpdatedAt = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM files WHERE file_id = ?", Timestamp.class, childFile).toInstant();

        // Cross-account star MUST fail cleanly with 404.
        assertThrows(ApiException.class, () -> navigationService.starItem(other, "FILE", childFile));
        assertThrows(ApiException.class, () -> navigationService.starItem(other, "FOLDER", folder));

        // Concurrent duplicate star requests converge idempotently to exactly 1 row.
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    await(start);
                    navigationService.starItem(owner, "FILE", childFile);
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_stars WHERE user_id = ? AND item_type = 'FILE' AND item_id = ?",
                Long.class, owner, childFile));

        // Starring parent folder does NOT star descendants or sibling copies.
        navigationService.starItem(owner, "FOLDER", folder);
        var starred = navigationService.listStarred(owner, "ALL", null, "starredAt,desc", 1, 20);
        assertEquals(2L, starred.totalItems()); // folder + childFile only (NOT copyFile!)

        // Star action must NEVER mutate file's content modification timestamp or quota.
        Instant afterStarUpdatedAt = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM files WHERE file_id = ?", Timestamp.class, childFile).toInstant();
        assertEquals(originalUpdatedAt, afterStarUpdatedAt);
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, owner));

        // Rename preserves star & displays live name.
        folderService.renameFolder(owner, folder, "ProjectsRenamed", null);
        var afterRename = navigationService.listStarred(owner, "FOLDER", "ProjectsRenamed", "name,asc", 1, 10);
        assertEquals(1, afterRename.items().size());
        assertEquals("ProjectsRenamed", afterRename.items().get(0).displayName());

        // Directory listing includes starred boolean inline (zero N+1).
        var listing = folderService.listDirectoryContents(owner, folder, null, "name,asc", 1, 20);
        var childRow = listing.items().stream().filter(i -> i.id().equals(childFile)).findFirst().orElseThrow();
        var copyRow = listing.items().stream().filter(i -> i.id().equals(copyFile)).findFirst().orElseThrow();
        assertTrue(childRow.starred());
        assertFalse(copyRow.starred());

        // Bulk unstar ignores cross-account IDs safely.
        var bulk = navigationService.bulkSetStar(owner, "UNSTAR", List.of(
                new BulkStarItem("FILE", childFile),
                new BulkStarItem("FOLDER", folder),
                new BulkStarItem("FILE", UUID.randomUUID())));
        assertEquals(2, bulk.updatedCount());
        assertEquals(1, bulk.skippedCount());
        assertEquals(0L, navigationService.listStarred(owner, "ALL", null, "starredAt,desc", 1, 20).totalItems());
    }

    @Test
    void recentDeduplicatesProtectsStaleTimestampsRespectsTrackingAndQuarantine() {
        UUID owner = createUser("p15-rec-" + UUID.randomUUID() + "@example.test");
        UUID f1 = insertActiveFile(owner, null, "alpha.txt", 64L, "CLEAN");
        UUID f2 = insertActiveFile(owner, null, "beta.txt", 64L, "CLEAN");
        UUID quarantined = insertActiveFile(owner, null, "quar.txt", 64L, "PENDING_SCAN");

        // Quarantined file CANNOT be starred or recorded in Recent.
        assertThrows(ApiException.class, () -> navigationService.starItem(owner, "FILE", quarantined));
        navigationService.recordMeaningfulAccess(owner, quarantined, AccessSource.DETAILS_VIEW);
        assertEquals(0L, navigationService.listRecent(owner, 1, 20).totalItems());

        Instant tNew = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Instant tOld = tNew.minus(Duration.ofMinutes(10));
        navigationService.recordMeaningfulAccessAt(owner, f1, AccessSource.DOWNLOAD_REQUEST, tNew);
        // Stale concurrent timestamp MUST NOT overwrite newer access timestamp or source!
        navigationService.recordMeaningfulAccessAt(owner, f1, AccessSource.DETAILS_VIEW, tOld);

        var recent = navigationService.listRecent(owner, 1, 20);
        assertEquals(1L, recent.totalItems());
        assertEquals(tNew, recent.items().get(0).lastAccessedAt());
        assertEquals("DOWNLOAD_REQUEST", recent.items().get(0).lastAccessSource());

        // Disabling tracking stops recording new entries; clearing removes existing.
        navigationService.updatePreferences(owner, false, null, null);
        navigationService.recordMeaningfulAccess(owner, f2, AccessSource.DOWNLOAD_URL);
        assertEquals(1L, navigationService.listRecent(owner, 1, 20).totalItems());

        navigationService.removeRecentFile(owner, f1);
        assertEquals(0L, navigationService.listRecent(owner, 1, 20).totalItems());

        navigationService.updatePreferences(owner, true, null, null);
        navigationService.recordMeaningfulAccess(owner, f2, AccessSource.VERSION_ACCESS);
        assertEquals(1L, navigationService.listRecent(owner, 1, 20).totalItems());
        assertEquals(1, navigationService.clearRecentHistory(owner));
        assertEquals(0L, navigationService.listRecent(owner, 1, 20).totalItems());

        // 90-day retention cleanup removes strictly expired rows.
        jdbcTemplate.update(
                "INSERT INTO user_recent_files (user_id, file_id, last_accessed_at, last_access_source) VALUES (?, ?, ?, 'DETAILS_VIEW')",
                owner, f1, Timestamp.from(Instant.now().minus(Duration.ofDays(100))));
        assertEquals(1, navigationService.cleanupExpiredRecentAccessBatch());
    }

    @Test
    void pinnedFoldersEnforceConcurrentLimit10ReorderPersistAndRespectTrashRestorePurge() throws Exception {
        UUID owner = createUser("p15-pin-" + UUID.randomUUID() + "@example.test");
        List<UUID> folders = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            folders.add(folderService.createFolder(owner, null, "Pin" + String.format("%02d", i)).folderId());
        }

        // 12 concurrent pin requests MUST allow strictly 10 winners and reject 2!
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger limited = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID fid : folders) {
                futures.add(pool.submit(() -> {
                    await(start);
                    try {
                        navigationService.pinFolder(owner, fid);
                        ok.incrementAndGet();
                    } catch (ApiException ex) {
                        if ("PIN_LIMIT_EXCEEDED".equals(ex.getErrorCode())) limited.incrementAndGet();
                        else throw ex;
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(10, ok.get());
        assertEquals(2, limited.get());

        // Reorder persists accurately.
        var before = navigationService.listPinnedFolders(owner);
        UUID first = before.get(0).folderId();
        UUID second = before.get(1).folderId();
        List<UUID> swapped = new ArrayList<>(before.stream().map(NavigationService.PinnedFolderDto::folderId).toList());
        swapped.set(0, second);
        swapped.set(1, first);
        var after = navigationService.reorderPinnedFolders(owner, swapped);
        assertEquals(second, after.get(0).folderId());
        assertEquals(first, after.get(1).folderId());

        // Soft-deleting pinned folder hides it immediately; restoring brings it back in order!
        folderService.softDeleteFolder(owner, second, null);
        assertFalse(navigationService.listPinnedFolders(owner).stream().anyMatch(p -> p.folderId().equals(second)));
        folderService.restoreFolder(owner, second, null);
        assertTrue(navigationService.listPinnedFolders(owner).stream().anyMatch(p -> p.folderId().equals(second)));

        // Trashed ancestor hides starred child file inside it from Starred & Quick Access.
        UUID childFile = insertActiveFile(owner, second, "inside.txt", 32L, "CLEAN");
        navigationService.starItem(owner, "FILE", childFile);
        navigationService.recordMeaningfulAccess(owner, childFile, AccessSource.DETAILS_VIEW);
        folderService.softDeleteFolder(owner, second, null);
        assertEquals(0L, navigationService.listStarred(owner, "FILE", null, "starredAt,desc", 1, 20).totalItems());
        assertEquals(0L, navigationService.listRecent(owner, 1, 20).totalItems());
        folderService.restoreFolder(owner, second, null);
        assertEquals(1L, navigationService.listStarred(owner, "FILE", null, "starredAt,desc", 1, 20).totalItems());

        // Account permanent purge cleans ALL personal navigation metadata safely once physical cleanup completes.
        navigationService.updatePreferences(owner, false, true, true);
        accountDeletionService.requestDeletion(owner, PW, null, null, "DELETE");
        Instant past = Instant.now().minus(Duration.ofDays(8));
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(past.minus(Duration.ofDays(7))), Timestamp.from(past), owner);
        // Simulate confirmed physical object deletion (no S3 bean in PG-only test) so finalizePurge() completes cleanly.
        jdbcTemplate.update("UPDATE file_versions SET version_state = 'PURGED', purged_at = GREATEST(created_at, now()) WHERE owner_user_id = ?", owner);
        jdbcTemplate.update("UPDATE files SET file_state = 'PURGED' WHERE owner_user_id = ?", owner);
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = 0, historical_bytes = 0, recycle_bin_bytes = 0, pending_cleanup_bytes = 0, reserved_bytes = 0 WHERE user_id = ?", owner);
        var purgeRes = accountDeletionService.sweepAndPurgeDueAccounts();
        assertTrue(purgeRes.accountsPurged() >= 1);
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_stars WHERE user_id = ?", Long.class, owner));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_recent_files WHERE user_id = ?", Long.class, owner));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_pinned_folders WHERE user_id = ?", Long.class, owner));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_navigation_preferences WHERE user_id = ?", Long.class, owner));
    }

    @Test
    void benchmark1000MetadataEntriesMeasuresStarredRecentAndQuickAccessTimings() {
        UUID owner = createUser("p15-bench-" + UUID.randomUUID() + "@example.test");
        UUID rootFolder = folderService.createFolder(owner, null, "BenchRoot").folderId();
        navigationService.pinFolder(owner, rootFolder);

        // Bulk-insert 1,000 disposable active files + 500 stars + 500 recent accesses.
        Instant base = Instant.now().minus(Duration.ofHours(20));
        List<Object[]> fileArgs = new ArrayList<>(1000);
        List<Object[]> verArgs = new ArrayList<>(1000);
        List<Object[]> starArgs = new ArrayList<>(500);
        List<Object[]> recentArgs = new ArrayList<>(500);
        for (int i = 0; i < 1000; i++) {
            UUID fid = UUID.randomUUID();
            UUID vid = UUID.randomUUID();
            Timestamp ts = Timestamp.from(base.plusSeconds(i));
            fileArgs.add(new Object[]{fid, owner, rootFolder, "bench-" + String.format("%04d", i) + ".txt", ts, ts});
            verArgs.add(new Object[]{vid, fid, owner, "objects/" + owner + "/" + vid, 64L, SHA_ZERO, ts});
            if (i < 500) {
                starArgs.add(new Object[]{UUID.randomUUID(), owner, "FILE", fid, ts});
                recentArgs.add(new Object[]{owner, fid, ts, "DETAILS_VIEW"});
            }
        }
        jdbcTemplate.batchUpdate(
                "INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at) VALUES (?, ?, ?, ?, 'ACTIVE', 0, ?, ?)",
                fileArgs);
        jdbcTemplate.batchUpdate(
                "INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at) VALUES (?, ?, ?, 1, ?, ?, 'text/plain', ?, 'ACTIVE', 'CLEAN', 0, ?)",
                verArgs);
        jdbcTemplate.batchUpdate(
                "INSERT INTO user_stars (star_id, user_id, item_type, item_id, created_at) VALUES (?, ?, ?, ?, ?)",
                starArgs);
        jdbcTemplate.batchUpdate(
                "INSERT INTO user_recent_files (user_id, file_id, last_accessed_at, last_access_source) VALUES (?, ?, ?, ?)",
                recentArgs);

        // Warm-up once to avoid measuring first-time Hibernate/PG plan cache cold start.
        navigationService.listStarred(owner, "ALL", null, "starredAt,desc", 1, 20);
        navigationService.listRecent(owner, 1, 20);
        navigationService.getQuickAccess(owner);

        long t0 = System.nanoTime();
        var s = navigationService.listStarred(owner, "ALL", null, "starredAt,desc", 1, 20);
        long starredMs = (System.nanoTime() - t0) / 1_000_000L;

        long t1 = System.nanoTime();
        var r = navigationService.listRecent(owner, 1, 20);
        long recentMs = (System.nanoTime() - t1) / 1_000_000L;

        long t2 = System.nanoTime();
        var q = navigationService.getQuickAccess(owner);
        long quickMs = (System.nanoTime() - t2) / 1_000_000L;

        assertEquals(500L, s.totalItems());
        assertEquals(500L, r.totalItems());
        assertEquals(1, q.pinnedFolders().size());
        assertEquals(6, q.recentFiles().size());
        assertEquals(6, q.recentlyModifiedFiles().size());
        System.out.printf("P15_BENCHMARK_1000 starredMs=%d recentMs=%d quickAccessMs=%d%n", starredMs, recentMs, quickMs);
    }

    private UUID insertActiveFile(UUID owner, UUID folderId, String name, long size, String scanStatus) {
        UUID fid = UUID.randomUUID();
        UUID vid = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                "INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at) VALUES (?, ?, ?, ?, 'ACTIVE', 0, ?, ?)",
                fid, owner, folderId, name, now, now);
        jdbcTemplate.update(
                "INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at) VALUES (?, ?, ?, 1, ?, ?, 'text/plain', ?, 'ACTIVE', ?, 0, ?)",
                vid, fid, owner, "objects/" + owner + "/" + vid, size, SHA_ZERO, scanStatus, now);
        if ("CLEAN".equals(scanStatus)) {
            jdbcTemplate.update(
                    "UPDATE storage_quotas SET active_bytes = active_bytes + ? WHERE user_id = ?",
                    size, owner);
        }
        return fid;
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
        try { latch.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
