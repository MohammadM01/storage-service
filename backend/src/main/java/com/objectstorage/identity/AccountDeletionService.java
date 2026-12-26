package com.objectstorage.identity;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.security.SecurityEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Core application service for Phase 11 secure account deletion, 7-day recovery window,
 * and durable permanent purge engine.
 *
 * Security invariants:
 * - Deletion requires fresh password, TOTP/recovery code (when MFA enabled), and literal "DELETE".
 * - Prevents deleting the last ACTIVE + APPROVED administrator under row locks.
 * - Immediately revokes all sessions, pending MFA challenges, verification/reset tokens,
 *   sharing links, and unfinished uploads while preserving files, versions, trash, and quota.
 * - Recovery tokens use 256-bit CSPRNG, stored strictly as lowercase SHA-256 hex digests in
 *   the existing {@code recovery_tokens} table, bounded by remaining recovery window time.
 * - Recovery preserves role, MFA, approval status, files, versions, and quota; NEVER restores
 *   revoked sessions or sharing links, and NEVER auto-authenticates.
 * - Permanent purge transitions DISABLED -> PURGING atomically (mutually exclusive with recovery),
 *   reuses {@link ObjectCleanupWorker} for verified physical deletion + exact-once quota release,
 *   and NEVER marks PURGED while unresolved storage cleanup remains.
 */
@Service
public class AccountDeletionService {

    private static final Logger log = LoggerFactory.getLogger(AccountDeletionService.class);
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{40,128}$");
    private static final String CONFIRM_WORD = "DELETE";
    private static final String GENERIC_RECOVERY_MESSAGE =
            "If an eligible account pending deletion matches that email address, a recovery link has been sent.";
    private static final String PURGED_PASSWORD_SENTINEL = "!PURGED!";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final MfaService mfaService;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final ObjectCleanupWorker objectCleanupWorker;
    private final AccountDeletionEmailSender emailSender;
    private final AccountDeletionProperties properties;
    private final EmailVerificationProperties mailIdentity;
    private final Clock clock;
    private final Executor mailExecutor;
    private final SecureRandom secureRandom = new SecureRandom();
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    @Autowired
    public AccountDeletionService(JdbcTemplate jdbcTemplate,
                                  TransactionTemplate tx,
                                  UserRepository userRepository,
                                  PasswordHasher passwordHasher,
                                  MfaService mfaService,
                                  QuotaService quotaService,
                                  FileLifecycleService fileLifecycleService,
                                  ObjectCleanupWorker objectCleanupWorker,
                                  AccountDeletionEmailSender emailSender,
                                  AccountDeletionProperties properties,
                                  EmailVerificationProperties mailIdentity,
                                  Clock clock) {
        this(jdbcTemplate, tx, userRepository, passwordHasher, mfaService, quotaService,
                fileLifecycleService, objectCleanupWorker, emailSender, properties, mailIdentity,
                clock, createDefaultMailExecutor());
    }

    AccountDeletionService(JdbcTemplate jdbcTemplate,
                           TransactionTemplate tx,
                           UserRepository userRepository,
                           PasswordHasher passwordHasher,
                           MfaService mfaService,
                           QuotaService quotaService,
                           FileLifecycleService fileLifecycleService,
                           ObjectCleanupWorker objectCleanupWorker,
                           AccountDeletionEmailSender emailSender,
                           AccountDeletionProperties properties,
                           EmailVerificationProperties mailIdentity,
                           Clock clock,
                           Executor mailExecutor) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.tx = Objects.requireNonNull(tx);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.mfaService = Objects.requireNonNull(mfaService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.objectCleanupWorker = Objects.requireNonNull(objectCleanupWorker);
        this.emailSender = Objects.requireNonNull(emailSender);
        this.properties = Objects.requireNonNull(properties);
        this.mailIdentity = Objects.requireNonNull(mailIdentity);
        this.clock = Objects.requireNonNull(clock);
        this.mailExecutor = Objects.requireNonNull(mailExecutor);
    }

    public record DeletionScheduledResult(
            boolean deletionScheduled,
            Instant disabledAt,
            Instant purgeAfter,
            int sessionsRevoked,
            int sharesRevoked,
            int uploadsCancelled
    ) {}

    public record RecoveryRequestResult(String message) {}

    public record RecoveryConfirmResult(boolean recovered, String message) {}

    public record PurgeSweepSummary(
            int leasesRecovered,
            int accountsTransitionedToPurging,
            int accountsClaimed,
            int filesEnqueued,
            int accountsPurged,
            int accountsWaitingCleanup,
            int accountsFailed
    ) {}

    /**
     * Requests account deletion with 7-day recovery window. Idempotent for already-DISABLED accounts.
     */
    public DeletionScheduledResult requestDeletion(UUID userId,
                                                   String rawPassword,
                                                   String otpCode,
                                                   String recoveryCode,
                                                   String confirmationText) {
        Objects.requireNonNull(userId, "userId must not be null");
        if (!CONFIRM_WORD.equals(confirmationText != null ? confirmationText.trim() : "")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-confirmation",
                    "Invalid Confirmation", "Type DELETE exactly to confirm account deletion.", "INVALID_CONFIRMATION");
        }
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "password-required",
                    "Password Required", "Enter your current password to confirm account deletion.", "PASSWORD_REQUIRED");
        }

        // Verify password outside DB write lock.
        UserEntity snapshot = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found",
                        "Account Not Found", "Account was not found.", "USER_NOT_FOUND"));
        if (snapshot.getAccountStatus() == AccountStatus.PURGING || snapshot.getAccountStatus() == AccountStatus.PURGED) {
            throw new ApiException(HttpStatus.CONFLICT, "account-purging",
                    "Deletion Already Finalized", "This account is already being permanently deleted.", "ACCOUNT_PURGING");
        }
        if (!snapshot.hasUsablePassword() || !passwordHasher.matchesRawHash(rawPassword, snapshot.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid-password",
                    "Invalid Password", "The password you entered is incorrect.", "INVALID_PASSWORD");
        }
        if (snapshot.getAccountStatus() == AccountStatus.DISABLED) {
            // Idempotent repeated request.
            return new DeletionScheduledResult(true, snapshot.getDisabledAt(), snapshot.getPurgeAfter(), 0, 0, 0);
        }

        // Enforce MFA when enabled.
        if (mfaService.isMfaEnabled(userId)) {
            mfaService.verifySecondFactorForSensitiveAction(userId, otpCode, recoveryCode);
        }

        final String[] emailHolder = new String[1];
        DeletionScheduledResult result = Objects.requireNonNull(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            UserEntity user = userRepository.findByIdForUpdate(userId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found",
                            "Account Not Found", "Account was not found.", "USER_NOT_FOUND"));
            if (user.getAccountStatus() == AccountStatus.DISABLED) {
                return new DeletionScheduledResult(true, user.getDisabledAt(), user.getPurgeAfter(), 0, 0, 0);
            }
            if (user.getAccountStatus() != AccountStatus.ACTIVE) {
                throw new ApiException(HttpStatus.CONFLICT, "account-purging",
                        "Deletion Already Finalized", "This account is already being permanently deleted.", "ACCOUNT_PURGING");
            }

            // Concurrency-safe last active administrator protection.
            if (user.getRole() == UserRole.ADMIN) {
                List<UUID> otherAdmins = jdbcTemplate.query("""
                        SELECT user_id FROM users
                        WHERE role = 'ADMIN'
                          AND account_status = 'ACTIVE'
                          AND approval_status = 'APPROVED'
                          AND user_id <> ?
                        FOR UPDATE
                        """,
                        (rs, i) -> rs.getObject(1, UUID.class),
                        userId);
                if (otherAdmins.isEmpty()) {
                    throw new ApiException(HttpStatus.CONFLICT, "last-admin-protected",
                            "Cannot Delete Last Administrator",
                            "At least one other active approved administrator must exist before deleting this account.",
                            "LAST_ADMIN_PROTECTED");
                }
            }

            Instant purgeAfter = now.plus(Duration.ofDays(Math.max(1, properties.getRecoveryWindowDays())))
                    .truncatedTo(ChronoUnit.MICROS);
            user.disableForDeletion(now, purgeAfter);
            userRepository.saveAndFlush(user);
            emailHolder[0] = user.getEmail();

            // Revoke sessions, MFA challenges, verification/reset/recovery tokens, shares, and active uploads.
            int sessionsRevoked = jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", user.getEmail());
            jdbcTemplate.update(
                    "UPDATE user_sessions SET revoked_at = COALESCE(revoked_at, ?) WHERE user_id = ? AND revoked_at IS NULL",
                    ts, userId);
            mfaService.invalidateChallengesForUser(userId);
            jdbcTemplate.update(
                    "UPDATE password_reset_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    ts, userId);
            jdbcTemplate.update(
                    "UPDATE email_verification_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    ts, userId);
            jdbcTemplate.update(
                    "UPDATE recovery_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    ts, userId);
            int sharesRevoked = jdbcTemplate.update(
                    "UPDATE share_links SET revoked_at = ? WHERE owner_user_id = ? AND revoked_at IS NULL",
                    ts, userId);
            jdbcTemplate.update(
                    "UPDATE resource_shares SET revoked_at = GREATEST(created_at, ?), revision = revision + 1, updated_at = GREATEST(updated_at, ?) WHERE owner_user_id = ? AND revoked_at IS NULL",
                    ts, ts, userId);
            int uploadsCancelled = cancelActiveUploads(userId, ts, "ACCOUNT_DELETION_REQUESTED");
            cancelActiveBulkOperations(userId, ts, "ACCOUNT_DELETION_REQUESTED");

            return new DeletionScheduledResult(true, now, purgeAfter, sessionsRevoked, sharesRevoked, uploadsCancelled);
        }));

        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "ACCOUNT_DELETION_REQUESTED", "HIGH", "ACCOUNT", userId,
                    null, null, null,
                    "Account deletion requested; 7-day recovery window started.",
                    null, false, null, null, "/security",
                    false, false, null, null);
        }
        if (emailHolder[0] != null) {
            String target = emailHolder[0];
            Instant deadline = result.purgeAfter();
            dispatchAsync(() -> emailSender.sendDeletionScheduled(target, deadline));
        }
        return result;
    }

    /**
     * Public account recovery request. Always returns a generic message to prevent email enumeration.
     */
    public RecoveryRequestResult requestRecovery(String rawEmail) {
        if (!properties.isEnabled() || rawEmail == null || rawEmail.isBlank()) {
            return new RecoveryRequestResult(GENERIC_RECOVERY_MESSAGE);
        }
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(rawEmail);
        } catch (IllegalArgumentException ex) {
            return new RecoveryRequestResult(GENERIC_RECOVERY_MESSAGE);
        }

        final String[] mailPayload = new String[2]; // [email, rawUrl]
        final Instant[] expiresHolder = new Instant[1];
        final UUID[] userIdHolder = new UUID[1];

        tx.executeWithoutResult(status -> {
            Instant now = nowMicros();
            List<UserEntity> opt = userRepository.findByEmail(normalized).stream().toList();
            if (opt.isEmpty()) {
                return;
            }
            UserEntity user = userRepository.findByIdForUpdate(opt.get(0).getUserId()).orElse(null);
            if (user == null) {
                return;
            }
            // Only eligible if DISABLED, inside recovery window, and not suspended/rejected.
            if (user.getAccountStatus() != AccountStatus.DISABLED
                    || user.getPurgeAfter() == null
                    || !now.isBefore(user.getPurgeAfter())
                    || user.getApprovalStatus() == ApprovalStatus.SUSPENDED
                    || user.getApprovalStatus() == ApprovalStatus.REJECTED) {
                return;
            }

            // Cooldown & hourly rate limit via recovery_tokens.
            Instant cooldownCutoff = now.minusSeconds(Math.max(1, properties.getResendCooldownSeconds()));
            Long recentCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM recovery_tokens WHERE user_id = ? AND created_at > ?",
                    Long.class, user.getUserId(), Timestamp.from(cooldownCutoff));
            if (recentCount != null && recentCount > 0L) {
                return;
            }
            Instant hourCutoff = now.minus(Duration.ofHours(1));
            Long hourlyCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM recovery_tokens WHERE user_id = ? AND created_at > ?",
                    Long.class, user.getUserId(), Timestamp.from(hourCutoff));
            if (hourlyCount != null && hourlyCount >= Math.max(1, properties.getMaxRequestsPerHour())) {
                return;
            }

            Timestamp nowTs = Timestamp.from(now);
            jdbcTemplate.update(
                    "UPDATE recovery_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    nowTs, user.getUserId());

            String rawToken = generateRawToken();
            String tokenHash = sha256Hex(rawToken);
            Instant desiredExpiry = now.plus(Duration.ofMinutes(Math.max(1, properties.getTokenExpiryMinutes())))
                    .truncatedTo(ChronoUnit.MICROS);
            Instant expiresAt = desiredExpiry.isBefore(user.getPurgeAfter()) ? desiredExpiry : user.getPurgeAfter();
            if (!expiresAt.isAfter(now)) {
                return;
            }

            jdbcTemplate.update("""
                    INSERT INTO recovery_tokens (token_id, user_id, token_hash, expires_at, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, UUID.randomUUID(), user.getUserId(), tokenHash, Timestamp.from(expiresAt), nowTs);

            String baseUrl = mailIdentity.getPublicBaseUrl();
            if (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            mailPayload[0] = user.getEmail();
            mailPayload[1] = baseUrl + "/recover-account#token=" + rawToken;
            expiresHolder[0] = expiresAt;
            userIdHolder[0] = user.getUserId();
        });

        if (userIdHolder[0] != null && securityEventService != null) {
            securityEventService.recordSafely(
                    "ACCOUNT_RECOVERY_REQUESTED", "MEDIUM", "ACCOUNT", userIdHolder[0],
                    null, null, null,
                    "Account recovery link requested for pending-deletion account.",
                    null, false, null, null, "/security",
                    false, false, null, null);
        }
        if (mailPayload[0] != null) {
            String target = mailPayload[0];
            String url = mailPayload[1];
            Instant exp = expiresHolder[0];
            dispatchAsync(() -> emailSender.sendRecoveryLink(target, url, exp));
        }
        return new RecoveryRequestResult(GENERIC_RECOVERY_MESSAGE);
    }

    /**
     * Completes account recovery atomically. Never auto-authenticates, never restores revoked
     * sessions or sharing links, and preserves role, MFA, approval status, files, and quota.
     */
    public RecoveryConfirmResult confirmRecovery(String rawToken,
                                                 String newPassword,
                                                 String otpCode,
                                                 String recoveryCode) {
        if (rawToken == null || !TOKEN_FORMAT.matcher(rawToken.trim()).matches()) {
            throw invalidRecoveryToken();
        }
        if (newPassword == null || newPassword.length() < 12 || newPassword.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "weak-password",
                    "Invalid Password", "Password must be between 12 and 128 characters.", "WEAK_PASSWORD");
        }
        String tokenHash = sha256Hex(rawToken.trim());
        // Hash outside the DB transaction.
        String encodedHash = passwordHasher.encode(newPassword).value();

        final String[] emailHolder = new String[1];
        final UUID[] userIdHolder = new UUID[1];

        tx.executeWithoutResult(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT rt.token_id, rt.user_id, rt.expires_at, rt.consumed_at, rt.invalidated_at
                    FROM recovery_tokens rt
                    WHERE rt.token_hash = ?
                    FOR UPDATE
                    """, tokenHash);
            if (rows.isEmpty()) {
                throw invalidRecoveryToken();
            }
            Map<String, Object> rt = rows.get(0);
            UUID tokenId = (UUID) rt.get("token_id");
            UUID userId = (UUID) rt.get("user_id");
            Instant expiresAt = ((Timestamp) rt.get("expires_at")).toInstant();
            if (rt.get("consumed_at") != null || rt.get("invalidated_at") != null || !expiresAt.isAfter(now)) {
                throw invalidRecoveryToken();
            }

            UserEntity user = userRepository.findByIdForUpdate(userId)
                    .orElseThrow(this::invalidRecoveryToken);
            if (user.getAccountStatus() != AccountStatus.DISABLED
                    || user.getPurgeAfter() == null
                    || !now.isBefore(user.getPurgeAfter())) {
                throw new ApiException(HttpStatus.GONE, "recovery-expired",
                        "Recovery Window Expired",
                        "This account can no longer be recovered because its recovery window has expired.",
                        "RECOVERY_WINDOW_EXPIRED");
            }
            if (user.getApprovalStatus() == ApprovalStatus.SUSPENDED
                    || user.getApprovalStatus() == ApprovalStatus.REJECTED) {
                throw new ApiException(HttpStatus.FORBIDDEN, "account-restricted",
                        "Account Restricted",
                        "This account cannot be recovered because it is suspended or rejected.",
                        "ACCOUNT_RESTRICTED");
            }

            // Require MFA when enabled (never bypass or disable MFA during recovery).
            if (mfaService.isMfaEnabled(userId)) {
                mfaService.verifySecondFactorForSensitiveAction(userId, otpCode, recoveryCode);
            }

            int consumed = jdbcTemplate.update("""
                    UPDATE recovery_tokens
                    SET consumed_at = GREATEST(created_at, ?)
                    WHERE token_id = ?
                      AND consumed_at IS NULL
                      AND invalidated_at IS NULL
                      AND expires_at > ?
                    """, ts, tokenId, ts);
            if (consumed != 1) {
                throw invalidRecoveryToken();
            }

            // Recover user state preserving role, MFA, approval_status, email_verified, files & quota.
            user.recover(now);
            userRepository.saveAndFlush(user);

            jdbcTemplate.update("""
                    UPDATE users
                    SET password_hash = ?,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE user_id = ?
                    """, encodedHash, ts, userId);

            // Invalidate remaining recovery/reset tokens and ensure zero active sessions.
            jdbcTemplate.update(
                    "UPDATE recovery_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    ts, userId);
            jdbcTemplate.update(
                    "UPDATE password_reset_tokens SET invalidated_at = ? WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL",
                    ts, userId);
            jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", user.getEmail());

            emailHolder[0] = user.getEmail();
            userIdHolder[0] = userId;
        });

        if (userIdHolder[0] != null && securityEventService != null) {
            securityEventService.recordSafely(
                    "ACCOUNT_RECOVERED", "HIGH", "ACCOUNT", userIdHolder[0],
                    null, null, null,
                    "Account recovered inside 7-day window. Files preserved; old sessions and shares stay revoked.",
                    null, true, "Account recovered",
                    "Your account was recovered. Previously revoked sessions and sharing links were not restored.",
                    "/security", false, false, null, null);
        }
        if (emailHolder[0] != null) {
            String target = emailHolder[0];
            dispatchAsync(() -> emailSender.sendAccountRecovered(target));
        }
        return new RecoveryConfirmResult(true,
                "Your account has been recovered. Sign in with your new password.");
    }

    @Scheduled(fixedDelayString = "${app.account-deletion.purge-poll-interval-ms:60000}", initialDelay = 30_000)
    public void scheduledPurgeSweep() {
        if (!properties.isEnabled()) {
            return;
        }
        sweepAndPurgeDueAccounts();
    }

    /**
     * Durable permanent deletion engine. Transitions overdue DISABLED accounts -> PURGING
     * atomically, enqueues physical cleanup jobs via existing {@link ObjectCleanupWorker},
     * verifies 0 remaining non-terminal versions/jobs, and only then anonymizes & marks PURGED.
     */
    public PurgeSweepSummary sweepAndPurgeDueAccounts() {
        int leasesRecovered = recoverExpiredPurgeLeases();
        int transitioned = transitionDueAccountsToPurging();
        int claimed = 0;
        int filesEnqueued = 0;
        int purged = 0;
        int waiting = 0;
        int failed = 0;

        java.util.Set<UUID> attemptedThisSweep = new java.util.HashSet<>();
        for (int i = 0; i < Math.max(1, properties.getPurgeBatchSize()); i++) {
            ClaimedPurge claim = claimNextPurgingAccount(attemptedThisSweep);
            if (claim == null) {
                break;
            }
            attemptedThisSweep.add(claim.userId());
            claimed++;
            try {
                int enqueued = enqueueAllOwnedObjectsForPurge(claim.userId());
                filesEnqueued += enqueued;

                // Drive physical cleanup outside any user-row DB transaction (including retries of existing jobs).
                if (enqueued > 0 || hasUnresolvedStorageCleanup(claim.userId())) {
                    objectCleanupWorker.runCleanupBatch();
                }

                // Verify ZERO remaining non-terminal file versions or cleanup jobs before finalizing.
                if (hasUnresolvedStorageCleanup(claim.userId())) {
                    markPurgeWaitingRetry(claim, "CLEANUP_IN_PROGRESS");
                    waiting++;
                } else {
                    finalizeAccountPurge(claim);
                    purged++;
                }
            } catch (RuntimeException ex) {
                log.warn("Account purge attempt failed (userId={}, ex={})",
                        claim.userId(), ex.getClass().getSimpleName());
                markPurgeWaitingRetry(claim, "PURGE_ERROR_" + ex.getClass().getSimpleName());
                failed++;
            }
        }
        return new PurgeSweepSummary(leasesRecovered, transitioned, claimed, filesEnqueued, purged, waiting, failed);
    }

    private record ClaimedPurge(UUID userId, long fencingToken, int attempts) {}

    private int recoverExpiredPurgeLeases() {
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        return jdbcTemplate.update("""
                UPDATE users
                SET purge_lease_expires_at = NULL,
                    purge_fencing_token = purge_fencing_token + 1,
                    purge_last_error = COALESCE(purge_last_error, 'LEASE_EXPIRED_RECOVERED'),
                    updated_at = GREATEST(updated_at, ?)
                WHERE account_status = 'PURGING'
                  AND purge_lease_expires_at IS NOT NULL
                  AND purge_lease_expires_at < ?
                """, ts, ts);
    }

    private int transitionDueAccountsToPurging() {
        List<UUID> transitioned = Objects.requireNonNullElse(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            List<UUID> due = jdbcTemplate.query("""
                    SELECT user_id FROM users
                    WHERE account_status = 'DISABLED'
                      AND purge_after <= ?
                    ORDER BY purge_after ASC, user_id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                    """,
                    (rs, i) -> rs.getObject(1, UUID.class),
                    ts, Math.max(1, properties.getPurgeBatchSize()));

            List<UUID> updatedIds = new java.util.ArrayList<>();
            for (UUID uid : due) {
                int updated = jdbcTemplate.update("""
                        UPDATE users
                        SET account_status = 'PURGING',
                            purge_started_at = COALESCE(purge_started_at, ?),
                            updated_at = GREATEST(updated_at, ?)
                        WHERE user_id = ?
                          AND account_status = 'DISABLED'
                          AND purge_after <= ?
                        """, ts, ts, uid, ts);
                if (updated == 1) {
                    updatedIds.add(uid);
                }
            }
            return updatedIds;
        }), List.of());

        if (securityEventService != null) {
            for (UUID uid : transitioned) {
                securityEventService.recordSafely(
                        "ACCOUNT_PURGE_STARTED", "HIGH", "ACCOUNT", uid,
                        null, null, null,
                        "Account recovery deadline elapsed; permanent purge started.",
                        null, false, null, null, null,
                        false, false, null, null);
            }
        }
        return transitioned.size();
    }

    private ClaimedPurge claimNextPurgingAccount(java.util.Set<UUID> excludedIds) {
        return tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            Timestamp lease = Timestamp.from(now.plusSeconds(Math.max(30, properties.getPurgeLeaseDurationSeconds())));
            List<Map<String, Object>> rows;
            if (excludedIds.isEmpty()) {
                rows = jdbcTemplate.queryForList("""
                        SELECT user_id, purge_fencing_token, purge_attempts
                        FROM users
                        WHERE account_status = 'PURGING'
                          AND (purge_lease_expires_at IS NULL OR purge_lease_expires_at < ?)
                          AND purge_attempts < ?
                        ORDER BY purge_after ASC, user_id ASC
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """, ts, Math.max(1, properties.getPurgeMaxAttempts()));
            } else {
                String placeholders = String.join(",", java.util.Collections.nCopies(excludedIds.size(), "?"));
                List<Object> params = new java.util.ArrayList<>();
                params.add(ts);
                params.add(Math.max(1, properties.getPurgeMaxAttempts()));
                params.addAll(excludedIds);
                rows = jdbcTemplate.queryForList("""
                        SELECT user_id, purge_fencing_token, purge_attempts
                        FROM users
                        WHERE account_status = 'PURGING'
                          AND (purge_lease_expires_at IS NULL OR purge_lease_expires_at < ?)
                          AND purge_attempts < ?
                          AND user_id NOT IN (""" + placeholders + """
                        )
                        ORDER BY purge_after ASC, user_id ASC
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """, params.toArray());
            }
            if (rows.isEmpty()) {
                return null;
            }
            UUID uid = (UUID) rows.get(0).get("user_id");
            long nextToken = ((Number) rows.get(0).get("purge_fencing_token")).longValue() + 1L;
            int nextAttempts = ((Number) rows.get(0).get("purge_attempts")).intValue() + 1;

            jdbcTemplate.update("""
                    UPDATE users
                    SET purge_lease_expires_at = ?,
                        purge_fencing_token = ?,
                        purge_attempts = ?,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE user_id = ?
                      AND account_status = 'PURGING'
                    """, lease, nextToken, nextAttempts, ts, uid);
            return new ClaimedPurge(uid, nextToken, nextAttempts);
        });
    }

    private int enqueueAllOwnedObjectsForPurge(UUID ownerUserId) {
        return Objects.requireNonNullElse(tx.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            // Cancel any remaining unfinished uploads first.
            cancelActiveUploads(ownerUserId, ts, "ACCOUNT_PURGING");

            // Revoke any remaining shares defensively.
            jdbcTemplate.update(
                    "UPDATE share_links SET revoked_at = ? WHERE owner_user_id = ? AND revoked_at IS NULL",
                    ts, ownerUserId);
            jdbcTemplate.update(
                    "UPDATE resource_shares SET revoked_at = GREATEST(created_at, ?), revision = revision + 1, updated_at = GREATEST(updated_at, ?) WHERE owner_user_id = ? AND revoked_at IS NULL",
                    ts, ts, ownerUserId);

            // Move all non-terminal owned versions to PENDING_CLEANUP and enqueue OBJECT_CLEANUP jobs.
            List<Map<String, Object>> versions = jdbcTemplate.queryForList("""
                    SELECT version_id, file_id, size_bytes, version_state
                    FROM file_versions
                    WHERE owner_user_id = ?
                      AND version_state IN ('ACTIVE', 'SUPERSEDED', 'PENDING', 'PENDING_CLEANUP')
                    ORDER BY version_id ASC
                    FOR UPDATE
                    """, ownerUserId);

            long bytesToPending = 0L;
            int enqueued = 0;

            for (Map<String, Object> v : versions) {
                UUID versionId = (UUID) v.get("version_id");
                String state = (String) v.get("version_state");
                long size = ((Number) v.get("size_bytes")).longValue();

                if (!"PENDING_CLEANUP".equals(state)) {
                    int moved = jdbcTemplate.update("""
                            UPDATE file_versions
                            SET version_state = 'PENDING_CLEANUP',
                                fencing_token = fencing_token + 1
                            WHERE version_id = ?
                              AND owner_user_id = ?
                              AND version_state IN ('ACTIVE', 'SUPERSEDED', 'PENDING')
                            """, versionId, ownerUserId);
                    if (moved == 1 && ("ACTIVE".equals(state) || "SUPERSEDED".equals(state))) {
                        bytesToPending += size;
                    }
                }

                Long existingJobs = jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM background_jobs
                        WHERE job_type = 'OBJECT_CLEANUP'
                          AND target_id = ?
                          AND job_state IN ('PENDING', 'CLAIMED')
                        """, Long.class, versionId);
                if (existingJobs == null || existingJobs == 0L) {
                    jdbcTemplate.update("""
                            INSERT INTO background_jobs (
                                job_id, job_type, target_type, target_id, payload,
                                job_state, fencing_token, attempts, max_attempts, next_run_at,
                                created_at, updated_at
                            ) VALUES (?, 'OBJECT_CLEANUP', 'FILE_VERSION', ?, '{}'::jsonb,
                                      'PENDING', 0, 0, 5, ?, ?, ?)
                            """, UUID.randomUUID(), versionId, ts, ts, ts);
                    enqueued++;
                }
            }

            // Transition parent logical files to PENDING_PURGE so cleanup worker can mark them PURGED.
            jdbcTemplate.update("""
                    UPDATE files
                    SET file_state = 'PENDING_PURGE',
                        updated_at = GREATEST(updated_at, ?)
                    WHERE owner_user_id = ?
                      AND file_state IN ('ACTIVE', 'SOFT_DELETED')
                    """, ts, ownerUserId);

            // Reconcile quota buckets into pending_cleanup_bytes once (preserving total accounted bytes).
            if (bytesToPending > 0L) {
                jdbcTemplate.update("""
                        UPDATE storage_quotas
                        SET pending_cleanup_bytes = active_bytes + historical_bytes + recycle_bin_bytes + pending_cleanup_bytes,
                            active_bytes = 0,
                            historical_bytes = 0,
                            recycle_bin_bytes = 0,
                            updated_at = GREATEST(updated_at, ?)
                        WHERE user_id = ?
                        """, ts, ownerUserId);
            }
            return enqueued;
        }), 0);
    }

    private boolean hasUnresolvedStorageCleanup(UUID ownerUserId) {
        Long remainingVersions = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM file_versions
                WHERE owner_user_id = ?
                  AND version_state NOT IN ('PURGED', 'FAILED')
                """, Long.class, ownerUserId);
        if (remainingVersions != null && remainingVersions > 0L) {
            return true;
        }
        Long remainingJobs = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM background_jobs bj
                JOIN file_versions fv ON fv.version_id = bj.target_id
                WHERE bj.job_type = 'OBJECT_CLEANUP'
                  AND fv.owner_user_id = ?
                  AND bj.job_state IN ('PENDING', 'CLAIMED', 'FAILED')
                """, Long.class, ownerUserId);
        return remainingJobs != null && remainingJobs > 0L;
    }

    private void finalizeAccountPurge(ClaimedPurge claim) {
        tx.executeWithoutResult(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            UUID uid = claim.userId();

            List<String> emails = jdbcTemplate.query(
                    "SELECT email FROM users WHERE user_id = ? AND account_status = 'PURGING' FOR UPDATE",
                    (rs, i) -> rs.getString(1), uid);
            if (emails.isEmpty()) {
                return;
            }
            String oldEmail = emails.get(0);
            String anonEmail = "purged-" + uid + "@deleted.invalid";

            // Delete credentials, MFA secrets, recovery codes, tokens, sessions, and preferences.
            jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", oldEmail);
            jdbcTemplate.update("DELETE FROM user_sessions WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM mfa_challenges WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM mfa_recovery_codes WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM user_mfa_totp WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM recovery_tokens WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM password_reset_tokens WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM email_verification_tokens WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM notification_preferences WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM user_notifications WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM security_email_outbox WHERE user_id = ?", uid);

            // Detach folder FKs on terminal purged files/uploads, remove personal navigation & bulk op metadata, and delete folder metadata.
            jdbcTemplate.update("DELETE FROM user_stars WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM user_recent_files WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM user_pinned_folders WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM user_navigation_preferences WHERE user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM folder_upload_batches WHERE owner_user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM bulk_operations WHERE owner_user_id = ?", uid);
            // Remove all private collaboration grants owned by or shared with this purged user.
            jdbcTemplate.update("DELETE FROM resource_shares WHERE owner_user_id = ? OR recipient_user_id = ?", uid, uid);
            // Nullify contributor attribution on other owners' resources (never delete another owner's files!).
            jdbcTemplate.update("UPDATE files SET created_by_user_id = NULL WHERE created_by_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE files SET last_modified_by_user_id = NULL WHERE last_modified_by_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE file_versions SET uploaded_by_user_id = NULL WHERE uploaded_by_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE folders SET created_by_user_id = NULL WHERE created_by_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE folders SET last_modified_by_user_id = NULL WHERE last_modified_by_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE upload_sessions SET actor_user_id = NULL WHERE actor_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE activity_events SET actor_user_id = NULL WHERE actor_user_id = ? AND owner_user_id <> ?", uid, uid);
            jdbcTemplate.update("UPDATE upload_sessions SET destination_folder_id = NULL WHERE owner_user_id = ?", uid);
            jdbcTemplate.update("UPDATE files SET folder_id = NULL, deleted_by_folder_id = NULL WHERE owner_user_id = ?", uid);
            jdbcTemplate.update("UPDATE folders SET parent_folder_id = NULL, deleted_by_folder_id = NULL WHERE owner_user_id = ?", uid);
            jdbcTemplate.update("DELETE FROM folders WHERE owner_user_id = ?", uid);

            // Anonymize user row while keeping FK integrity for minimized audit/security records.
            jdbcTemplate.update("""
                    UPDATE users
                    SET account_status = 'PURGED',
                        email = ?,
                        password_hash = ?,
                        purge_completed_at = ?,
                        purge_lease_expires_at = NULL,
                        purge_last_error = NULL,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE user_id = ?
                      AND account_status = 'PURGING'
                      AND purge_fencing_token = ?
                    """, anonEmail, PURGED_PASSWORD_SENTINEL, ts, ts, uid, claim.fencingToken());
        });

        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "ACCOUNT_PURGED", "INFO", "ACCOUNT", claim.userId(),
                    null, null, null,
                    "Account permanently purged after verified storage cleanup.",
                    null, false, null, null, null,
                    false, false, null, null);
        }
    }

    private void markPurgeWaitingRetry(ClaimedPurge claim, String errorCode) {
        String safe = errorCode.length() > 200 ? errorCode.substring(0, 200) : errorCode;
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE users
                SET purge_lease_expires_at = NULL,
                    purge_last_error = ?,
                    updated_at = GREATEST(updated_at, ?)
                WHERE user_id = ?
                  AND account_status = 'PURGING'
                  AND purge_fencing_token = ?
                """, safe, ts, claim.userId(), claim.fencingToken());
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "ACCOUNT_PURGE_RETRY", "MEDIUM", "ACCOUNT", claim.userId(),
                    null, null, null,
                    "Permanent purge deferred pending cleanup completion (" + safe + ").",
                    null, false, null, null, null,
                    false, false, null, null);
        }
    }

    private void cancelActiveBulkOperations(UUID userId, Timestamp ts, String reason) {
        List<UUID> opIds = jdbcTemplate.query("""
                SELECT operation_id FROM bulk_operations
                WHERE owner_user_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                """, (rs, i) -> rs.getObject(1, UUID.class), userId);
        for (UUID opId : opIds) {
            jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CANCELLED', lease_expires_at = NULL,
                        error_code = ?, error_message = 'Account deletion requested.', updated_at = ?
                    WHERE operation_id = ? AND item_state = 'PENDING'
                    """, reason, ts, opId);
            Integer claimed = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bulk_operation_items WHERE operation_id = ? AND item_state = 'CLAIMED'",
                    Integer.class, opId);
            String nextState = (claimed != null && claimed > 0) ? "CANCELLING" : "CANCELLED";
            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = ?,
                        error_summary = 'Stopped due to account deletion request.',
                        updated_at = ?,
                        completed_at = CASE WHEN ? = 'CANCELLED' THEN COALESCE(completed_at, ?) ELSE completed_at END
                    WHERE operation_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                    """, nextState, ts, nextState, ts, opId);
            if ("CANCELLED".equals(nextState)) {
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ?
                        WHERE job_type = 'BULK_OPERATION' AND target_type = 'BULK_OPERATION'
                          AND target_id = ? AND job_state = 'PENDING'
                        """, ts, opId);
            }
        }
    }

    private int cancelActiveUploads(UUID userId, Timestamp ts, String errorCode) {
        List<Map<String, Object>> activeSessions = jdbcTemplate.queryForList("""
                SELECT upload_id, target_file_id, target_version_id, expected_active_version_id
                FROM upload_sessions
                WHERE owner_user_id = ?
                  AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                ORDER BY upload_id ASC
                FOR NO KEY UPDATE
                """, userId);

        int cancelled = 0;
        for (Map<String, Object> row : activeSessions) {
            UUID uploadId = (UUID) row.get("upload_id");
            UUID targetFileId = (UUID) row.get("target_file_id");
            UUID targetVersionId = (UUID) row.get("target_version_id");
            UUID expectedActiveVersionId = (UUID) row.get("expected_active_version_id");

            int updated = jdbcTemplate.update("""
                    UPDATE upload_sessions
                    SET session_state = 'CANCELLED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = NULL,
                        last_error_code = ?,
                        updated_at = GREATEST(updated_at, ?)
                    WHERE upload_id = ?
                      AND owner_user_id = ?
                      AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN')
                    """, errorCode, ts, uploadId, userId);
            if (updated != 1) {
                continue;
            }
            cancelled++;
            if (targetFileId != null && targetVersionId != null) {
                if (expectedActiveVersionId != null) {
                    fileLifecycleService.markReplacementVersionFailed(
                            userId, targetFileId, targetVersionId, true, errorCode);
                } else {
                    fileLifecycleService.markUploadFailed(
                            userId, targetFileId, targetVersionId, true, errorCode);
                }
                quotaService.holdReservationAsPendingCleanup(userId, uploadId);
            } else {
                quotaService.releaseUploadReservationIfHeld(userId, uploadId);
            }
        }
        return cancelled;
    }

    private ApiException invalidRecoveryToken() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-recovery-token",
                "Invalid or Expired Link",
                "This account recovery link is invalid, expired, or has already been used.",
                "INVALID_RECOVERY_TOKEN");
    }

    private void dispatchAsync(Runnable task) {
        try {
            mailExecutor.execute(task);
        } catch (RejectedExecutionException ex) {
            log.warn("Account deletion email task dropped: executor queue full.");
        }
    }

    private String generateRawToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Hex(String rawToken) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Executor createDefaultMailExecutor() {
        return new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "obstrix-account-deletion-mail");
                    t.setDaemon(true);
                    return t;
                });
    }
}
