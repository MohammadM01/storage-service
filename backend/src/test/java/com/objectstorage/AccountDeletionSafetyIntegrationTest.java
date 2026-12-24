package com.objectstorage;

import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.identity.AccountDeletionEmailSender;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.MfaService;
import com.objectstorage.identity.PasswordHasher;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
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
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 11 final safety verification using REAL disposable PostgreSQL 17 and REAL disposable
 * SeaweedFS 4.58 Testcontainers (zero touch to dev buckets, volumes, or accounts).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import({PostgresTestcontainerConfiguration.class, AccountDeletionSafetyIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "app.rate-limit.store=memory",
        "app.email-verification.required=false",
        "app.cleanup.enabled=false",
        "app.account-deletion.enabled=true",
        "app.account-deletion.recovery-window-days=7",
        "app.account-deletion.resend-cooldown-seconds=0",
        "app.mfa.enabled=true",
        "app.mfa.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "app.mfa.encryption-key-id=v1",
        "storage.s3.enabled=true",
        "storage.s3.region=us-east-1",
        "storage.s3.path-style-access=true",
        "storage.s3.auto-configure-cors=false"
})
class AccountDeletionSafetyIntegrationTest {

    private static final String PW = "Strong-Safety-Test-123!";
    private static final String NEW_PW = "Recovered-Safety-456!";
    private static final String S3_KEY = "test-access-key";
    private static final String S3_SECRET = "test-secret-key-disposable-only";
    private static final String TEST_BUCKET = "obstrix-p11-safety-test";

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

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        CapturingEmailSender capturingEmailSender() {
            return new CapturingEmailSender();
        }
    }

    static class CapturingEmailSender implements AccountDeletionEmailSender {
        final List<String> recoveryUrls = new CopyOnWriteArrayList<>();

        @Override public void sendDeletionScheduled(String toEmail, Instant purgeAfter) {}
        @Override public void sendRecoveryLink(String toEmail, String url, Instant exp) { recoveryUrls.add(url); }
        @Override public void sendAccountRecovered(String toEmail) {}
        void reset() { recoveryUrls.clear(); }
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
    @Autowired PasswordHasher passwordHasher;
    @Autowired RateLimiter rateLimiter;
    @Autowired AccountDeletionService deletionService;
    @Autowired MfaService mfaService;
    @Autowired ObjectCleanupWorker cleanupWorker;
    @Autowired ObjectStoragePort storagePort;
    @Autowired S3Client s3Client;
    @Autowired CapturingEmailSender emailSender;

    @BeforeEach
    void resetState() {
        rateLimiter.clearAll();
        emailSender.reset();
    }

    @Test
    void realSeaweedFsPurgeDeletesAllOwnedVariantsCleansCredentialsAndPreservesOtherAccount() {
        UUID actorAdmin = createUser("audit-admin-" + UUID.randomUUID() + "@example.test", "ADMIN", "APPROVED");
        UUID victim = createUser("real-purge-" + UUID.randomUUID() + "@example.test", "USER", "APPROVED");
        UUID bystander = createUser("bystander-" + UUID.randomUUID() + "@example.test", "USER", "APPROVED");

        // 1. Upload real objects to disposable SeaweedFS: ACTIVE, SUPERSEDED, SOFT_DELETED, QUARANTINED, incomplete multipart
        String activeKey = putRealObject(victim, "active-data");
        String histKey = putRealObject(victim, "historical-data");
        String trashKey = putRealObject(victim, "trash-data");
        String quarantineKey = putRealObject(victim, "quarantine-data");
        String mpKey = putRealObject(victim, "incomplete-mp-data");
        String bystanderKey = putRealObject(bystander, "bystander-intact-bytes");

        UUID f1 = UUID.randomUUID();
        UUID vActive = UUID.randomUUID();
        UUID vHist = UUID.randomUUID();
        insertFile(f1, victim, "doc.txt", "ACTIVE", null, null);
        insertVersion(vActive, f1, victim, 2, activeKey, 100L, "ACTIVE", "CLEAN");
        insertVersion(vHist, f1, victim, 1, histKey, 80L, "SUPERSEDED", "CLEAN");

        UUID fTrash = UUID.randomUUID();
        UUID vTrash = UUID.randomUUID();
        Instant pastDel = Instant.now().minus(Duration.ofDays(10));
        insertFile(fTrash, victim, "trash.txt", "SOFT_DELETED", pastDel, pastDel.plus(Duration.ofDays(7)));
        insertVersion(vTrash, fTrash, victim, 1, trashKey, 60L, "ACTIVE", "CLEAN");

        UUID fQuar = UUID.randomUUID();
        UUID vQuar = UUID.randomUUID();
        insertFile(fQuar, victim, "suspect.txt", "PENDING_CREATION", null, null);
        insertVersion(vQuar, fQuar, victim, 1, quarantineKey, 40L, "PENDING", "PENDING_SCAN");

        UUID fMp = UUID.randomUUID();
        UUID vMp = UUID.randomUUID();
        insertFile(fMp, victim, "mp.bin", "PENDING_CREATION", null, null);
        insertVersion(vMp, fMp, victim, 1, mpKey, 20L, "PENDING", "SKIPPED");

        jdbcTemplate.update("""
                UPDATE storage_quotas
                SET active_bytes = 100, historical_bytes = 80, recycle_bin_bytes = 60, pending_cleanup_bytes = 60, updated_at = now()
                WHERE user_id = ?
                """, victim);

        UUID fBy = UUID.randomUUID();
        UUID vBy = UUID.randomUUID();
        insertFile(fBy, bystander, "keep.txt", "ACTIVE", null, null);
        insertVersion(vBy, fBy, bystander, 1, bystanderKey, 50L, "ACTIVE", "CLEAN");
        jdbcTemplate.update("UPDATE storage_quotas SET active_bytes = 50 WHERE user_id = ?", bystander);

        // Seed sensitive records + preserved audit evidence
        String victimRc = "1111-2222-3333-4444";
        jdbcTemplate.update("""
                INSERT INTO user_mfa_totp (user_id, status, encrypted_secret, nonce, encryption_key_id, enabled_at, created_at, updated_at)
                VALUES (?, 'ENABLED', decode(repeat('01', 36), 'hex'), decode('0102030405060708090a0b0c', 'hex'), 'v1', now(), now(), now())
                """, victim);
        jdbcTemplate.update("""
                INSERT INTO mfa_recovery_codes (code_id, user_id, code_hash, created_at)
                VALUES (?, ?, ?, now())
                """, UUID.randomUUID(), victim, sha256Hex(victimRc.replace("-", "")));
        jdbcTemplate.update("""
                INSERT INTO notification_preferences (user_id, quota_email_enabled, suspicious_activity_email_enabled, updated_at)
                VALUES (?, TRUE, TRUE, now())
                """, victim);
        jdbcTemplate.update("""
                INSERT INTO admin_audit_logs (audit_id, actor_user_id, target_user_id, action_type, previous_state, new_state, reason, created_at)
                VALUES (?, ?, ?, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED', 'baseline', now())
                """, UUID.randomUUID(), actorAdmin, victim);

        // Schedule deletion & fast-forward victim's deadline in disposable Testcontainers DB only
        deletionService.requestDeletion(victim, PW, null, victimRc, "DELETE");
        Instant expired = Instant.now().minus(Duration.ofDays(8));
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(expired.minus(Duration.ofDays(7))), Timestamp.from(expired), victim);

        // Run permanent deletion engine against REAL SeaweedFS
        var summary = deletionService.sweepAndPurgeDueAccounts();
        assertTrue(summary.accountsPurged() >= 1, "summary=" + summary);

        // Confirm ALL 5 victim objects are physically ABSENT on real SeaweedFS (GET distinguishes NoSuchKey vs NoSuchBucket under RD-05)
        for (String key : List.of(activeKey, histKey, trashKey, quarantineKey, mpKey)) {
            assertEquals(StorageOutcome.CONFIRMED_ABSENT, storagePort.getObject(key).outcome(),
                    "Expected real SeaweedFS object deleted: " + key);
        }

        // Confirm bystander object is INTACT on real SeaweedFS
        assertTrue(storagePort.headObject(bystanderKey).isSuccess(), "Bystander object must remain intact");

        // Confirm quota released to exact 0
        var q = jdbcTemplate.queryForMap("""
                SELECT active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes
                FROM storage_quotas WHERE user_id = ?
                """, victim);
        assertEquals(0L, ((Number) q.get("active_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("historical_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("recycle_bin_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("pending_cleanup_bytes")).longValue());
        assertEquals(0L, ((Number) q.get("reserved_bytes")).longValue());

        // Confirm PII anonymized & credentials/MFA/preferences wiped, while audit log preserved
        var u = jdbcTemplate.queryForMap("SELECT account_status, email, password_hash FROM users WHERE user_id = ?", victim);
        assertEquals("PURGED", u.get("account_status"));
        assertTrue(u.get("email").toString().endsWith("@deleted.invalid"));
        assertEquals("!PURGED!", u.get("password_hash"));
        assertEquals(0L, count("SELECT COUNT(*) FROM user_mfa_totp WHERE user_id = ?", victim));
        assertEquals(0L, count("SELECT COUNT(*) FROM notification_preferences WHERE user_id = ?", victim));
        assertTrue(count("SELECT COUNT(*) FROM admin_audit_logs WHERE target_user_id = ?", victim) >= 1);
    }

    @Test
    void concurrentLastTwoAdminsAllowsOnlyOneDeletion() throws Exception {
        jdbcTemplate.update("UPDATE users SET role = 'USER' WHERE role = 'ADMIN'");
        UUID a1 = createUser("adm1-" + UUID.randomUUID() + "@example.test", "ADMIN", "APPROVED");
        UUID a2 = createUser("adm2-" + UUID.randomUUID() + "@example.test", "ADMIN", "APPROVED");

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> {
                await(start);
                try { deletionService.requestDeletion(a1, PW, null, null, "DELETE"); succeeded.incrementAndGet(); }
                catch (RuntimeException ex) { rejected.incrementAndGet(); }
            });
            Future<?> f2 = pool.submit(() -> {
                await(start);
                try { deletionService.requestDeletion(a2, PW, null, null, "DELETE"); succeeded.incrementAndGet(); }
                catch (RuntimeException ex) { rejected.incrementAndGet(); }
            });
            start.countDown();
            f1.get(15, TimeUnit.SECONDS);
            f2.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, succeeded.get(), "Exactly one admin deletion may succeed");
        assertEquals(1, rejected.get(), "Exactly one admin deletion must be blocked");
    }

    @Test
    void concurrentRecoveryVsPurgeHasAtMostOneWinner() throws Exception {
        String email = "race-" + UUID.randomUUID() + "@example.test";
        UUID uid = createUser(email, "USER", "APPROVED");
        deletionService.requestDeletion(uid, PW, null, null, "DELETE");
        deletionService.requestRecovery(email);
        String rawToken = awaitRecoveryToken();

        // Force purge_after just past now so purge and recovery collide atomically
        Instant past = Instant.now().minusSeconds(5);
        jdbcTemplate.update("UPDATE users SET disabled_at = ?, purge_after = ? WHERE user_id = ?",
                Timestamp.from(past.minus(Duration.ofDays(7))), Timestamp.from(past), uid);

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger recovered = new AtomicInteger();
        AtomicInteger purged = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> r = pool.submit(() -> {
                await(start);
                try { deletionService.confirmRecovery(rawToken, NEW_PW, null, null); recovered.incrementAndGet(); }
                catch (RuntimeException ignored) {}
            });
            Future<?> p = pool.submit(() -> {
                await(start);
                var s = deletionService.sweepAndPurgeDueAccounts();
                purged.addAndGet(s.accountsPurged());
            });
            start.countDown();
            r.get(15, TimeUnit.SECONDS);
            p.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(recovered.get() + purged.get() <= 1, "Both recovery and purge must never succeed");
        assertEquals(0, recovered.get(), "Overdue account must not recover");
    }

    @Test
    void expiredPurgeLeaseRecoveredAndConcurrentPurgeWorkersSafe() throws Exception {
        UUID uid = createUser("lease-" + UUID.randomUUID() + "@example.test", "USER", "APPROVED");
        deletionService.requestDeletion(uid, PW, null, null, "DELETE");
        Instant past = Instant.now().minus(Duration.ofDays(8));
        jdbcTemplate.update("""
                UPDATE users
                SET account_status = 'PURGING',
                    disabled_at = ?,
                    purge_after = ?,
                    purge_started_at = ?,
                    purge_lease_expires_at = now() - interval '10 minutes',
                    purge_attempts = 1
                WHERE user_id = ?
                """, Timestamp.from(past.minus(Duration.ofDays(7))), Timestamp.from(past), Timestamp.from(past), uid);

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger totalPurged = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> w1 = pool.submit(() -> { await(start); totalPurged.addAndGet(deletionService.sweepAndPurgeDueAccounts().accountsPurged()); });
            Future<?> w2 = pool.submit(() -> { await(start); totalPurged.addAndGet(deletionService.sweepAndPurgeDueAccounts().accountsPurged()); });
            start.countDown();
            w1.get(15, TimeUnit.SECONDS);
            w2.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, totalPurged.get(), "Exactly one worker must finalize the expired-lease account");
        assertEquals("PURGED", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));
    }

    @Test
    void suspendedAndRejectedCannotRecoverAndTrashSweepProtectsDisabledAccount() {
        String suspEmail = "susp-" + UUID.randomUUID() + "@example.test";
        UUID suspId = createUser(suspEmail, "USER", "SUSPENDED");
        deletionService.requestDeletion(suspId, PW, null, null, "DELETE");
        deletionService.requestRecovery(suspEmail);
        assertTrue(emailSender.recoveryUrls.isEmpty(), "Suspended account must never receive recovery link");

        String rejEmail = "rej-" + UUID.randomUUID() + "@example.test";
        UUID rejId = createUser(rejEmail, "USER", "REJECTED");
        deletionService.requestDeletion(rejId, PW, null, null, "DELETE");
        deletionService.requestRecovery(rejEmail);
        assertTrue(emailSender.recoveryUrls.isEmpty(), "Rejected account must never receive recovery link");

        // Expired SOFT_DELETED file owned by DISABLED user must NOT be swept by retention worker
        UUID disId = createUser("dis-" + UUID.randomUUID() + "@example.test", "USER", "APPROVED");
        UUID fId = UUID.randomUUID();
        UUID vId = UUID.randomUUID();
        Instant oldTrash = Instant.now().minus(Duration.ofDays(10));
        insertFile(fId, disId, "keep-trash.txt", "SOFT_DELETED", oldTrash, oldTrash.plus(Duration.ofDays(7)));
        insertVersion(vId, fId, disId, 1, "objects/" + disId + "/" + vId, 10L, "ACTIVE", "CLEAN");
        deletionService.requestDeletion(disId, PW, null, null, "DELETE");

        cleanupWorker.sweepExpiredTrash();
        assertEquals("SOFT_DELETED", jdbcTemplate.queryForObject("SELECT file_state FROM files WHERE file_id = ?", String.class, fId));
    }

    @Test
    void expiredRecoveryTokenRejected() {
        String email = "exp-" + UUID.randomUUID() + "@example.test";
        UUID uid = createUser(email, "USER", "APPROVED");
        deletionService.requestDeletion(uid, PW, null, null, "DELETE");
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = sha256Hex(raw);
        jdbcTemplate.update("""
                INSERT INTO recovery_tokens (token_id, user_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, now() - interval '1 minute', now() - interval '31 minutes')
                """, UUID.randomUUID(), uid, hash);

        assertThrows(RuntimeException.class, () -> deletionService.confirmRecovery(raw, NEW_PW, null, null));
        assertEquals("DISABLED", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));
    }

    @Test
    void mfaEnabledDeletionAndRecoveryRequireSecondFactorAndPreserveMfa() {
        String email = "mfa-" + UUID.randomUUID() + "@example.test";
        UUID uid = createUser(email, "USER", "APPROVED");
        String rc1 = "AAAA-BBBB-CCCC-DDDD";
        String rc2 = "EEEE-FFFF-1111-2222";
        jdbcTemplate.update("""
                INSERT INTO user_mfa_totp (user_id, status, encrypted_secret, nonce, encryption_key_id, enabled_at, created_at, updated_at)
                VALUES (?, 'ENABLED', decode(repeat('01', 36), 'hex'), decode('0102030405060708090a0b0c', 'hex'), 'v1', now(), now(), now())
                """, uid);
        jdbcTemplate.update("""
                INSERT INTO mfa_recovery_codes (code_id, user_id, code_hash, created_at)
                VALUES (?, ?, ?, now()), (?, ?, ?, now())
                """, UUID.randomUUID(), uid, sha256Hex(rc1.replace("-", "")),
                UUID.randomUUID(), uid, sha256Hex(rc2.replace("-", "")));

        // Deletion without MFA fails
        assertThrows(RuntimeException.class, () -> deletionService.requestDeletion(uid, PW, null, null, "DELETE"));
        assertEquals("ACTIVE", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));

        // Deletion with valid recovery code succeeds
        deletionService.requestDeletion(uid, PW, null, rc1, "DELETE");
        assertEquals("DISABLED", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));

        // Recovery without MFA fails
        deletionService.requestRecovery(email);
        String rawToken = awaitRecoveryToken();
        assertThrows(RuntimeException.class, () -> deletionService.confirmRecovery(rawToken, NEW_PW, null, null));
        assertEquals("DISABLED", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));

        // Recovery with second recovery code succeeds and PRESERVES MFA enabled
        deletionService.confirmRecovery(rawToken, NEW_PW, null, rc2);
        assertEquals("ACTIVE", jdbcTemplate.queryForObject("SELECT account_status FROM users WHERE user_id = ?", String.class, uid));
        assertTrue(mfaService.isMfaEnabled(uid), "MFA must remain enabled after account recovery");
    }

    private String awaitRecoveryToken() {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            if (!emailSender.recoveryUrls.isEmpty()) {
                return emailSender.recoveryUrls.get(0).split("#token=")[1];
            }
            try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        throw new AssertionError("Recovery email URL was not dispatched in time");
    }

    private String putRealObject(UUID ownerId, String payload) {
        String key = "p11-safety/" + ownerId + "/" + UUID.randomUUID();
        s3Client.putObject(b -> b.bucket(TEST_BUCKET).key(key).contentType("text/plain"),
                RequestBody.fromString(payload, StandardCharsets.UTF_8));
        return key;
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

    private void insertFile(UUID fileId, UUID ownerId, String name, String state, Instant delAt, Instant purgeAt) {
        jdbcTemplate.update("""
                INSERT INTO files (file_id, owner_user_id, display_name, file_state, deleted_at, purge_after, lock_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 0, now(), now())
                """, fileId, ownerId, name, state,
                delAt != null ? Timestamp.from(delAt) : null,
                purgeAt != null ? Timestamp.from(purgeAt) : null);
    }

    private void insertVersion(UUID versionId, UUID fileId, UUID ownerId, int num, String key, long size, String state, String scan) {
        jdbcTemplate.update("""
                INSERT INTO file_versions (version_id, file_id, owner_user_id, version_number, object_key, size_bytes, content_type, sha256_hex, version_state, scan_status, fencing_token, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'text/plain', '0000000000000000000000000000000000000000000000000000000000000000', ?, ?, 0, now())
                """, versionId, fileId, ownerId, num, key, size, state, scan);
    }

    private long count(String sql, Object... args) {
        Long c = jdbcTemplate.queryForObject(sql, Long.class, args);
        return c != null ? c : 0L;
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String sha256Hex(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
