package com.objectstorage.sharing;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.RateLimiter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Comprehensive PostgreSQL 17 + SeaweedFS 4.58 integration, security, quota, and concurrency
 * tests for OBSTRIX Phase 20.2 Editor Permissions and Secure Collaborative Uploads.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false"
})
class EditorCollaborationIntegrationTest {

    private static final String ACCESS_KEY = "ed-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "ed-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "ed-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Editor-Collab-User-2026!";

    @Container
    private static final GenericContainer<?> SEAWEEDFS =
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
    static void registerStorageProperties(DynamicPropertyRegistry registry) {
        String endpoint = "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333);
        registry.add("storage.s3.enabled", () -> "true");
        registry.add("storage.s3.endpoint", () -> endpoint);
        registry.add("storage.s3.region", () -> "us-east-1");
        registry.add("storage.s3.bucket", () -> BUCKET);
        registry.add("storage.s3.access-key", () -> ACCESS_KEY);
        registry.add("storage.s3.secret-key", () -> SECRET_KEY);
        registry.add("storage.s3.path-style-access", () -> "true");
        registry.add("malware.scan.enabled", () -> "false");
    }

    @BeforeAll
    static void createBucket() {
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

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private AccountDeletionService accountDeletionService;

    @BeforeEach
    void clearLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void editorUploadSubfolderRenameVersionAttributionAndOwnerQuotaCharging() throws Exception {
        var owner = registerAndLogin("ed-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-act-" + shortId() + "@obstrix.test");
        var viewer = registerAndLogin("ed-view-" + shortId() + "@obstrix.test");
        var downloader = registerAndLogin("ed-dl-" + shortId() + "@obstrix.test");
        var stranger = registerAndLogin("ed-str-" + shortId() + "@obstrix.test");

        String sharedRootId = createFolder(owner, null, "TeamDocs");
        grantShare(owner, "FOLDER", sharedRootId, editor.email, "EDITOR");
        grantShare(owner, "FOLDER", sharedRootId, viewer.email, "VIEWER");
        grantShare(owner, "FOLDER", sharedRootId, downloader.email, "DOWNLOADER");

        // 1. Editor CANNOT rename the shared root folder
        HttpResponse<String> rootRename = patchJson(editor, "/api/v1/shared-with-me/folders/" + sharedRootId + "/rename",
                Map.of("name", "HijackedRoot"), null);
        assertEquals(403, rootRename.statusCode());
        assertTrue(rootRename.body().contains("CANNOT_RENAME_SHARED_ROOT"));

        // 2. Editor CAN create a subfolder and rename that non-root subfolder
        HttpResponse<String> subRes = postJson(editor, "/api/v1/shared-with-me/folders/" + sharedRootId + "/subfolders",
                Map.of("name", "Drafts"));
        assertEquals(201, subRes.statusCode(), subRes.body());
        String subId = objectMapper.readTree(subRes.body()).get("folderId").asString();

        HttpResponse<String> subRename = patchJson(editor, "/api/v1/shared-with-me/folders/" + subId + "/rename",
                Map.of("name", "ReviewedDrafts"), "\"v0\"");
        assertEquals(200, subRename.statusCode(), subRename.body());
        assertEquals("ReviewedDrafts", objectMapper.readTree(subRename.body()).get("displayName").asString());

        // 3. Viewer & Downloader CANNOT create subfolders or upload
        assertEquals(403, postJson(viewer, "/api/v1/shared-with-me/folders/" + sharedRootId + "/subfolders",
                Map.of("name", "Nope")).statusCode());
        assertEquals(403, postJson(downloader, "/api/v1/shared-with-me/folders/" + sharedRootId + "/subfolders",
                Map.of("name", "Nope2")).statusCode());
        assertEquals(404, postJson(stranger, "/api/v1/shared-with-me/folders/" + sharedRootId + "/subfolders",
                Map.of("name", "Nope3")).statusCode());

        // 4. Editor uploads a file into the subfolder; OWNER quota charged, EDITOR quota untouched!
        byte[] v1 = "Hello collaborative world v1 — verified!".getBytes(StandardCharsets.UTF_8);
        long ownerBefore = activeBytes(owner.userId);
        long editorBefore = activeBytes(editor.userId);
        HttpResponse<String> uploadRes = uploadSharedSimple(editor, subId, "spec.txt", v1, "KEEP_BOTH");
        assertEquals(201, uploadRes.statusCode(), uploadRes.body());
        JsonNode upJson = objectMapper.readTree(uploadRes.body());
        String fileId = upJson.get("fileId").asString();
        String lockVer1 = String.valueOf(upJson.get("lockVersion").asLong());

        assertEquals(ownerBefore + v1.length, activeBytes(owner.userId));
        assertEquals(editorBefore, activeBytes(editor.userId));
        assertEquals(editor.userId, jdbcTemplate.queryForObject(
                "SELECT created_by_user_id FROM files WHERE file_id = ?::uuid", UUID.class, fileId));

        // 5. Attribution visible to collaborators when listing subfolder
        HttpResponse<String> listRes = get(editor, "/api/v1/shared-with-me/folders/" + subId);
        assertEquals(200, listRes.statusCode());
        JsonNode listJson = objectMapper.readTree(listRes.body());
        assertTrue(listJson.get("canRenameCurrentFolder").asBoolean());
        assertEquals(editor.email, listJson.get("items").get(0).get("contributorEmail").asString());

        // 6. Editor renames file inside shared subfolder
        HttpResponse<String> fRename = patchJson(editor, "/api/v1/shared-with-me/files/" + fileId + "/rename",
                Map.of("name", "architecture-spec.txt"), "\"v" + lockVer1 + "\"");
        assertEquals(200, fRename.statusCode(), fRename.body());
        String lockVer2 = String.valueOf(objectMapper.readTree(fRename.body()).get("lockVersion").asLong());

        // 7. Editor uploads new version with matching If-Match; stale If-Match returns 412!
        byte[] v2 = "Hello collaborative world v2 — updated specification content!".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> staleVer = uploadSharedNewVersion(editor, fileId, "architecture-spec.txt", v2, "\"v" + lockVer1 + "\"");
        assertEquals(412, staleVer.statusCode(), staleVer.body());

        HttpResponse<String> okVer = uploadSharedNewVersion(editor, fileId, "architecture-spec.txt", v2, "\"v" + lockVer2 + "\"");
        assertEquals(201, okVer.statusCode(), okVer.body());
        assertEquals(ownerBefore + v2.length, activeBytes(owner.userId));
        assertEquals(0L, activeBytes(editor.userId));

        // 8. Editor downloads the updated file and verifies exact SHA-256 bytes
        HttpResponse<byte[]> dl = getBytes(editor, "/api/v1/shared-with-me/files/" + fileId + "/stream");
        assertEquals(200, dl.statusCode());
        assertArrayEquals(v2, dl.body());

        // 9. Editor CANNOT delete, move, manage collaborators, or create public links via owner routes
        assertEquals(404, deleteReq(editor, "/api/v1/files/" + fileId).statusCode());
        assertEquals(404, deleteReq(editor, "/api/v1/folders/" + subId).statusCode());
        assertEquals(403, get(editor, "/api/v1/private-shares/resource/FILE/" + fileId).statusCode());
        int publicLinkStatus = postJson(editor, "/api/v1/shares", Map.of(
                "fileId", fileId,
                "expiresIn", "24h",
                "accessMode", "PREVIEW_AND_DOWNLOAD")).statusCode();
        assertTrue(publicLinkStatus == 403 || publicLinkStatus == 404, "publicLinkStatus=" + publicLinkStatus);

        // 10. Shared root folder cannot be renamed by Editor, while canRenameCurrentFolder=false
        HttpResponse<String> rootList = get(editor, "/api/v1/shared-with-me/folders/" + sharedRootId);
        assertEquals(200, rootList.statusCode());
        assertFalse(objectMapper.readTree(rootList.body()).get("canRenameCurrentFolder").asBoolean());

        // 11. Contributor permanent purge preserves owner's file and sets attribution to NULL
        jdbcTemplate.update("""
                UPDATE users
                SET account_status = 'DISABLED',
                    disabled_at = now() - interval '10 days',
                    purge_after = now() - interval '3 days'
                WHERE user_id = ?
                """, editor.userId);
        accountDeletionService.sweepAndPurgeDueAccounts();
        assertEquals("PURGED", jdbcTemplate.queryForObject(
                "SELECT account_status FROM users WHERE user_id = ?", String.class, editor.userId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE file_id = ?::uuid AND owner_user_id = ? AND file_state = 'ACTIVE'",
                Integer.class, fileId, owner.userId));
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT created_by_user_id IS NULL FROM files WHERE file_id = ?::uuid",
                Boolean.class, fileId));
    }

    @Test
    void ownerQuotaExhaustionReturnsPrivacySafeErrorWithoutLeakingOwnerBytes() throws Exception {
        var owner = registerAndLogin("ed-qown-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-qact-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "TinyQuota");
        grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        // Cap owner quota to 50 bytes strictly inside this isolated test.
        jdbcTemplate.update("UPDATE storage_quotas SET max_quota_bytes = 50 WHERE user_id = ?", owner.userId);

        byte[] big = "X".repeat(120).getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> res = uploadSharedSimple(editor, folderId, "too-big.txt", big, "KEEP_BOTH");
        assertEquals(409, res.statusCode(), res.body());
        assertTrue(res.body().contains("SHARED_STORAGE_FULL"), res.body());
        String detail = objectMapper.readTree(res.body()).get("detail").asString();
        assertFalse(detail.contains("50"), "Must not leak exact owner quota byte cap in detail: " + detail);
        assertEquals(0L, activeBytes(owner.userId));
        assertEquals(0L, reservedBytes(owner.userId));
    }

    @Test
    void collaborativeMultipartUploadSupportsRevocationAbortAndCrossAccountIsolation() throws Exception {
        var owner = registerAndLogin("ed-mpown-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-mpact-" + shortId() + "@obstrix.test");
        var stranger = registerAndLogin("ed-mpstr-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "MPCollab");
        String shareId = grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        byte[] content = "Multipart editor payload 0123456789 ".repeat(400).getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);

        // 1. Initiate collaborative multipart upload
        HttpResponse<String> initRes = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", folderId,
                "filename", "collab-report.txt",
                "expectedSizeBytes", content.length,
                "expectedSha256", sha,
                "contentType", "text/plain",
                "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, initRes.statusCode(), initRes.body());
        String uploadId = objectMapper.readTree(initRes.body()).get("uploadId").asString();

        // 2. Stranger CANNOT access or abort the collaborative session
        assertEquals(404, deleteReq(stranger, "/api/v1/shared-with-me/uploads/multipart/" + uploadId).statusCode());

        // 3. Upload single part via collaborative proxy endpoint
        HttpResponse<String> partRes = putBytes(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/parts/1",
                content, sha);
        assertEquals(200, partRes.statusCode(), partRes.body());

        // 4. Owner revokes Editor access BEFORE completion!
        assertEquals(200, deleteReq(owner, "/api/v1/private-shares/" + shareId).statusCode());

        // 5. Completion MUST fail closed (403 SHARED_ACCESS_REVOKED) and release quota cleanly!
        HttpResponse<String> completeRes = postJson(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/complete", Map.of());
        assertEquals(403, completeRes.statusCode(), completeRes.body());
        assertTrue(completeRes.body().contains("SHARED_ACCESS_REVOKED"), completeRes.body());
        assertEquals(0L, activeBytes(owner.userId));
        assertEquals(0L, reservedBytes(owner.userId));

        // 6. Verify fresh collaborative multipart upload completes end-to-end when access stays active
        grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");
        HttpResponse<String> init2 = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", folderId,
                "filename", "collab-ok.txt",
                "expectedSizeBytes", content.length,
                "expectedSha256", sha,
                "contentType", "text/plain",
                "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init2.statusCode(), init2.body());
        String uploadId2 = objectMapper.readTree(init2.body()).get("uploadId").asString();
        assertEquals(200, putBytes(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId2 + "/parts/1",
                content, sha).statusCode());
        HttpResponse<String> comp2 = postJson(editor,
                "/api/v1/shared-with-me/uploads/multipart/" + uploadId2 + "/complete", Map.of());
        assertTrue(comp2.statusCode() == 200 || comp2.statusCode() == 202, comp2.body());
        assertEquals("COMPLETED", objectMapper.readTree(comp2.body()).get("sessionState").asString());
        assertEquals(content.length, activeBytes(owner.userId));
        assertEquals(0L, activeBytes(editor.userId));
        assertEquals(editor.userId, jdbcTemplate.queryForObject(
                "SELECT created_by_user_id FROM files WHERE owner_user_id = ? AND display_name = 'collab-ok.txt'",
                UUID.class, owner.userId));
    }

    @Test
    void concurrentVersionReplacementsAllowExactlyOneWinner() throws Exception {
        var owner = registerAndLogin("ed-cvown-" + shortId() + "@obstrix.test");
        var ed1 = registerAndLogin("ed-cv1-" + shortId() + "@obstrix.test");
        var ed2 = registerAndLogin("ed-cv2-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "RaceDir");
        grantShare(owner, "FOLDER", folderId, ed1.email, "EDITOR");
        grantShare(owner, "FOLDER", folderId, ed2.email, "EDITOR");

        byte[] base = "initial version content".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> init = uploadSharedSimple(ed1, folderId, "shared.txt", base, "KEEP_BOTH");
        assertEquals(201, init.statusCode());
        String fileId = objectMapper.readTree(init.body()).get("fileId").asString();
        String ifMatch = "\"v" + objectMapper.readTree(init.body()).get("lockVersion").asLong() + "\"";

        byte[] p1 = "editor one replacement payload".getBytes(StandardCharsets.UTF_8);
        byte[] p2 = "editor two replacement payload".getBytes(StandardCharsets.UTF_8);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                gate.await();
                return uploadSharedNewVersion(ed1, fileId, "shared.txt", p1, ifMatch).statusCode();
            });
            Future<Integer> f2 = pool.submit(() -> {
                gate.await();
                return uploadSharedNewVersion(ed2, fileId, "shared.txt", p2, ifMatch).statusCode();
            });
            gate.countDown();
            int s1 = f1.get();
            int s2 = f2.get();
            assertNotEquals(s1, s2, "Exactly one concurrent replacement must win: s1=" + s1 + ", s2=" + s2);
            assertTrue((s1 == 201 && s2 == 412) || (s1 == 412 && s2 == 201), "s1=" + s1 + ", s2=" + s2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentQuotaRaceWithOwnerAndThreeEditorsNeverExceedsCapacity() throws Exception {
        var owner = registerAndLogin("ed-qr-own-" + shortId() + "@obstrix.test");
        var edA = registerAndLogin("ed-qr-a-" + shortId() + "@obstrix.test");
        var edB = registerAndLogin("ed-qr-b-" + shortId() + "@obstrix.test");
        var edC = registerAndLogin("ed-qr-c-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "QuotaRaceDir");
        grantShare(owner, "FOLDER", folderId, edA.email, "EDITOR");
        grantShare(owner, "FOLDER", folderId, edB.email, "EDITOR");
        grantShare(owner, "FOLDER", folderId, edC.email, "EDITOR");

        // Owner capacity fits exactly 2 of the 4 concurrent 40-byte uploads (max = 100 bytes).
        jdbcTemplate.update("UPDATE storage_quotas SET max_quota_bytes = 100 WHERE user_id = ?", owner.userId);
        byte[] payload = "Q".repeat(40).getBytes(StandardCharsets.UTF_8);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = List.of(
                    pool.submit(() -> { gate.await(); return uploadSharedSimple(owner, folderId, "owner.txt", payload, "KEEP_BOTH").statusCode(); }),
                    pool.submit(() -> { gate.await(); return uploadSharedSimple(edA, folderId, "eda.txt", payload, "KEEP_BOTH").statusCode(); }),
                    pool.submit(() -> { gate.await(); return uploadSharedSimple(edB, folderId, "edb.txt", payload, "KEEP_BOTH").statusCode(); }),
                    pool.submit(() -> { gate.await(); return uploadSharedSimple(edC, folderId, "edc.txt", payload, "KEEP_BOTH").statusCode(); })
            );
            gate.countDown();
            int ok = 0;
            int rejected = 0;
            for (Future<Integer> f : results) {
                int st = f.get();
                if (st == 201) ok++;
                else if (st == 409 || st == 422 || st == 507) rejected++;
            }
            assertEquals(2, ok, "Exactly 2 of 4 concurrent 40B uploads should fit in 100B quota");
            assertEquals(2, rejected, "Remaining 2 uploads must be rejected cleanly");
            assertEquals(80L, activeBytes(owner.userId));
            assertEquals(0L, reservedBytes(owner.userId));
            assertEquals(0L, activeBytes(edA.userId));
            assertEquals(0L, activeBytes(edB.userId));
            assertEquals(0L, activeBytes(edC.userId));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void authChangesDuringMultipartLifecycleFailClosedAndIsolateResumableLists() throws Exception {
        var owner = registerAndLogin("ed-ac-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-ac-ed-" + shortId() + "@obstrix.test");
        String privateParent = createFolder(owner, null, "PrivateRoot");
        String sharedFolder = createFolder(owner, UUID.fromString(privateParent), "SharedZone");
        String shareId = grantShare(owner, "FOLDER", sharedFolder, editor.email, "EDITOR");

        // 1. Collaborative ensure-batch creates nested folder with contributor attribution
        HttpResponse<String> batchRes = postJson(editor,
                "/api/v1/shared-with-me/folders/" + sharedFolder + "/ensure-batch",
                Map.of("paths", List.of("Alpha/Beta"), "conflictPolicy", "MERGE", "checkConflictsOnly", false));
        assertEquals(200, batchRes.statusCode(), batchRes.body());
        assertEquals(2, objectMapper.readTree(batchRes.body()).get("createdFolderIds").size());
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND created_by_user_id = ?",
                Integer.class, owner.userId, editor.userId));

        // 2. Initiate collaborative multipart upload and confirm strict personal vs shared resumable isolation
        byte[] content = "Resumable isolation payload ".repeat(100).getBytes(StandardCharsets.UTF_8);
        String sha = sha256Hex(content);
        HttpResponse<String> init = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", sharedFolder, "filename", "iso.txt",
                "expectedSizeBytes", content.length, "expectedSha256", sha,
                "contentType", "text/plain", "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init.statusCode(), init.body());
        String uploadId = objectMapper.readTree(init.body()).get("uploadId").asString();

        // Owner's personal resumable list must NOT expose Editor's collaborative session!
        HttpResponse<String> ownerResumable = get(owner, "/api/v1/uploads/multipart");
        assertEquals(200, ownerResumable.statusCode());
        assertFalse(ownerResumable.body().contains(uploadId), "Collaborative session leaked into owner personal list");

        // Editor's collaborative resumable list MUST expose Editor's collaborative session!
        HttpResponse<String> editorResumable = get(editor, "/api/v1/shared-with-me/uploads/multipart");
        assertEquals(200, editorResumable.statusCode());
        assertTrue(editorResumable.body().contains(uploadId));

        // 3. Downgrade EDITOR -> DOWNLOADER blocks part upload
        assertEquals(200, patchJson(owner, "/api/v1/private-shares/" + shareId, Map.of("permission", "DOWNLOADER"), null).statusCode());
        assertEquals(403, putBytes(editor, "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/parts/1", content, sha).statusCode());

        // 4. Downgrade DOWNLOADER -> VIEWER blocks part upload
        assertEquals(200, patchJson(owner, "/api/v1/private-shares/" + shareId, Map.of("permission", "VIEWER"), null).statusCode());
        assertEquals(403, putBytes(editor, "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/parts/1", content, sha).statusCode());

        // Restore EDITOR, upload part, then simulate purged contributor (actor_user_id = NULL)
        assertEquals(200, patchJson(owner, "/api/v1/private-shares/" + shareId, Map.of("permission", "EDITOR"), null).statusCode());
        assertEquals(200, putBytes(editor, "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/parts/1", content, sha).statusCode());

        jdbcTemplate.update("UPDATE upload_sessions SET actor_user_id = NULL WHERE upload_id = ?::uuid", uploadId);
        // Even OWNER calling /complete on a purged-actor collaborative session must FAIL CLOSED (never fall back to owner!)
        HttpResponse<String> nullActorComp = postJson(owner, "/api/v1/shared-with-me/uploads/multipart/" + uploadId + "/complete", Map.of());
        assertEquals(403, nullActorComp.statusCode(), nullActorComp.body());
        assertEquals(0L, activeBytes(owner.userId));

        // 5. Soft-deleted destination folder blocks completion of collaborative session
        HttpResponse<String> initDel = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", sharedFolder, "filename", "del-dest.txt",
                "expectedSizeBytes", content.length, "expectedSha256", sha,
                "contentType", "text/plain", "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, initDel.statusCode(), initDel.body());
        String delUploadId = objectMapper.readTree(initDel.body()).get("uploadId").asString();
        assertEquals(200, putBytes(editor, "/api/v1/shared-with-me/uploads/multipart/" + delUploadId + "/parts/1", content, sha).statusCode());
        assertEquals(204, deleteReq(owner, "/api/v1/folders/" + sharedFolder).statusCode());
        assertEquals(403, postJson(editor, "/api/v1/shared-with-me/uploads/multipart/" + delUploadId + "/complete", Map.of()).statusCode());
        assertEquals(0L, activeBytes(owner.userId));
    }

    @Test
    void checksumMismatchDuplicateCompleteAndOwnerOnlyRouteBoundariesEnforced() throws Exception {
        var owner = registerAndLogin("ed-bd-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-bd-ed-" + shortId() + "@obstrix.test");
        String privateParent = createFolder(owner, null, "HiddenParent");
        String sharedFolder = createFolder(owner, UUID.fromString(privateParent), "CollabRoot");
        grantShare(owner, "FOLDER", sharedFolder, editor.email, "EDITOR");

        byte[] orig = "Original clean v1 payload".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up = uploadSharedSimple(editor, sharedFolder, "policy.txt", orig, "KEEP_BOTH");
        assertEquals(201, up.statusCode());
        String fileId = objectMapper.readTree(up.body()).get("fileId").asString();

        // Checksum mismatch on new-version upload preserves original version intact
        byte[] bad = "Corrupted replacement payload".getBytes(StandardCharsets.UTF_8);
        HttpRequest badReq = HttpRequest.newBuilder(uri("/api/v1/shared-with-me/files/" + fileId + "/versions"))
                .header("X-XSRF-TOKEN", editor.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", "policy.txt")
                .header("X-Expected-File-Size", String.valueOf(bad.length))
                .header("X-Content-SHA256", "0".repeat(64))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(bad))
                .build();
        assertEquals(422, editor.client.send(badReq, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertArrayEquals(orig, getBytes(editor, "/api/v1/shared-with-me/files/" + fileId + "/stream").body());

        // Editor is denied ALL owner-only lifecycle, sharing, version history & private parent routes
        assertEquals(404, get(editor, "/api/v1/shared-with-me/folders/" + privateParent).statusCode());
        assertEquals(404, get(editor, "/api/v1/files/" + fileId + "/versions").statusCode());
        assertEquals(404, deleteReq(editor, "/api/v1/files/" + fileId).statusCode());
        assertEquals(403, get(editor, "/api/v1/private-shares/resource/FILE/" + fileId).statusCode());
        int moveStatus = postJson(editor, "/api/v1/operations/move", Map.of(
                "items", List.of(Map.of("type", "FILE", "id", fileId)),
                "destinationFolderId", sharedFolder)).statusCode();
        assertTrue(moveStatus == 400 || moveStatus == 403 || moveStatus == 404 || moveStatus == 409,
                "moveStatus=" + moveStatus);
        // Also confirm zero file moved & owner's file remains intact
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM files WHERE file_id = ?::uuid AND owner_user_id = ? AND file_state = 'ACTIVE'",
                Integer.class, fileId, owner.userId));
        int reshareStatus = postJson(editor, "/api/v1/private-shares", Map.of(
                "resourceType", "FILE", "resourceId", fileId,
                "emails", List.of("someone@obstrix.test"), "permission", "VIEWER")).statusCode();
        assertTrue(reshareStatus == 403 || reshareStatus == 404, "reshareStatus=" + reshareStatus);

        // Verify duplicate complete returns idempotent success with zero extra bytes charged
        String sha = sha256Hex(orig);
        HttpResponse<String> init = postJsonWithIdem(editor, "/api/v1/shared-with-me/uploads/multipart", Map.of(
                "folderId", sharedFolder, "filename", "dup.txt",
                "expectedSizeBytes", orig.length, "expectedSha256", sha,
                "contentType", "text/plain", "duplicatePolicy", "KEEP_BOTH"));
        assertEquals(201, init.statusCode());
        String uid = objectMapper.readTree(init.body()).get("uploadId").asString();
        assertEquals(200, putBytes(editor, "/api/v1/shared-with-me/uploads/multipart/" + uid + "/parts/1", orig, sha).statusCode());
        assertEquals(202, postJson(editor, "/api/v1/shared-with-me/uploads/multipart/" + uid + "/complete", Map.of()).statusCode());
        // Wait briefly for inline completion, then replay complete
        HttpResponse<String> replay = postJson(editor, "/api/v1/shared-with-me/uploads/multipart/" + uid + "/complete", Map.of());
        assertTrue(replay.statusCode() == 200 || replay.statusCode() == 201 || replay.statusCode() == 202, replay.body());
        assertEquals(orig.length * 2L, activeBytes(owner.userId));
    }

    @Test
    void resourceAccessFinalizationGuardRejectsNullActorAndSuspendedUsers() throws Exception {
        var owner = registerAndLogin("ed-fg-own-" + shortId() + "@obstrix.test");
        var editor = registerAndLogin("ed-fg-ed-" + shortId() + "@obstrix.test");
        String folderId = createFolder(owner, null, "GuardDir");
        grantShare(owner, "FOLDER", folderId, editor.email, "EDITOR");

        // Null actor MUST return false (never falls back to owner)
        assertFalse(resourceAccessService.canCollaborativeActorFinalize(
                null, owner.userId, ResourceAccessService.ResourceType.FOLDER,
                UUID.fromString(folderId), null, false));
        assertTrue(resourceAccessService.canCollaborativeActorFinalize(
                editor.userId, owner.userId, ResourceAccessService.ResourceType.FOLDER,
                UUID.fromString(folderId), null, false));

        // Suspended contributor fails closed
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", editor.userId);
        assertFalse(resourceAccessService.canCollaborativeActorFinalize(
                editor.userId, owner.userId, ResourceAccessService.ResourceType.FOLDER,
                UUID.fromString(folderId), null, false));
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", editor.userId);

        // Suspended owner fails closed
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", owner.userId);
        assertFalse(resourceAccessService.canCollaborativeActorFinalize(
                editor.userId, owner.userId, ResourceAccessService.ResourceType.FOLDER,
                UUID.fromString(folderId), null, false));
    }

    @Autowired
    private ResourceAccessService resourceAccessService;

    // --- Helpers ---

    private record SessionClient(UUID userId, String email, HttpClient client, String csrf) {}

    private SessionClient registerAndLogin(String email) throws Exception {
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
        HttpClient client = newClient();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginRes = postRawJson(client, csrf, "/api/v1/auth/login",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertEquals(200, loginRes.statusCode(), loginRes.body());
        return new SessionClient(userId, email, client, fetchCsrf(client));
    }

    @Autowired
    private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    private String createFolder(SessionClient user, UUID parentId, String name) throws Exception {
        Map<String, Object> body = parentId == null
                ? Map.of("name", name)
                : Map.of("name", name, "parentFolderId", parentId.toString());
        HttpResponse<String> res = postJson(user, "/api/v1/folders", body);
        assertEquals(201, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("folderId").asString();
    }

    private String grantShare(SessionClient owner, String type, String resId, String email, String perm) throws Exception {
        HttpResponse<String> res = postJson(owner, "/api/v1/private-shares", Map.of(
                "resourceType", type,
                "resourceId", resId,
                "emails", List.of(email),
                "permission", perm));
        assertEquals(200, res.statusCode(), res.body());
        HttpResponse<String> collabs = get(owner, "/api/v1/private-shares/resource/" + type + "/" + resId);
        assertEquals(200, collabs.statusCode());
        for (JsonNode c : objectMapper.readTree(collabs.body()).get("collaborators")) {
            if (email.equals(c.get("email").asString())) {
                return c.get("shareId").asString();
            }
        }
        throw new IllegalStateException("Share not created for " + email);
    }

    private HttpResponse<String> uploadSharedSimple(SessionClient user, String folderId, String filename,
                                                      byte[] body, String policy) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri("/api/v1/shared-with-me/folders/" + folderId + "/files"))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(body.length))
                .header("X-Duplicate-Policy", policy)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> uploadSharedNewVersion(SessionClient user, String fileId, String filename,
                                                          byte[] body, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/v1/shared-with-me/files/" + fileId + "/versions"))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Type", "text/plain")
                .header("X-Upload-Filename", URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(body.length))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return user.client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putBytes(SessionClient user, String path, byte[] body, String shaHex) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Content-Type", "application/octet-stream")
                .header("X-Expected-Part-Size", String.valueOf(body.length))
                .header("X-Part-SHA256", shaHex)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJsonWithIdem(SessionClient user, String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", user.csrf)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(SessionClient user, String path, Object body) throws Exception {
        return postRawJson(user.client, user.csrf, path, objectMapper.writeValueAsString(body));
    }

    private HttpResponse<String> postRawJson(HttpClient client, String csrf, String path, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(SessionClient user, String path, Object body, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", user.csrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        return user.client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> deleteReq(SessionClient user, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path))
                .header("X-XSRF-TOKEN", user.csrf)
                .DELETE()
                .build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(SessionClient user, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path)).GET().build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(SessionClient user, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri(path)).GET().build();
        return user.client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpClient newClient() {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder().cookieHandler(cm).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private long activeBytes(UUID userId) {
        Long v = jdbcTemplate.queryForObject("SELECT active_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
        return v == null ? 0L : v;
    }

    private long reservedBytes(UUID userId) {
        Long v = jdbcTemplate.queryForObject("SELECT reserved_bytes FROM storage_quotas WHERE user_id = ?", Long.class, userId);
        return v == null ? 0L : v;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
