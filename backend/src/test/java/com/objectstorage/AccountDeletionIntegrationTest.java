package com.objectstorage;

import com.objectstorage.identity.AccountDeletionEmailSender;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.mockito.Mockito;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestcontainerConfiguration.class, AccountDeletionIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "server.servlet.session.cookie.secure=false",
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.account-deletion.enabled=true",
        "app.account-deletion.recovery-window-days=7",
        "app.account-deletion.resend-cooldown-seconds=0"
})
class AccountDeletionIntegrationTest {

    private static final String PW = "Strong-Delete-Test-123!";
    private static final String NEW_PW = "Recovered-New-Pass-456!";

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        CapturingDeletionEmailSender capturingDeletionEmailSender() {
            return new CapturingDeletionEmailSender();
        }

        @Bean
        @Primary
        ObjectStoragePort stubStoragePort() {
            return Mockito.mock(ObjectStoragePort.class);
        }
    }

    static class CapturingDeletionEmailSender implements AccountDeletionEmailSender {
        final List<String> scheduledEmails = new CopyOnWriteArrayList<>();
        final List<String> recoveryUrls = new CopyOnWriteArrayList<>();
        final List<String> recoveredEmails = new CopyOnWriteArrayList<>();

        @Override
        public void sendDeletionScheduled(String toEmail, Instant purgeAfter) {
            scheduledEmails.add(toEmail);
        }

        @Override
        public void sendRecoveryLink(String toEmail, String recoveryUrl, Instant expiresAt) {
            recoveryUrls.add(recoveryUrl);
        }

        @Override
        public void sendAccountRecovered(String toEmail) {
            recoveredEmails.add(toEmail);
        }

        void reset() {
            scheduledEmails.clear();
            recoveryUrls.clear();
            recoveredEmails.clear();
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;
    @Autowired AccountDeletionService deletionService;
    @Autowired CapturingDeletionEmailSender emailSender;
    @Autowired ObjectStoragePort storagePort;

    private final Set<String> deletedKeys = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean failDelete = new AtomicBoolean(false);
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setup() {
        rateLimiter.clearAll();
        emailSender.reset();
        deletedKeys.clear();
        failDelete.set(false);
        Mockito.reset(storagePort);
        Mockito.when(storagePort.deleteObject(Mockito.anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            if (failDelete.get()) {
                return StorageResult.failure(StorageOutcome.TRANSIENT_FAILURE, 503, "Transient", "simulated");
            }
            deletedKeys.add(key);
            return StorageResult.success(null);
        });
    }

    @Test
    void deletionRevokesAccessAndSharesAndRecoveryRestoresFilesWithoutShares() throws Exception {
        String email = "del-" + UUID.randomUUID() + "@example.test";
        UUID userId = createUser(email, "USER", "APPROVED");
        UUID fileId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String objectKey = "objects/" + userId + "/" + versionId;
        seedActiveFile(userId, fileId, versionId, objectKey, 2048L);
        UUID shareId = seedShareLink(userId, fileId, versionId);

        HttpClient client = newClient();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginRes = postJson(client, "/api/v1/auth/login",
                Map.of("email", email, "password", PW), csrf);
        assertEquals(200, loginRes.statusCode());
        csrf = fetchCsrf(client);

        // Wrong confirmation word rejected
        HttpResponse<String> badConfirm = postJson(client, "/api/v1/account/delete",
                Map.of("password", PW, "confirmation", "delete"), csrf);
        assertEquals(400, badConfirm.statusCode());

        // Wrong password rejected
        HttpResponse<String> badPw = postJson(client, "/api/v1/account/delete",
                Map.of("password", "WrongPassword123!", "confirmation", "DELETE"), csrf);
        assertEquals(401, badPw.statusCode());

        // Valid deletion request succeeds and schedules 7-day window
        HttpResponse<String> delRes = postJson(client, "/api/v1/account/delete",
                Map.of("password", PW, "confirmation", "DELETE"), csrf);
        assertEquals(200, delRes.statusCode());
        JsonNode delBody = mapper.readTree(delRes.body());
        assertTrue(delBody.get("deletionScheduled").asBoolean());

        // Session invalidated immediately
        HttpResponse<String> meAfter = get(client, "/api/v1/auth/me");
        assertEquals(401, meAfter.statusCode());

        // Share link revoked immediately
        Timestamp revokedAt = jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM share_links WHERE share_link_id = ?", Timestamp.class, shareId);
        assertNotNull(revokedAt);

        // File & quota preserved during 7-day recovery window
        String fileState = jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, fileId);
        assertEquals("ACTIVE", fileState);

        // Idempotent repeated service call does not throw
        var repeat = deletionService.requestDeletion(userId, PW, null, null, "DELETE");
        assertTrue(repeat.deletionScheduled());

        // Public recovery request returns generic message and emits #token= link
        HttpClient anon = newClient();
        String anonCsrf = fetchCsrf(anon);
        HttpResponse<String> recReq = postJson(anon, "/api/v1/auth/account-recovery/request",
                Map.of("email", email), anonCsrf);
        assertEquals(200, recReq.statusCode());
        assertEquals(1, emailSender.recoveryUrls.size());
        String rawToken = emailSender.recoveryUrls.get(0).split("#token=")[1];

        // Confirm recovery succeeds and preserves files & quota but NOT share link
        HttpResponse<String> recConfirm = postJson(anon, "/api/v1/auth/account-recovery/confirm",
                Map.of("token", rawToken, "password", NEW_PW), anonCsrf);
        assertEquals(200, recConfirm.statusCode());

        // Replaying consumed token fails
        HttpResponse<String> replay = postJson(anon, "/api/v1/auth/account-recovery/confirm",
                Map.of("token", rawToken, "password", NEW_PW), anonCsrf);
        assertEquals(400, replay.statusCode());

        // Account is ACTIVE again, NOT auto-authenticated, share link still revoked
        assertEquals(401, get(anon, "/api/v1/auth/me").statusCode());
        String statusAfter = jdbcTemplate.queryForObject(
                "SELECT account_status FROM users WHERE user_id = ?", String.class, userId);
        assertEquals("ACTIVE", statusAfter);
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM share_links WHERE share_link_id = ?", Timestamp.class, shareId));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, fileId));
    }

    @Test
    void lastActiveAdminCannotBeDeleted() {
        // Ensure no other active approved admin exists during this assertion
        jdbcTemplate.update("UPDATE users SET role = 'USER' WHERE role = 'ADMIN'");
        String email = "lastadmin-" + UUID.randomUUID() + "@example.test";
        UUID adminId = createUser(email, "ADMIN", "APPROVED");

        var ex = assertThrows(RuntimeException.class,
                () -> deletionService.requestDeletion(adminId, PW, null, null, "DELETE"));
        assertTrue(ex.getMessage().toLowerCase().contains("administrator"));
    }

    @Test
    void purgeDeletesOwnedObjectsReleasesQuotaOnceAndBlocksOnStorageFailure() {
        String victimEmail = "purge-" + UUID.randomUUID() + "@example.test";
        String otherEmail = "keep-" + UUID.randomUUID() + "@example.test";
        UUID victimId = createUser(victimEmail, "USER", "APPROVED");
        UUID otherId = createUser(otherEmail, "USER", "APPROVED");

        UUID vFileId = UUID.randomUUID();
        UUID vVerId = UUID.randomUUID();
        String vKey = "objects/" + victimId + "/" + vVerId;
        seedActiveFile(victimId, vFileId, vVerId, vKey, 4096L);

        UUID oFileId = UUID.randomUUID();
        UUID oVerId = UUID.randomUUID();
        String oKey = "objects/" + otherId + "/" + oVerId;
        seedActiveFile(otherId, oFileId, oVerId, oKey, 1024L);

        // Schedule deletion and fast-forward victim's purge_after in disposable Testcontainers DB only
        deletionService.requestDeletion(victimId, PW, null, null, "DELETE");
        Instant past = Instant.now().minus(Duration.ofDays(8));
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(past.minus(Duration.ofDays(7))), Timestamp.from(past), victimId);

        // Simulate storage outage -> MUST remain PURGING and NOT release quota or mark PURGED
        failDelete.set(true);
        var deferred = deletionService.sweepAndPurgeDueAccounts();
        assertTrue(deferred.accountsWaitingCleanup() >= 1);
        assertEquals("PURGING", jdbcTemplate.queryForObject(
                "SELECT account_status FROM users WHERE user_id = ?", String.class, victimId));
        long stillAccounted = jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, victimId);
        assertEquals(4096L, stillAccounted);

        // Now restore storage and force cleanup job immediate retry -> purges cleanly
        failDelete.set(false);
        jdbcTemplate.update("UPDATE background_jobs SET next_run_at = now() - interval '1 second' WHERE job_type = 'OBJECT_CLEANUP'");
        jdbcTemplate.update("UPDATE users SET purge_lease_expires_at = NULL WHERE user_id = ?", victimId);

        var completed = deletionService.sweepAndPurgeDueAccounts();
        assertTrue(completed.accountsPurged() >= 1,
                () -> "completed=" + completed
                        + " jobs=" + jdbcTemplate.queryForList("SELECT job_state, last_error, attempts FROM background_jobs WHERE job_type = 'OBJECT_CLEANUP'")
                        + " versions=" + jdbcTemplate.queryForList("SELECT version_state FROM file_versions WHERE owner_user_id = ?", victimId)
                        + " user=" + jdbcTemplate.queryForMap("SELECT account_status, purge_attempts, purge_last_error FROM users WHERE user_id = ?", victimId));
        assertTrue(deletedKeys.contains(vKey));
        assertFalse(deletedKeys.contains(oKey));

        // Victim anonymized & PURGED; quota released to 0; unrelated user untouched
        String victimStatus = jdbcTemplate.queryForObject(
                "SELECT account_status FROM users WHERE user_id = ?", String.class, victimId);
        String victimEmailAfter = jdbcTemplate.queryForObject(
                "SELECT email FROM users WHERE user_id = ?", String.class, victimId);
        assertEquals("PURGED", victimStatus);
        assertTrue(victimEmailAfter.endsWith("@deleted.invalid"));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT pending_cleanup_bytes FROM storage_quotas WHERE user_id = ?", Long.class, victimId));

        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT account_status FROM users WHERE user_id = ?", String.class, otherId));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT file_state FROM files WHERE file_id = ?", String.class, oFileId));
    }

    private UUID createUser(String email, String role, String approval) {
        UUID id = UUID.randomUUID();
        String hash = passwordHasher.encode(PW).value();
        jdbcTemplate.update("""
                INSERT INTO users (user_id, email, password_hash, role, account_status, approval_status, email_verified, email_verified_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', ?, TRUE, now(), now(), now())
                """, id, email, hash, role, approval);
        jdbcTemplate.update("""
                INSERT INTO storage_quotas (user_id, max_quota_bytes, active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes, updated_at)
                VALUES (?, 1048576, 0, 0, 0, 0, 0, now())
                """, id);
        return id;
    }

    private void seedActiveFile(UUID ownerId, UUID fileId, UUID versionId, String objectKey, long bytes) {
        jdbcTemplate.update("""
                INSERT INTO files (file_id, owner_user_id, display_name, file_state, lock_version, created_at, updated_at)
                VALUES (?, ?, 'test.txt', 'ACTIVE', 0, now(), now())
                """, fileId, ownerId);
        jdbcTemplate.update("""
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, 1, ?, ?, 'text/plain', '0000000000000000000000000000000000000000000000000000000000000000', 'ACTIVE', 'CLEAN', 0, now())
                """, versionId, fileId, ownerId, objectKey, bytes);
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = active_bytes + ? WHERE user_id = ?", bytes, ownerId);
    }

    private UUID seedShareLink(UUID ownerId, UUID fileId, UUID versionId) {
        UUID id = UUID.randomUUID();
        String hash = String.format("%064x", id.getMostSignificantBits() & Long.MAX_VALUE);
        jdbcTemplate.update("""
                INSERT INTO share_links (share_link_id, owner_user_id, file_version_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, ?, now() + interval '1 day', now())
                """, id, ownerId, versionId, hash);
        return id;
    }

    private HttpClient newClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = get(client, "/api/v1/auth/csrf");
        return mapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, Object body, String csrf) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
