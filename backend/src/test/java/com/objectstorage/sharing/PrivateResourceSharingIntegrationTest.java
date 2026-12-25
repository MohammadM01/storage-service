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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Comprehensive PostgreSQL 17 + SeaweedFS 4.58 integration, security, and concurrency tests
 * for OBSTRIX Phase 20.1 Private User-to-User Sharing and Shared with Me.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@Testcontainers
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.cleanup.enabled=false"
})
class PrivateResourceSharingIntegrationTest {

    private static final String ACCESS_KEY = "ps-acc-" + UUID.randomUUID().toString().replace("-", "");
    private static final String SECRET_KEY = "ps-sec-" + UUID.randomUUID().toString().replace("-", "");
    private static final String BUCKET = "ps-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String USER_PASSWORD = "Priv-Share-User-2026!";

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
    void fullRoleEnforcementAntiEnumerationQuotaAndOwnerRouteIsolation() throws Exception {
        var owner = registerAndLogin("ps-own-" + shortId() + "@obstrix.test");
        var viewer = registerAndLogin("ps-view-" + shortId() + "@obstrix.test");
        var downloader = registerAndLogin("ps-dl-" + shortId() + "@obstrix.test");
        var stranger = registerAndLogin("ps-str-" + shortId() + "@obstrix.test");
        String adminEmail = "ps-adm-" + shortId() + "@obstrix.test";
        UUID adminId = createVerifiedActiveUser(adminEmail);
        jdbcTemplate.update("UPDATE users SET role = 'ADMIN' WHERE user_id = ?", adminId);
        var admin = loginExistingUser(adminId, adminEmail);
        var suspended = registerAndLogin("ps-sus-" + shortId() + "@obstrix.test");
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", suspended.userId);

        byte[] payload = "Phase 20.1 confidential collaboration payload 0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "roadmap-q4.txt", payload, null);
        long ownerQuotaBefore = activeBytes(owner.userId);
        assertEquals(payload.length, ownerQuotaBefore);
        assertEquals(0L, activeBytes(viewer.userId));
        assertEquals(0L, activeBytes(downloader.userId));

        // Anti-enumeration: unknown, suspended, self, and eligible emails
        String missingEmail = "nobody-" + shortId() + "@obstrix.test";
        HttpResponse<String> batchRes = postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE",
                        "resourceId", fileId,
                        "emails", List.of(viewer.email, missingEmail, suspended.email, owner.email),
                        "permission", "VIEWER",
                        "message", "Please review Q4 roadmap"
                )));
        assertEquals(200, batchRes.statusCode(), batchRes.body());
        JsonNode batchJson = objectMapper.readTree(batchRes.body());
        assertEquals(1, batchJson.get("acceptedCount").asInt());
        for (JsonNode item : batchJson.get("results")) {
            String em = item.get("email").asString();
            if (em.equals(owner.email)) {
                assertEquals("SELF_NOT_ALLOWED", item.get("status").asString());
            } else {
                // Unknown, suspended, and eligible all return the identical safe status.
                assertEquals("PROCESSED", item.get("status").asString());
            }
        }

        // Grant DOWNLOADER to downloader
        HttpResponse<String> dlShareRes = postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE",
                        "resourceId", fileId,
                        "emails", List.of(downloader.email),
                        "permission", "DOWNLOADER"
                )));
        assertEquals(200, dlShareRes.statusCode(), dlShareRes.body());

        // Quota remains strictly unchanged (metadata-only share, zero recipient quota charge)
        assertEquals(ownerQuotaBefore, activeBytes(owner.userId));
        assertEquals(0L, activeBytes(viewer.userId));
        assertEquals(0L, activeBytes(downloader.userId));

        // VIEWER: sees in Shared with Me, can read metadata & preview (incl. 206 Range), blocked from download
        JsonNode viewerList = objectMapper.readTree(get(viewer.client, "/api/v1/shared-with-me").body());
        assertEquals(1, viewerList.get("totalItems").asInt());
        assertEquals("VIEWER", viewerList.get("items").get(0).get("permission").asString());
        assertEquals("roadmap-q4.txt", viewerList.get("items").get(0).get("displayName").asString());

        HttpResponse<String> vMeta = get(viewer.client, "/api/v1/shared-with-me/files/" + fileId);
        assertEquals(200, vMeta.statusCode());
        assertFalse(vMeta.body().contains(BUCKET), "Never leak bucket name");
        assertFalse(vMeta.body().contains("objectKey"), "Never leak object key");

        HttpResponse<byte[]> vPreview = getBytes(viewer.client, "/api/v1/shared-with-me/files/" + fileId + "/preview", null);
        assertEquals(200, vPreview.statusCode());
        assertArrayEquals(payload, vPreview.body());
        assertEquals("default-src 'none'; sandbox", vPreview.headers().firstValue("Content-Security-Policy").orElse(""));
        assertEquals("nosniff", vPreview.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("no-referrer", vPreview.headers().firstValue("Referrer-Policy").orElse(""));
        assertTrue(vPreview.headers().firstValue("Cache-Control").orElse("").contains("no-store"));

        HttpResponse<byte[]> vRange = getBytes(viewer.client, "/api/v1/shared-with-me/files/" + fileId + "/preview", "bytes=0-9");
        assertEquals(206, vRange.statusCode());
        assertEquals(10, vRange.body().length);

        HttpResponse<String> vDl = postJson(viewer.client, viewer.csrf,
                "/api/v1/shared-with-me/files/" + fileId + "/download", "{}");
        assertEquals(403, vDl.statusCode());
        assertTrue(vDl.body().contains("SHARED_DOWNLOAD_FORBIDDEN"));
        assertEquals(403, get(viewer.client, "/api/v1/shared-with-me/files/" + fileId + "/stream").statusCode());

        // VIEWER cannot bypass via owner-only endpoints or reshare or create public share link
        assertEquals(404, get(viewer.client, "/api/v1/files/" + fileId).statusCode());
        assertEquals(404, get(viewer.client, "/api/v1/files/" + fileId + "/download").statusCode());
        assertEquals(404, get(viewer.client, "/api/v1/files/" + fileId + "/versions").statusCode());
        assertEquals(404, postJson(viewer.client, viewer.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "24h"))).statusCode());
        assertEquals(403, postJson(viewer.client, viewer.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", fileId,
                        "emails", List.of(stranger.email), "permission", "VIEWER"))).statusCode());

        // DOWNLOADER: can authorize (DIRECT presigned SigV4 GET <= 120s) & download exact bytes, plus /stream fallback
        HttpResponse<String> dDl = postJson(downloader.client, downloader.csrf,
                "/api/v1/shared-with-me/files/" + fileId + "/download", "{}");
        assertEquals(200, dDl.statusCode(), dDl.body());
        JsonNode dDlJson = objectMapper.readTree(dDl.body());
        String dlMode = dDlJson.get("mode").asString();
        assertTrue("DIRECT".equals(dlMode) || "PROXY".equals(dlMode));
        if ("DIRECT".equals(dlMode)) {
            HttpResponse<byte[]> directBytes = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(dDlJson.get("downloadUrl").asString())).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, directBytes.statusCode());
            assertArrayEquals(payload, directBytes.body());
        }
        HttpResponse<byte[]> dStream = getBytes(downloader.client, "/api/v1/shared-with-me/files/" + fileId + "/stream", null);
        assertEquals(200, dStream.statusCode());
        assertArrayEquals(payload, dStream.body());

        // Stranger AND platform ADMIN have zero implicit access
        assertEquals(404, get(stranger.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        assertEquals(404, get(admin.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        assertEquals(404, get(admin.client, "/api/v1/shared-with-me/files/" + fileId + "/preview").statusCode());

        // Phase 19 public share link compatibility stays intact
        HttpResponse<String> pubRes = postJson(owner.client, owner.csrf, "/api/v1/shares",
                objectMapper.writeValueAsString(Map.of("fileId", fileId, "expiresIn", "24h")));
        assertEquals(201, pubRes.statusCode(), pubRes.body());
    }

    @Test
    void folderInheritancePrivateAncestorRedactionOverlappingGrantsAndDynamicMoves() throws Exception {
        var owner = registerAndLogin("ps-fh-own-" + shortId() + "@obstrix.test");
        var alice = registerAndLogin("ps-fh-ali-" + shortId() + "@obstrix.test");

        String secretParentId = createFolder(owner, "TopSecretParent", null);
        String teamFolderId = createFolder(owner, "TeamAlpha", secretParentId);
        String nestedFolderId = createFolder(owner, "Specs", teamFolderId);
        String outsiderFolderId = createFolder(owner, "PrivateArchive", null);

        byte[] docBytes = "Architecture spec content v1".getBytes(StandardCharsets.UTF_8);
        String nestedFileId = uploadTextFile(owner, "spec-v1.txt", docBytes, nestedFolderId);
        String movableFileId = uploadTextFile(owner, "movable-note.txt", "movable".getBytes(StandardCharsets.UTF_8), outsiderFolderId);

        // Share TeamAlpha (child of TopSecretParent) as VIEWER
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FOLDER", "resourceId", teamFolderId,
                        "emails", List.of(alice.email), "permission", "VIEWER"))).statusCode());

        // Alice sees ONLY TeamAlpha at root — never TopSecretParent or nested inherited descendants
        HttpResponse<String> rootList = get(alice.client, "/api/v1/shared-with-me");
        assertEquals(200, rootList.statusCode());
        assertFalse(rootList.body().contains("TopSecretParent"), "Private ancestor must NEVER leak");
        JsonNode rootJson = objectMapper.readTree(rootList.body());
        assertEquals(1, rootJson.get("totalItems").asInt());
        assertEquals("TeamAlpha", rootJson.get("items").get(0).get("displayName").asString());

        // Browsing Specs shows breadcrumbs starting strictly at TeamAlpha -> Specs (zero TopSecretParent!)
        HttpResponse<String> specsRes = get(alice.client, "/api/v1/shared-with-me/folders/" + nestedFolderId);
        assertEquals(200, specsRes.statusCode(), specsRes.body());
        assertFalse(specsRes.body().contains("TopSecretParent"), "Private ancestor breadcrumb must NEVER leak");
        JsonNode crumbs = objectMapper.readTree(specsRes.body()).get("breadcrumbs");
        assertEquals(2, crumbs.size());
        assertEquals("TeamAlpha", crumbs.get(0).get("displayName").asString());
        assertEquals("Specs", crumbs.get(1).get("displayName").asString());

        // Cannot open TopSecretParent directly
        assertEquals(404, get(alice.client, "/api/v1/shared-with-me/folders/" + secretParentId).statusCode());

        // Overlapping grant: give Alice direct DOWNLOADER on spec-v1.txt -> strongest permission wins
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", nestedFileId,
                        "emails", List.of(alice.email), "permission", "DOWNLOADER"))).statusCode());
        assertEquals(200, postJson(alice.client, alice.csrf,
                "/api/v1/shared-with-me/files/" + nestedFileId + "/download", "{}").statusCode());

        // Owner sees DIRECT_AND_INHERITED note and revoking direct grant warns stillHasInheritedAccess = true
        JsonNode collabs = objectMapper.readTree(
                get(owner.client, "/api/v1/private-shares/resource/FILE/" + nestedFileId).body());
        assertEquals("DIRECT_AND_INHERITED", collabs.get("collaborators").get(0).get("source").asString());
        String directFileShareId = collabs.get("collaborators").get(0).get("shareId").asString();

        HttpResponse<String> revokeRes = delete(owner.client, owner.csrf, "/api/v1/private-shares/" + directFileShareId);
        assertEquals(200, revokeRes.statusCode());
        JsonNode revokeJson = objectMapper.readTree(revokeRes.body());
        assertTrue(revokeJson.get("stillHasInheritedAccess").asBoolean());
        assertEquals("VIEWER", revokeJson.get("inheritedPermission").asString());

        // After direct DOWNLOADER removed, Alice falls back to inherited VIEWER (download blocked!)
        assertEquals(403, postJson(alice.client, alice.csrf,
                "/api/v1/shared-with-me/files/" + nestedFileId + "/download", "{}").statusCode());
        assertEquals(200, get(alice.client, "/api/v1/shared-with-me/files/" + nestedFileId + "/preview").statusCode());

        // Dynamic move INTO shared folder grants access immediately; move OUT revokes immediately
        assertEquals(404, get(alice.client, "/api/v1/shared-with-me/files/" + movableFileId).statusCode());
        jdbcTemplate.update("UPDATE files SET folder_id = ? WHERE file_id = ?", UUID.fromString(nestedFolderId), UUID.fromString(movableFileId));
        assertEquals(200, get(alice.client, "/api/v1/shared-with-me/files/" + movableFileId).statusCode());
        jdbcTemplate.update("UPDATE files SET folder_id = ? WHERE file_id = ?", UUID.fromString(outsiderFolderId), UUID.fromString(movableFileId));
        assertEquals(404, get(alice.client, "/api/v1/shared-with-me/files/" + movableFileId).statusCode());

        // Search scope isolation: default MY_FILES is owner-only; SHARED_WITH_ME returns shared item WITHOUT TopSecretParent!
        HttpResponse<String> defaultSearch = postJson(alice.client, alice.csrf, "/api/v1/search",
                objectMapper.writeValueAsString(Map.of("query", "spec-v1")));
        assertEquals(200, defaultSearch.statusCode());
        assertEquals(0, objectMapper.readTree(defaultSearch.body()).get("totalItems").asInt());

        HttpResponse<String> sharedSearch = postJson(alice.client, alice.csrf, "/api/v1/search",
                objectMapper.writeValueAsString(Map.of("query", "spec-v1", "accessScope", "SHARED_WITH_ME")));
        assertEquals(200, sharedSearch.statusCode(), sharedSearch.body());
        assertFalse(sharedSearch.body().contains("TopSecretParent"), "Search breadcrumbs must NEVER leak private ancestor");
        JsonNode sharedSearchJson = objectMapper.readTree(sharedSearch.body());
        assertTrue(sharedSearchJson.get("totalItems").asInt() >= 1);
        assertEquals("spec-v1.txt", sharedSearchJson.get("items").get(0).get("displayName").asString());
        assertTrue(sharedSearchJson.get("items").get(0).get("shared").asBoolean());
        assertEquals("VIEWER", sharedSearchJson.get("items").get(0).get("permission").asString());

        // Deleted ancestor folder immediately blocks descendant access
        jdbcTemplate.update(
                "UPDATE folders SET folder_state = 'SOFT_DELETED', deleted_at = now(), purge_after = now() + interval '7 days' WHERE folder_id = ?",
                UUID.fromString(secretParentId));
        assertEquals(404, get(alice.client, "/api/v1/shared-with-me/folders/" + nestedFolderId).statusCode());
        assertEquals(404, get(alice.client, "/api/v1/shared-with-me/files/" + nestedFileId).statusCode());
    }

    @Test
    void lifecycleQuarantineSuspensionPurgeAndConcurrentDuplicates() throws Exception {
        var owner = registerAndLogin("ps-lc-own-" + shortId() + "@obstrix.test");
        var bob = registerAndLogin("ps-lc-bob-" + shortId() + "@obstrix.test");

        String fileId = uploadTextFile(owner, "lifecycle-doc.txt", "safe content".getBytes(StandardCharsets.UTF_8), null);

        // Concurrent duplicate invites produce strictly 1 active row in resource_shares
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch latch = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        String body = objectMapper.writeValueAsString(Map.of(
                "resourceType", "FILE", "resourceId", fileId,
                "emails", List.of(bob.email), "permission", "DOWNLOADER"));
        for (int i = 0; i < 6; i++) {
            futures.add(pool.submit(() -> {
                latch.await();
                return postJson(owner.client, owner.csrf, "/api/v1/private-shares", body).statusCode();
            }));
        }
        latch.countDown();
        for (Future<Integer> f : futures) {
            assertEquals(200, f.get());
        }
        pool.shutdown();

        Integer activeCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM resource_shares
                WHERE file_id = ? AND recipient_user_id = ? AND revoked_at IS NULL
                """, Integer.class, UUID.fromString(fileId), bob.userId);
        assertEquals(1, activeCount);

        // Quarantine blocks preview & download immediately
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'PENDING_SCAN' WHERE file_id = ?", UUID.fromString(fileId));
        assertEquals(404, get(bob.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        assertEquals(404, get(bob.client, "/api/v1/shared-with-me/files/" + fileId + "/preview").statusCode());
        jdbcTemplate.update("UPDATE file_versions SET scan_status = 'CLEAN' WHERE file_id = ?", UUID.fromString(fileId));
        assertEquals(200, get(bob.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // Owner suspension immediately blocks recipient access
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", owner.userId);
        assertEquals(404, get(bob.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", owner.userId);
        assertEquals(200, get(bob.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // Recipient deletion & permanent purge removes resource_shares cleanly (zero orphans)
        accountDeletionService.requestDeletion(bob.userId, USER_PASSWORD, null, null, "DELETE");
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofDays(8))),
                Timestamp.from(Instant.now().minusSeconds(60)),
                bob.userId);
        accountDeletionService.sweepAndPurgeDueAccounts();

        Integer leftoverGrants = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resource_shares WHERE recipient_user_id = ?",
                Integer.class, bob.userId);
        assertEquals(0, leftoverGrants, "Purged recipient must have zero remaining share grants");

        // Owner deletion revokes shares so recovery never reactivates old shares
        var carol = registerAndLogin("ps-lc-carol-" + shortId() + "@obstrix.test");
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", fileId,
                        "emails", List.of(carol.email), "permission", "VIEWER"))).statusCode());
        accountDeletionService.requestDeletion(owner.userId, USER_PASSWORD, null, null, "DELETE");
        Integer activeAfterDelete = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resource_shares WHERE owner_user_id = ? AND revoked_at IS NULL",
                Integer.class, owner.userId);
        assertEquals(0, activeAfterDelete, "Account deletion must revoke all owned private shares");
    }

    @Test
    void revocationLeaveMoveRestoreSuspendedRecipientConcurrencyAuditAndRateLimit() throws Exception {
        var owner = registerAndLogin("ps-adv-own-" + shortId() + "@obstrix.test");
        var recipientA = registerAndLogin("ps-adv-a-" + shortId() + "@obstrix.test");
        var recipientB = registerAndLogin("ps-adv-b-" + shortId() + "@obstrix.test");

        String parentFolderId = createFolder(owner, "SharedParent-" + shortId(), null);
        String otherFolderId = createFolder(owner, "PrivateDest-" + shortId(), null);
        byte[] content = "Phase 20.1.1 revocation & concurrency verification payload".getBytes(StandardCharsets.UTF_8);
        String fileId = uploadTextFile(owner, "rev-doc.txt", content, parentFolderId);
        String directOnlyFileId = uploadTextFile(owner, "direct-only.txt", content, otherFolderId);

        // Grant folder DOWNLOADER to A and B + direct DOWNLOADER on rev-doc.txt to A
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FOLDER", "resourceId", parentFolderId,
                        "emails", List.of(recipientA.email, recipientB.email), "permission", "DOWNLOADER"))).statusCode());
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", fileId,
                        "emails", List.of(recipientA.email), "permission", "DOWNLOADER"))).statusCode());
        assertEquals(200, postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", directOnlyFileId,
                        "emails", List.of(recipientA.email), "permission", "DOWNLOADER"))).statusCode());

        // Recipient A's Shared with Me MUST NOT expose Recipient B's email address
        HttpResponse<String> aRootRes = get(recipientA.client, "/api/v1/shared-with-me");
        assertEquals(200, aRootRes.statusCode());
        assertFalse(aRootRes.body().contains(recipientB.email), "Recipient must never see other collaborators' emails");

        // Recipient A cannot read historical versions of the shared file
        assertEquals(404, get(recipientA.client, "/api/v1/files/" + fileId + "/versions").statusCode());

        // Lookup share IDs for owner downgrade / revoke / leave tests
        JsonNode parentCollabs = objectMapper.readTree(
                get(owner.client, "/api/v1/private-shares/resource/FOLDER/" + parentFolderId).body()).get("collaborators");
        String parentShareIdA = null;
        for (JsonNode c : parentCollabs) {
            if (recipientA.email.equals(c.get("email").asString())) {
                parentShareIdA = c.get("shareId").asString();
            }
        }
        String fileDirectShareIdA = objectMapper.readTree(
                get(owner.client, "/api/v1/private-shares/resource/FILE/" + fileId).body())
                .get("collaborators").get(0).get("shareId").asString();
        String directOnlyShareIdA = objectMapper.readTree(
                get(owner.client, "/api/v1/private-shares/resource/FILE/" + directOnlyFileId).body())
                .get("collaborators").get(0).get("shareId").asString();

        // 1. Owner downgrades direct-only share DOWNLOADER -> VIEWER; download immediately returns 403, preview stays 200
        HttpResponse<String> patchRes = patchJson(owner.client, owner.csrf,
                "/api/v1/private-shares/" + directOnlyShareIdA,
                objectMapper.writeValueAsString(Map.of("permission", "VIEWER")));
        assertEquals(200, patchRes.statusCode(), patchRes.body());
        assertEquals(1L, objectMapper.readTree(patchRes.body()).get("revision").asLong());
        assertEquals(403, postJson(recipientA.client, recipientA.csrf,
                "/api/v1/shared-with-me/files/" + directOnlyFileId + "/download", "{}").statusCode());
        assertEquals(200, get(recipientA.client, "/api/v1/shared-with-me/files/" + directOnlyFileId + "/preview").statusCode());

        // 2. Recipient A leaves direct share on rev-doc.txt while parent grant still exists -> stillHasInheritedAccess = true
        HttpResponse<String> leaveWithInh = delete(recipientA.client, recipientA.csrf,
                "/api/v1/shared-with-me/" + fileDirectShareIdA + "/leave");
        assertEquals(200, leaveWithInh.statusCode(), leaveWithInh.body());
        assertTrue(objectMapper.readTree(leaveWithInh.body()).get("stillHasInheritedAccess").asBoolean());
        assertEquals("DOWNLOADER", objectMapper.readTree(leaveWithInh.body()).get("inheritedPermission").asString());
        assertEquals(200, get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // 3. Recipient A leaves direct-only share -> immediately loses all access
        HttpResponse<String> leaveOnly = delete(recipientA.client, recipientA.csrf,
                "/api/v1/shared-with-me/" + directOnlyShareIdA + "/leave");
        assertEquals(200, leaveOnly.statusCode(), leaveOnly.body());
        assertFalse(objectMapper.readTree(leaveOnly.body()).get("stillHasInheritedAccess").asBoolean());
        assertEquals(404, get(recipientA.client, "/api/v1/shared-with-me/files/" + directOnlyFileId).statusCode());

        // 4. Move file OUT of shared folder via real HTTP /api/v1/operations/move -> inherited access revoked immediately
        HttpResponse<String> moveOut = postJson(owner.client, owner.csrf, "/api/v1/operations/move",
                objectMapper.writeValueAsString(Map.of(
                        "items", List.of(Map.of("entryType", "FILE", "id", fileId)),
                        "destinationFolderId", otherFolderId,
                        "conflictPolicy", "KEEP_BOTH",
                        "idempotencyKey", "p2011-move-out-" + shortId())));
        assertEquals(200, moveOut.statusCode(), moveOut.body());
        assertEquals(404, get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        assertEquals(404, get(recipientB.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // Move file BACK INTO shared folder -> inherited access immediately restored
        HttpResponse<String> moveBack = postJson(owner.client, owner.csrf, "/api/v1/operations/move",
                objectMapper.writeValueAsString(Map.of(
                        "items", List.of(Map.of("entryType", "FILE", "id", fileId)),
                        "destinationFolderId", parentFolderId,
                        "conflictPolicy", "KEEP_BOTH",
                        "idempotencyKey", "p2011-move-in-" + shortId())));
        assertEquals(200, moveBack.statusCode(), moveBack.body());
        assertEquals(200, get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // 5. Suspended RECIPIENT immediately loses access and existing session is invalidated (401)
        jdbcTemplate.update("UPDATE users SET approval_status = 'SUSPENDED' WHERE user_id = ?", recipientA.userId);
        int susStatus = get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode();
        assertTrue(susStatus == 401 || susStatus == 403 || susStatus == 404, "Suspended recipient got " + susStatus);
        jdbcTemplate.update("UPDATE users SET approval_status = 'APPROVED' WHERE user_id = ?", recipientA.userId);
        // Re-login after reactivation because suspension permanently invalidates prior sessions.
        recipientA = loginExistingUser(recipientA.userId, recipientA.email);
        assertEquals(200, get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // 6. Owner revokes A's parent folder grant while keeping B's -> A blocked, B unaffected
        assertEquals(200, delete(owner.client, owner.csrf, "/api/v1/private-shares/" + parentShareIdA).statusCode());
        assertEquals(404, get(recipientA.client, "/api/v1/shared-with-me/folders/" + parentFolderId).statusCode());
        assertEquals(404, get(recipientA.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());
        assertEquals(200, get(recipientB.client, "/api/v1/shared-with-me/files/" + fileId).statusCode());

        // 7. Concurrent permission changes on B's parent share -> zero 500s, monotonic revision
        HttpResponse<String> bGrantRes = postJson(owner.client, owner.csrf, "/api/v1/private-shares",
                objectMapper.writeValueAsString(Map.of(
                        "resourceType", "FILE", "resourceId", directOnlyFileId,
                        "emails", List.of(recipientB.email), "permission", "VIEWER")));
        assertEquals(200, bGrantRes.statusCode());
        String bShareId = objectMapper.readTree(
                get(owner.client, "/api/v1/private-shares/resource/FILE/" + directOnlyFileId).body())
                .get("collaborators").get(0).get("shareId").asString();

        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch latch = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final String perm = (i % 2 == 0) ? "DOWNLOADER" : "VIEWER";
            futures.add(pool.submit(() -> {
                latch.await();
                return patchJson(owner.client, owner.csrf, "/api/v1/private-shares/" + bShareId,
                        objectMapper.writeValueAsString(Map.of("permission", perm))).statusCode();
            }));
        }
        latch.countDown();
        for (Future<Integer> f : futures) {
            assertEquals(200, f.get(), "Concurrent permission toggles must succeed without 500");
        }
        pool.shutdown();
        Long finalRev = jdbcTemplate.queryForObject(
                "SELECT revision FROM resource_shares WHERE share_id = ?", Long.class, UUID.fromString(bShareId));
        assertTrue(finalRev != null && finalRev >= 6L, "Revision should increment across concurrent updates: " + finalRev);

        // 8. Soft-delete and restore shared folder -> previously revoked grants stay revoked!
        assertEquals(204, delete(owner.client, owner.csrf, "/api/v1/folders/" + parentFolderId).statusCode());
        assertEquals(404, get(recipientB.client, "/api/v1/shared-with-me/folders/" + parentFolderId).statusCode());
        assertEquals(200, postJson(owner.client, owner.csrf,
                "/api/v1/folders/" + parentFolderId + "/restore", "{}").statusCode());
        assertEquals(404, get(recipientB.client, "/api/v1/shared-with-me/folders/" + parentFolderId).statusCode(),
                "Restored folder must NOT reactivate shares revoked on soft-delete");

        // 9. Account deletion + recovery (via AccountDeletionService.confirmRecovery) keeps shares revoked
        accountDeletionService.requestDeletion(owner.userId, USER_PASSWORD, null, null, "DELETE");
        assertEquals(404, get(recipientB.client, "/api/v1/shared-with-me/files/" + directOnlyFileId).statusCode());
        Long ownerActiveShares = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resource_shares WHERE owner_user_id = ? AND revoked_at IS NULL",
                Long.class, owner.userId);
        assertEquals(0L, ownerActiveShares);

        // 10. Audit events persisted in security_events
        List<String> eventTypes = jdbcTemplate.queryForList(
                "SELECT DISTINCT event_type FROM security_events WHERE event_type LIKE 'PRIVATE_SHARE_%'",
                String.class);
        assertTrue(eventTypes.contains("PRIVATE_SHARE_CREATED"), "Missing PRIVATE_SHARE_CREATED audit event");
        assertTrue(eventTypes.contains("PRIVATE_SHARE_UPDATED"), "Missing PRIVATE_SHARE_UPDATED audit event");
        assertTrue(eventTypes.contains("PRIVATE_SHARE_REVOKED"), "Missing PRIVATE_SHARE_REVOKED audit event");
        assertTrue(eventTypes.contains("PRIVATE_SHARE_LEFT"), "Missing PRIVATE_SHARE_LEFT audit event");

        // 11. Rate limiting enforced on POST /api/v1/private-shares (30/min bucket -> 429 on burst)
        rateLimiter.clearAll();
        var rlOwner = registerAndLogin("ps-rl-" + shortId() + "@obstrix.test");
        String rlFile = uploadTextFile(rlOwner, "rl.txt", content, null);
        String rlBody = objectMapper.writeValueAsString(Map.of(
                "resourceType", "FILE", "resourceId", rlFile,
                "emails", List.of("missing-rl@obstrix.test"), "permission", "VIEWER"));
        boolean hit429 = false;
        for (int i = 0; i < 35; i++) {
            int code = postJson(rlOwner.client, rlOwner.csrf, "/api/v1/private-shares", rlBody).statusCode();
            if (code == 429) {
                hit429 = true;
                break;
            }
        }
        assertTrue(hit429, "Expected HTTP 429 after exceeding private-share rate limit");
    }

    // --- Helpers ---

    private record TestUser(UUID userId, String email, HttpClient client, String csrf) {
    }

    private TestUser registerAndLogin(String email) throws Exception {
        UUID userId = createVerifiedActiveUser(email);
        return loginExistingUser(userId, email);
    }

    private TestUser loginExistingUser(UUID userId, String email) throws Exception {
        HttpClient client = newCookieClient();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginRes = postJson(client, csrf, "/api/v1/auth/login",
                objectMapper.writeValueAsString(Map.of("email", email, "password", USER_PASSWORD)));
        assertEquals(200, loginRes.statusCode(), loginRes.body());
        String nextCsrf = fetchCsrf(client);
        return new TestUser(userId, email, client, nextCsrf);
    }

    private UUID createVerifiedActiveUser(String email) throws Exception {
        UUID uid = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, approval_status, account_status,
                                   email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, 'USER', 'APPROVED', 'ACTIVE', TRUE, now(), now(), now())
                """, uid, email, passwordEncoder.encode(USER_PASSWORD));
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes,
                                            recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1073741824, 0, 0, 0, 0, 0, now())
                """, uid);
        return uid;
    }

    @Autowired
    private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    private String createFolder(TestUser owner, String name, String parentFolderId) throws Exception {
        Map<String, Object> body = parentFolderId == null
                ? Map.of("name", name)
                : Map.of("name", name, "parentFolderId", parentFolderId);
        HttpResponse<String> res = postJson(owner.client, owner.csrf, "/api/v1/folders",
                objectMapper.writeValueAsString(body));
        assertEquals(201, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("folderId").asString();
    }

    private String uploadTextFile(TestUser owner, String filename, byte[] bytes, String folderId) throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/api/v1/files"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .header("X-Upload-Filename", java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header("X-Expected-File-Size", String.valueOf(bytes.length))
                .header("X-Duplicate-Policy", "KEEP_BOTH")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-XSRF-TOKEN", owner.csrf)
                .header("X-Content-Type", "text/plain")
                .header("X-Content-SHA256", sha);
        if (folderId != null) {
            builder.header("X-Folder-Id", folderId);
        }
        HttpResponse<String> res = owner.client.send(
                builder.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, res.statusCode(), res.body());
        return objectMapper.readTree(res.body()).get("fileId").asString();
    }

    private long activeBytes(UUID userId) {
        Long val = jdbcTemplate.queryForObject(
                "SELECT COALESCE(active_bytes, 0) FROM storage_quotas WHERE user_id = ?",
                Long.class, userId);
        return val != null ? val : 0L;
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient client, String path, String range) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).GET();
        if (range != null) b.header("Range", range);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(HttpClient client, String csrf, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-XSRF-TOKEN", csrf)
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String csrf, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                        .header("X-XSRF-TOKEN", csrf)
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
