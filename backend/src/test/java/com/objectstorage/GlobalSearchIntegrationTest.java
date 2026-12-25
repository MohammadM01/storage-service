package com.objectstorage;

import com.objectstorage.identity.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 17 + Flyway V1-V27 integration tests & 1k/10k benchmarks for Phase 18 global search.
 * Runs exclusively against disposable Testcontainers PostgreSQL — never touches Neon.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.registration.approval-required=false",
        "app.email-verification.required=false",
        "malware.scan.enabled=true"
})
class GlobalSearchIntegrationTest {

    private static final String TEST_PASS = "Phase18-Search-Pass-99!";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setup() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldVerifyPgTrgmExtensionAndIndexesFromV27() {
        Boolean trgm = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm')",
                Boolean.class);
        assertTrue(Boolean.TRUE.equals(trgm), "V27 should enable pg_trgm");

        Integer idxCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM pg_indexes
                 WHERE indexname IN (
                     'idx_files_active_display_name_trgm',
                     'idx_folders_active_normalized_name_trgm',
                     'idx_files_active_owner_lower_name',
                     'idx_file_versions_active_clean_filter'
                 )
                """,
                Integer.class);
        assertEquals(4, idxCount);
    }

    @Test
    void shouldRankFilterPaginateIsolateAndValidateSyntaxAccurately() throws Exception {
        // 1. Anonymous rejected
        HttpClient anon = newCookieClient();
        HttpResponse<String> anonRes = postJson(anon, "/api/v1/search", "{\"query\":\"test\"}");
        assertTrue(anonRes.statusCode() == 401 || anonRes.statusCode() == 403);

        // 2. Two isolated users
        HttpClient owner = newCookieClient();
        UUID ownerId = registerAndLogin(owner, "p18-owner-" + UUID.randomUUID() + "@example.test");
        HttpClient other = newCookieClient();
        UUID otherId = registerAndLogin(other, "p18-other-" + UUID.randomUUID() + "@example.test");

        Instant now = Instant.now();
        // Hierarchy: Projects / 2026 / Reports
        UUID fProjects = insertFolder(ownerId, null, "Projects", "ACTIVE", now.minus(10, ChronoUnit.DAYS));
        UUID f2026 = insertFolder(ownerId, fProjects, "2026", "ACTIVE", now.minus(9, ChronoUnit.DAYS));
        UUID fReports = insertFolder(ownerId, f2026, "Reports", "ACTIVE", now.minus(8, ChronoUnit.DAYS));

        // Deleted ancestor chain (must NEVER appear in search results!)
        UUID fDeletedParent = insertFolder(ownerId, null, "OldArchive", "SOFT_DELETED", now.minus(20, ChronoUnit.DAYS));
        UUID fChildOfDeleted = insertFolder(ownerId, fDeletedParent, "SecretReport", "ACTIVE", now.minus(20, ChronoUnit.DAYS));
        insertFile(ownerId, fChildOfDeleted, "report-in-deleted.pdf", "application/pdf", 500_000, "ACTIVE", "CLEAN", now.minus(5, ChronoUnit.DAYS));

        // Ranking test fixtures (all active & CLEAN)
        UUID exactFile = insertFile(ownerId, null, "report", "text/plain", 1024, "ACTIVE", "CLEAN", now.minus(1, ChronoUnit.DAYS));
        UUID stemFile = insertFile(ownerId, null, "report.pdf", "application/pdf", 2_000_000, "ACTIVE", "CLEAN", now.minus(2, ChronoUnit.DAYS));
        UUID prefixFile = insertFile(ownerId, fProjects, "report-summary.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 50_000, "ACTIVE", "CLEAN", now.minus(3, ChronoUnit.DAYS));
        UUID wordFile = insertFile(ownerId, fReports, "annual report final.pdf", "application/pdf", 12_000_000, "ACTIVE", "CLEAN", now.minus(4, ChronoUnit.DAYS));
        UUID subFile = insertFile(ownerId, null, "prereporting.txt", "text/plain", 2048, "ACTIVE", "CLEAN", now.minus(5, ChronoUnit.DAYS));
        UUID videoFile = insertFile(ownerId, f2026, "demo-clip.mp4", "video/mp4", 150_000_000, "ACTIVE", "CLEAN", now.minus(1, ChronoUnit.DAYS));
        UUID imageFile = insertFile(ownerId, null, "vacation-photo.png", "image/png", 3_000_000, "ACTIVE", "CLEAN", now.minus(40, ChronoUnit.DAYS));
        UUID specialFile = insertFile(ownerId, null, "100%_backup_file.txt", "text/plain", 4096, "ACTIVE", "CLEAN", now.minus(2, ChronoUnit.DAYS));
        UUID unicodeFile = insertFile(ownerId, null, "résumé-café.pdf", "application/pdf", 300_000, "ACTIVE", "CLEAN", now.minus(1, ChronoUnit.DAYS));

        // Quarantined & soft-deleted files (must NEVER appear)
        insertFile(ownerId, null, "report-quarantined.pdf", "application/pdf", 10_000, "ACTIVE", "PENDING_SCAN", now);
        insertFile(ownerId, null, "report-deleted.pdf", "application/pdf", 10_000, "SOFT_DELETED", "CLEAN", now);
        // Other user's file (must NEVER appear)
        insertFile(otherId, null, "report-other-user.pdf", "application/pdf", 10_000, "ACTIVE", "CLEAN", now);

        // Star wordFile & record recent on stemFile
        jdbcTemplate.update(
                "INSERT INTO user_stars (star_id, user_id, item_type, item_id, created_at) VALUES (?, ?, 'FILE', ?, now())",
                UUID.randomUUID(), ownerId, wordFile);
        jdbcTemplate.update(
                "INSERT INTO user_recent_files (user_id, file_id, last_accessed_at, last_access_source) VALUES (?, ?, now(), 'DETAILS_VIEW')",
                ownerId, stemFile);

        // A. Exact > Stem > Prefix > Word > Substring ranking check
        HttpResponse<String> rankRes = postJson(owner, "/api/v1/search", "{\"query\":\"report\",\"size\":20}");
        assertEquals(200, rankRes.statusCode(), rankRes.body());
        JsonNode rankJson = objectMapper.readTree(rankRes.body());
        assertTrue(rankJson.get("pgTrgmActive").asBoolean());
        assertTrue(rankJson.get("fuzzyEnabled").asBoolean());
        List<String> names = new ArrayList<>();
        for (JsonNode n : rankJson.get("items")) {
            names.add(n.get("displayName").asString());
        }
        assertFalse(names.contains("report-in-deleted.pdf"));
        assertFalse(names.contains("report-quarantined.pdf"));
        assertFalse(names.contains("report-deleted.pdf"));
        assertFalse(names.contains("report-other-user.pdf"));
        assertEquals("report", names.get(0), "Exact match must rank first: " + names);
        assertEquals("report.pdf", names.get(1), "Stem match must rank second: " + names);
        assertTrue(names.indexOf("report-summary.docx") < names.indexOf("annual report final.pdf"),
                "Prefix match should outrank word match: " + names);
        assertTrue(names.indexOf("annual report final.pdf") < names.indexOf("prereporting.txt"),
                "Word match should outrank substring match: " + names);

        // Check breadcrumbs on deeply nested wordFile
        JsonNode wordNode = null;
        for (JsonNode n : rankJson.get("items")) {
            if (wordFile.toString().equals(n.get("id").asString())) wordNode = n;
        }
        assertTrue(wordNode != null);
        assertEquals(3, wordNode.get("breadcrumbs").size());
        assertEquals("Projects", wordNode.get("breadcrumbs").get(0).get("displayName").asString());
        assertEquals("2026", wordNode.get("breadcrumbs").get(1).get("displayName").asString());
        assertEquals("Reports", wordNode.get("breadcrumbs").get(2).get("displayName").asString());
        assertTrue(wordNode.get("starred").asBoolean());

        // B. Typo tolerance ("reprot" should find report files via pg_trgm)
        HttpResponse<String> fuzzyRes = postJson(owner, "/api/v1/search", "{\"query\":\"reprot\",\"size\":10}");
        assertEquals(200, fuzzyRes.statusCode(), fuzzyRes.body());
        JsonNode fuzzyItems = objectMapper.readTree(fuzzyRes.body()).get("items");
        assertTrue(fuzzyItems.size() > 0, "Expected typo-tolerant pg_trgm matches for 'reprot'");

        // C. Quoted phrase + syntax filters
        HttpResponse<String> phraseRes = postJson(owner, "/api/v1/search",
                "{\"query\":\"\\\"annual report\\\" type:pdf is:starred size:>5MB\"}");
        assertEquals(200, phraseRes.statusCode(), phraseRes.body());
        JsonNode phraseItems = objectMapper.readTree(phraseRes.body()).get("items");
        assertEquals(1, phraseItems.size());
        assertEquals("annual report final.pdf", phraseItems.get(0).get("displayName").asString());

        // D. Type video + size:>100MB
        HttpResponse<String> vidRes = postJson(owner, "/api/v1/search", "{\"query\":\"type:video size:>100MB\"}");
        assertEquals(200, vidRes.statusCode(), vidRes.body());
        JsonNode vidItems = objectMapper.readTree(vidRes.body()).get("items");
        assertEquals(1, vidItems.size());
        assertEquals(videoFile.toString(), vidItems.get(0).get("id").asString());

        // E. Special LIKE wildcard characters (100%_) must match literally, not act as wildcard!
        HttpResponse<String> wildRes = postJson(owner, "/api/v1/search", "{\"query\":\"100%_backup\"}");
        assertEquals(200, wildRes.statusCode(), wildRes.body());
        JsonNode wildItems = objectMapper.readTree(wildRes.body()).get("items");
        assertEquals(1, wildItems.size());
        assertEquals(specialFile.toString(), wildItems.get(0).get("id").asString());

        // F. Unicode filename search
        HttpResponse<String> uniRes = postJson(owner, "/api/v1/search", "{\"query\":\"résumé\"}");
        assertEquals(200, uniRes.statusCode(), uniRes.body());
        assertEquals(unicodeFile.toString(),
                objectMapper.readTree(uniRes.body()).get("items").get(0).get("id").asString());

        // G. Location scope (includeSubfolders true vs false)
        HttpResponse<String> shallowRes = postJson(owner, "/api/v1/search",
                "{\"query\":\"\",\"filters\":{\"folderId\":\"" + fProjects + "\",\"includeSubfolders\":false}}");
        assertEquals(200, shallowRes.statusCode(), shallowRes.body());
        Set<String> shallowIds = collectIds(objectMapper.readTree(shallowRes.body()).get("items"));
        assertTrue(shallowIds.contains(prefixFile.toString()));
        assertTrue(shallowIds.contains(f2026.toString()));
        assertFalse(shallowIds.contains(wordFile.toString()));

        HttpResponse<String> deepRes = postJson(owner, "/api/v1/search",
                "{\"query\":\"\",\"filters\":{\"folderId\":\"" + fProjects + "\",\"includeSubfolders\":true}}");
        assertEquals(200, deepRes.statusCode(), deepRes.body());
        Set<String> deepIds = collectIds(objectMapper.readTree(deepRes.body()).get("items"));
        assertTrue(deepIds.contains(wordFile.toString()));
        assertTrue(deepIds.contains(videoFile.toString()));

        // H. Recent-only & date range filter
        HttpResponse<String> recRes = postJson(owner, "/api/v1/search", "{\"query\":\"is:recent\"}");
        assertEquals(200, recRes.statusCode(), recRes.body());
        assertEquals(1, objectMapper.readTree(recRes.body()).get("items").size());
        assertEquals(stemFile.toString(), objectMapper.readTree(recRes.body()).get("items").get(0).get("id").asString());

        String tenDaysAgo = now.minus(10, ChronoUnit.DAYS).toString().substring(0, 10);
        HttpResponse<String> oldRes = postJson(owner, "/api/v1/search",
                "{\"query\":\"type:image before:" + tenDaysAgo + "\"}");
        assertEquals(200, oldRes.statusCode(), oldRes.body());
        assertEquals(imageFile.toString(),
                objectMapper.readTree(oldRes.body()).get("items").get(0).get("id").asString());

        // I. Suggest endpoint capped & privacy headers set
        HttpResponse<String> sugRes = postJson(owner, "/api/v1/search/suggest", "{\"query\":\"rep\",\"limit\":5}");
        assertEquals(200, sugRes.statusCode(), sugRes.body());
        assertTrue(objectMapper.readTree(sugRes.body()).get("suggestions").size() <= 5);
        assertEquals("no-referrer", sugRes.headers().firstValue("Referrer-Policy").orElse(""));
        assertTrue(sugRes.headers().firstValue("Cache-Control").orElse("").contains("no-store"));

        // J. Deterministic pagination (no overlaps across pages)
        HttpResponse<String> p1 = postJson(owner, "/api/v1/search", "{\"query\":\"\",\"size\":3,\"page\":1,\"sort\":\"NAME\",\"direction\":\"ASC\"}");
        HttpResponse<String> p2 = postJson(owner, "/api/v1/search", "{\"query\":\"\",\"size\":3,\"page\":2,\"sort\":\"NAME\",\"direction\":\"ASC\"}");
        Set<String> s1 = collectIds(objectMapper.readTree(p1.body()).get("items"));
        Set<String> s2 = collectIds(objectMapper.readTree(p2.body()).get("items"));
        assertEquals(3, s1.size());
        assertEquals(3, s2.size());
        s1.retainAll(s2);
        assertTrue(s1.isEmpty(), "Pages must not overlap");

        // K. Invalid syntax rejected explicitly (never silently dropped)
        String[] badQueries = {
                "foo:bar",
                "type:exe",
                "is:admin",
                "size:abc",
                "after:2026-99-99",
                "\"unclosed quote",
                "size:>100MB size:<1MB",
                "after:2026-12-10 before:2026-01-01",
                "a".repeat(260),
                "t1 t2 t3 t4 t5 t6 t7 t8 t9 t10 t11 t12 t13 t14 t15 t16 t17"
        };
        for (String bad : badQueries) {
            String payload = objectMapper.writeValueAsString(java.util.Map.of("query", bad));
            HttpResponse<String> badRes = postJson(owner, "/api/v1/search", payload);
            assertEquals(400, badRes.statusCode(), "Expected 400 for query: " + bad);
            assertEquals("INVALID_SEARCH_SYNTAX",
                    objectMapper.readTree(badRes.body()).get("errorCode").asString());
        }

        // L. Cross-account isolation verified (other user sees 0 of owner's files)
        HttpResponse<String> otherRes = postJson(other, "/api/v1/search", "{\"query\":\"demo-clip\"}");
        assertEquals(200, otherRes.statusCode());
        assertEquals(0, objectMapper.readTree(otherRes.body()).get("totalItems").asLong());

        // M. Suspended user denied
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", exactFile == null ? ownerId : ownerId);
        HttpResponse<String> suspRes = postJson(owner, "/api/v1/search", "{\"query\":\"report\"}");
        assertTrue(suspRes.statusCode() == 401 || suspRes.statusCode() == 403);
    }

    @Test
    void shouldBenchmark1kAnd10kMixedDatasetsInDisposablePostgres() throws Exception {
        HttpClient client = newCookieClient();
        UUID uid = registerAndLogin(client, "p18-bench-" + UUID.randomUUID() + "@example.test");

        seedMixedDataset(uid, 1_000);
        jdbcTemplate.execute("ANALYZE folders; ANALYZE files; ANALYZE file_versions;");
        long t1kExact = timeSearch(client, "invoice-0042.pdf");
        long t1kSub = timeSearch(client, "invoice");
        long t1kFuzzy = timeSearch(client, "invoiec");
        System.out.println("BENCH_1K exactMs=" + t1kExact + " substringMs=" + t1kSub + " fuzzyMs=" + t1kFuzzy);

        seedMixedDataset(uid, 9_000); // total 10,000 entries
        jdbcTemplate.execute("ANALYZE folders; ANALYZE files; ANALYZE file_versions;");
        long t10kExact = timeSearch(client, "invoice-0042.pdf");
        long t10kSub = timeSearch(client, "invoice");
        long t10kFuzzy = timeSearch(client, "invoiec");
        long t10kFiltered = timeSearchJson(client, "{\"query\":\"invoice type:pdf size:>1MB\",\"size\":24}");
        System.out.println("BENCH_10K exactMs=" + t10kExact + " substringMs=" + t10kSub
                + " fuzzyMs=" + t10kFuzzy + " filteredMs=" + t10kFiltered);

        // Capture EXPLAIN ANALYZE on trigram index usage for 10k active files
        List<String> plan = jdbcTemplate.queryForList(
                """
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT file_id, display_name
                FROM files
                WHERE owner_user_id = ?
                  AND file_state = 'ACTIVE'
                  AND lower(display_name) LIKE '%invoic%'
                LIMIT 24
                """,
                String.class, uid);
        System.out.println("EXPLAIN_10K_TRGM:\n" + String.join("\n", plan));
        assertTrue(t10kExact < 2000 && t10kSub < 2000 && t10kFuzzy < 3000,
                "10k search latencies unexpectedly high");
    }

    private void seedMixedDataset(UUID ownerId, int totalEntries) {
        Instant base = Instant.now().minus(60, ChronoUnit.DAYS);
        int folderCount = Math.max(10, totalEntries / 20);
        List<UUID> folderIds = new ArrayList<>(folderCount);
        for (int i = 0; i < folderCount; i++) {
            UUID fid = UUID.randomUUID();
            UUID parent = (i > 5 && i % 3 == 0) ? folderIds.get(i % 5) : null;
            folderIds.add(fid);
            String fname = "bench-folder-" + UUID.randomUUID().toString().substring(0, 6) + "-" + i;
            jdbcTemplate.update(
                    """
                    INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                                         folder_state, lock_version, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                    """,
                    fid, ownerId, parent, fname, fname.toLowerCase(),
                    Timestamp.from(base.plusSeconds(i)), Timestamp.from(base.plusSeconds(i)));
        }

        // Normalize normalized_name cleanly in folder rows
        jdbcTemplate.update("UPDATE folders SET normalized_name = lower(display_name) WHERE owner_user_id = ?", ownerId);

        int fileCount = totalEntries - folderCount;
        String[] prefixes = {"invoice", "contract", "proposal", "design", "notes", "photo", "backup", "report", "ledger", "spec"};
        String[] exts = {".pdf", ".docx", ".xlsx", ".png", ".txt", ".mp4"};
        String[] mimes = {
                "application/pdf",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "image/png",
                "text/plain",
                "video/mp4"
        };

        List<Object[]> fileBatch = new ArrayList<>(500);
        List<Object[]> verBatch = new ArrayList<>(500);
        for (int i = 0; i < fileCount; i++) {
            UUID fileId = UUID.randomUUID();
            UUID verId = UUID.randomUUID();
            UUID folderId = (i % 4 == 0) ? null : folderIds.get(i % folderCount);
            int pIdx = i % prefixes.length;
            int eIdx = i % exts.length;
            String name = (i == 42 && totalEntries == 1_000)
                    ? "invoice-0042.pdf"
                    : prefixes[pIdx] + "-" + String.format("%04d", i) + "-" + UUID.randomUUID().toString().substring(0, 4) + exts[eIdx];
            Timestamp ts = Timestamp.from(base.plusSeconds(folderCount + i));
            long size = (i % 5 == 0) ? 2_500_000L + i : 50_000L + (i * 100L);
            fileBatch.add(new Object[]{fileId, ownerId, folderId, name, ts, ts});
            verBatch.add(new Object[]{verId, fileId, ownerId, "bench/" + fileId + "/" + verId, size, mimes[eIdx], ts});
            if (fileBatch.size() == 500) {
                flushBatches(fileBatch, verBatch);
            }
        }
        if (!fileBatch.isEmpty()) {
            flushBatches(fileBatch, verBatch);
        }
    }

    private void flushBatches(List<Object[]> fileBatch, List<Object[]> verBatch) {
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', 0, ?, ?)
                """, fileBatch);
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes,
                                           content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, repeat('a', 64), 'ACTIVE', 'CLEAN', 0, ?)
                """, verBatch);
        fileBatch.clear();
        verBatch.clear();
    }

    private long timeSearch(HttpClient client, String q) throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of("query", q, "size", 24));
        return timeSearchJson(client, body);
    }

    private long timeSearchJson(HttpClient client, String body) throws Exception {
        HttpResponse<String> res = postJson(client, "/api/v1/search", body);
        assertEquals(200, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("tookMs").asLong();
    }

    private UUID insertFolder(UUID ownerId, UUID parentId, String name, String state, Instant ts) {
        UUID id = UUID.randomUUID();
        Timestamp t = Timestamp.from(ts);
        Timestamp del = "SOFT_DELETED".equals(state) ? t : null;
        Timestamp purge = "SOFT_DELETED".equals(state) ? Timestamp.from(ts.plus(7, ChronoUnit.DAYS)) : null;
        jdbcTemplate.update(
                """
                INSERT INTO folders (folder_id, owner_user_id, parent_folder_id, display_name, normalized_name,
                                     folder_state, deleted_at, purge_after, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                """,
                id, ownerId, parentId, name, name.toLowerCase(), state, del, purge, t, t);
        return id;
    }

    private UUID insertFile(UUID ownerId, UUID folderId, String name, String contentType,
                            long sizeBytes, String fileState, String scanStatus, Instant ts) {
        UUID fid = UUID.randomUUID();
        UUID vid = UUID.randomUUID();
        Timestamp t = Timestamp.from(ts);
        Timestamp del = "SOFT_DELETED".equals(fileState) ? t : null;
        Timestamp purge = "SOFT_DELETED".equals(fileState) ? Timestamp.from(ts.plus(7, ChronoUnit.DAYS)) : null;
        jdbcTemplate.update(
                """
                INSERT INTO files (file_id, owner_user_id, folder_id, display_name, file_state,
                                   deleted_at, purge_after, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                """,
                fid, ownerId, folderId, name, fileState, del, purge, t, t);
        jdbcTemplate.update(
                """
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key,
                                           size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, repeat('b', 64), 'ACTIVE', ?, 0, ?)
                """,
                vid, fid, ownerId, "test/" + fid + "/" + vid, sizeBytes, contentType, scanStatus, t);
        return fid;
    }

    private Set<String> collectIds(JsonNode items) {
        Set<String> s = new HashSet<>();
        for (JsonNode n : items) s.add(n.get("id").asString());
        return s;
    }

    private UUID registerAndLogin(HttpClient client, String email) throws Exception {
        String token = csrf(client);
        HttpResponse<String> reg = postJson(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + TEST_PASS + "\"}", token);
        assertEquals(201, reg.statusCode(), reg.body());
        UUID uid = UUID.fromString(objectMapper.readTree(reg.body()).get("userId").asString());
        HttpResponse<String> login = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + TEST_PASS + "\"}", csrf(client));
        assertEquals(200, login.statusCode(), login.body());
        return uid;
    }

    private String csrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json) throws Exception {
        return postJson(client, path, json, csrf(client));
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", token)
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
    }
}
