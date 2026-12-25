package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.search.SearchModels.SearchAccessScope;
import com.objectstorage.search.SearchModels.SearchRequest;
import com.objectstorage.search.SearchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Disposable Testcontainers benchmark for Phase 20.1 Private User-to-User Sharing.
 * Measures real PostgreSQL 17 execution latency on:
 * - 1,000 directly shared items
 * - 10,000 mixed owned & shared items
 * - Deep nested folder hierarchy (depth 20)
 * - Overlapping direct + inherited folder grants
 * Strictly isolated — NEVER touches Neon.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "storage.s3.enabled=false",
        "app.cleanup.enabled=false",
        "malware.scan.enabled=false"
})
class PrivateSharingPerformanceBenchmarkTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PrivateShareService privateShareService;

    @Autowired
    private ResourceAccessService resourceAccessService;

    @Autowired
    private SearchService searchService;

    @Test
    void benchmarkSharedWithMeDeepHierarchyAndMixedSearch() {
        UUID owner = insertUser("bench-owner-" + shortId() + "@obstrix.test");
        UUID recipient = insertUser("bench-recip-" + shortId() + "@obstrix.test");
        Timestamp now = Timestamp.from(Instant.now());

        // 1. Create a 20-level deep folder hierarchy and share root at depth 1 (VIEWER) + depth 10 (DOWNLOADER)
        UUID prevFolder = null;
        UUID rootShared = null;
        UUID midShared = null;
        UUID deepLeaf = null;
        for (int depth = 1; depth <= 20; depth++) {
            UUID fid = UUID.randomUUID();
            String name = "Level" + depth;
            jdbcTemplate.update("""
                    INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                                         folder_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                    """, fid, owner, prevFolder, name, name.toLowerCase(), now, now);
            if (depth == 1) rootShared = fid;
            if (depth == 10) midShared = fid;
            if (depth == 20) deepLeaf = fid;
            prevFolder = fid;
        }
        insertFolderShare(rootShared, owner, recipient, "VIEWER", now);
        insertFolderShare(midShared, owner, recipient, "DOWNLOADER", now);

        // 2. Bulk insert 1,000 shared root files + 9,000 unshared files (10,000 total mixed!)
        jdbcTemplate.execute("CREATE TEMP TABLE IF NOT EXISTS _bench_noop (x int)");
        for (int batch = 0; batch < 10; batch++) {
            int start = batch * 1000;
            StringBuilder fileSql = new StringBuilder("INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at) VALUES ");
            StringBuilder verSql = new StringBuilder("INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, created_at) VALUES ");
            StringBuilder shareSql = new StringBuilder("INSERT INTO resource_shares (share_id, resource_type, file_id, owner_user_id, recipient_user_id, permission, revision, created_at, updated_at) VALUES ");
            boolean anyShare = false;
            for (int i = 0; i < 1000; i++) {
                int idx = start + i;
                UUID fileId = UUID.randomUUID();
                UUID verId = UUID.randomUUID();
                String name = "bench-file-" + idx + ".txt";
                if (i > 0) {
                    fileSql.append(",");
                    verSql.append(",");
                }
                fileSql.append(String.format("('%s','%s',NULL,'%s','ACTIVE',0,now(),now())", fileId, owner, name));
                verSql.append(String.format("('%s','%s','%s',1,'bench/%s',1024,'text/plain','%s','ACTIVE','CLEAN',now())",
                        verId, fileId, owner, fileId, "a".repeat(64)));
                if (idx < 1000) {
                    if (anyShare) shareSql.append(",");
                    shareSql.append(String.format("('%s','FILE','%s','%s','%s','VIEWER',0,now(),now())",
                            UUID.randomUUID(), fileId, owner, recipient));
                    anyShare = true;
                }
            }
            jdbcTemplate.execute(fileSql.toString());
            jdbcTemplate.execute(verSql.toString());
            if (anyShare) jdbcTemplate.execute(shareSql.toString());
        }

        // Measure 1: Paginated Shared with Me root listing (1,001 direct roots: 1,000 files + 1 folder)
        long t0 = System.nanoTime();
        var page = privateShareService.listSharedWithMe(recipient, null, "ALL", "shared_desc", 1, 24);
        long listMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(1001L, page.totalItems());
        assertEquals(24, page.items().size());

        // Measure 2: Deep folder (depth 20) effective access resolution with overlapping grants
        long t1 = System.nanoTime();
        var deepAccess = resourceAccessService.resolveFolderAccess(recipient, deepLeaf);
        long deepMs = (System.nanoTime() - t1) / 1_000_000L;
        assertTrue(deepAccess.isPresent());
        assertEquals(ResourceAccessService.SharePermission.DOWNLOADER, deepAccess.get().effectivePermission());
        assertEquals(20, deepAccess.get().safeBreadcrumbs().size());

        // Measure 3: Global search across 10,000 mixed files scoped to SHARED_WITH_ME (fuzzy-enabled exact top hit!)
        long t2 = System.nanoTime();
        var searchRes = searchService.search(recipient,
                new SearchRequest("bench-file-500.txt", null, null, null, 1, 24, SearchAccessScope.SHARED_WITH_ME));
        long searchMs = (System.nanoTime() - t2) / 1_000_000L;
        assertTrue(searchRes.totalItems() >= 1L);
        assertEquals("bench-file-500.txt", searchRes.items().get(0).displayName());
        assertEquals("EXACT", searchRes.items().get(0).matchKind());

        System.out.printf("BENCHMARK_P201 | sharedList1001=%dms | deepFolder20=%dms | mixedSearch10k=%dms | totalSearchHits=%d%n",
                listMs, deepMs, searchMs, searchRes.totalItems());

        // Sanity bounds to catch severe accidental regressions (not flaky micro-benchmarks).
        assertTrue(listMs < 5000, "Shared list took too long: " + listMs + "ms");
        assertTrue(deepMs < 2000, "Deep folder access took too long: " + deepMs + "ms");
        assertTrue(searchMs < 5000, "Mixed search took too long: " + searchMs + "ms");
    }

    private UUID insertUser(String email) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, approval_status, account_status,
                                   email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, '!BENCH!', 'USER', 'APPROVED', 'ACTIVE', TRUE, now(), now(), now())
                """, id, email);
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes,
                                            recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1073741824, 0, 0, 0, 0, 0, now())
                """, id);
        return id;
    }

    private void insertFolderShare(UUID folderId, UUID owner, UUID recipient, String perm, Timestamp ts) {
        jdbcTemplate.update("""
                INSERT INTO resource_shares (share_id, resource_type, folder_id, owner_user_id,
                                             recipient_user_id, permission, revision, created_at, updated_at)
                VALUES (?, 'FOLDER', ?, ?, ?, ?, 0, ?, ?)
                """, UUID.randomUUID(), folderId, owner, recipient, perm, ts, ts);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
