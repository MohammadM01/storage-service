package com.objectstorage.identity;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.security.SecurityEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Core application service for secure forgot-password / password-reset recovery.
 *
 * Security invariants:
 * - Dedicated {@code password_reset_tokens} table keeps tokens strictly purpose-separated from
 *   {@code email_verification_tokens} and {@code recovery_tokens} (account deletion recovery).
 * - Only email-verified, ACTIVE, non-suspended, non-rejected accounts may receive or redeem tokens.
 * - Generic responses + bounded async SMTP dispatch minimize enumeration and timing differences.
 * - 256-bit CSPRNG tokens stored solely as SHA-256 hex digests; 15-min default TTL.
 * - Atomic conditional UPDATE prevents replay and concurrent reset races (strictly 1 winner).
 * - Argon2id hashing runs OUTSIDE DB transactions.
 * - Successful reset invalidates ALL existing sessions and ALL outstanding reset tokens,
 *   never auto-authenticates, and dispatches a password-change security notification email.
 * - Never logs raw tokens, passwords, hashes, URLs, or recipient email addresses.
 */
@Service
public class PasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{40,128}$");
    private static final String GENERIC_REQUEST_MESSAGE =
            "If an eligible verified account matches that email address, a password reset link has been sent.";

    private final PasswordResetTokenRepository tokenRepository;
    private final UserRepository userRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PasswordResetEmailSender emailSender;
    private final PasswordResetProperties properties;
    private final EmailVerificationProperties mailIdentity;
    private final PasswordHasher passwordHasher;
    private final Clock clock;
    private final Executor mailExecutor;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    @Autowired
    public PasswordResetService(PasswordResetTokenRepository tokenRepository,
                                UserRepository userRepository,
                                JdbcTemplate jdbcTemplate,
                                TransactionTemplate transactionTemplate,
                                PasswordResetEmailSender emailSender,
                                PasswordResetProperties properties,
                                EmailVerificationProperties mailIdentity,
                                PasswordHasher passwordHasher,
                                Clock clock) {
        this(tokenRepository, userRepository, jdbcTemplate, transactionTemplate, emailSender,
                properties, mailIdentity, passwordHasher, clock, createDefaultMailExecutor());
    }

    PasswordResetService(PasswordResetTokenRepository tokenRepository,
                         UserRepository userRepository,
                         JdbcTemplate jdbcTemplate,
                         TransactionTemplate transactionTemplate,
                         PasswordResetEmailSender emailSender,
                         PasswordResetProperties properties,
                         EmailVerificationProperties mailIdentity,
                         PasswordHasher passwordHasher,
                         Clock clock,
                         Executor mailExecutor) {
        this.tokenRepository = Objects.requireNonNull(tokenRepository);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate);
        this.emailSender = Objects.requireNonNull(emailSender);
        this.properties = Objects.requireNonNull(properties);
        this.mailIdentity = Objects.requireNonNull(mailIdentity);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.clock = Objects.requireNonNull(clock);
        this.mailExecutor = Objects.requireNonNull(mailExecutor);
    }

    public record RequestResult(String message) {
    }

    public record ConfirmResult(boolean reset, String message) {
    }

    /**
     * Initiates forgot-password recovery with generic non-enumerating response.
     * SMTP delivery executes asynchronously on a bounded executor (outside any DB tx) to
     * minimize observable response-time differences between eligible and ineligible emails.
     */
    public RequestResult requestReset(String rawEmail) {
        if (!properties.isEnabled() || rawEmail == null) {
            return genericAccepted();
        }
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(rawEmail);
        } catch (IllegalArgumentException ex) {
            return genericAccepted();
        }

        // Perform a uniform dummy hash so missing vs existing lookups stay closer in cost.
        EmailVerificationService.sha256Hex(normalized);

        IssuedReset plan = transactionTemplate.execute(status -> planResetIssuance(normalized));
        if (plan != null) {
            String resetUrl = buildResetUrl(plan.rawToken());
            dispatchAsync(() -> sendResetEmailSafely(plan.email(), resetUrl));
        }
        return genericAccepted();
    }

    /**
     * Atomically consumes a single-use reset token, updates the user's Argon2id password,
     * invalidates all existing sessions and outstanding reset tokens, and sends a security
     * notification email. Never auto-authenticates and never bypasses suspension/rejection/approval.
     */
    public ConfirmResult confirmReset(String rawToken, String rawNewPassword) {
        if (rawToken == null || !TOKEN_FORMAT.matcher(rawToken.trim()).matches()) {
            throw invalidOrExpired();
        }
        if (rawNewPassword == null || rawNewPassword.length() < 12 || rawNewPassword.length() > 128) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "validation-failed",
                    "Validation Failed",
                    "Password must be between 12 and 128 characters.",
                    "VALIDATION_FAILED");
        }

        String tokenHash = EmailVerificationService.sha256Hex(rawToken.trim());
        // Hash strictly outside the database transaction.
        EncodedPassword encoded = passwordHasher.encode(rawNewPassword);

        ChangedAccount changed = transactionTemplate.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            List<UUID> consumedUserIds = jdbcTemplate.query("""
                    UPDATE password_reset_tokens
                    SET consumed_at = GREATEST(created_at, ?)
                    WHERE token_hash = ?
                      AND consumed_at IS NULL
                      AND invalidated_at IS NULL
                      AND expires_at > ?
                    RETURNING user_id
                    """,
                    (rs, rowNum) -> rs.getObject(1, UUID.class),
                    ts, tokenHash, ts);

            if (consumedUserIds.isEmpty()) {
                throw invalidOrExpired();
            }

            UUID userId = consumedUserIds.get(0);
            UserEntity user = userRepository.findByIdForUpdate(userId)
                    .orElseThrow(PasswordResetService::invalidOrExpired);

            if (user.getAccountStatus() != AccountStatus.ACTIVE
                    || !user.isEmailVerified()
                    || user.getApprovalStatus() == ApprovalStatus.REJECTED
                    || user.getApprovalStatus() == ApprovalStatus.SUSPENDED) {
                throw invalidOrExpired();
            }

            user.resetPassword(encoded.value(), now);
            userRepository.saveAndFlush(user);

            // Immediately revoke every active session, session metadata, pending MFA challenge, and remaining reset token.
            // Never disables or bypasses MFA enrollment!
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = 'PASSWORD_RESET'
                    WHERE user_id = ? AND revoked_at IS NULL
                    """, ts, userId);
            jdbcTemplate.update("""
                    INSERT INTO login_history_events (
                        event_id, user_id, public_session_id, event_type, outcome,
                        auth_method, browser_name, os_name, device_category, masked_ip, failure_code, occurred_at
                    ) VALUES (?, ?, NULL, 'PASSWORD_RESET_INVALIDATION', 'INFO', NULL, 'System', 'System', 'UNKNOWN', 'system', NULL, ?)
                    """, UUID.randomUUID(), userId, ts);
            int revokedSessions = jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?",
                    user.getEmail());
            jdbcTemplate.update("""
                    UPDATE mfa_challenges
                    SET invalidated_at = GREATEST(created_at, ?)
                    WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL
                    """, ts, userId);
            invalidateUnusedTokens(userId, ts);
            log.info("Password reset completed for userId={}; invalidated {} session(s).", userId, revokedSessions);
            return new ChangedAccount(userId, user.getEmail(), now);
        });

        if (changed == null) {
            throw invalidOrExpired();
        }
        dispatchAsync(() -> sendPasswordChangedSafely(changed.email(), changed.changedAt()));
        if (securityEventService != null) {
            securityEventService.recordSafely("PASSWORD_CHANGED", "INFO", "ACCOUNT", changed.userId(),
                    null, null, null, "Account password updated via recovery link.", null,
                    true, "Password changed", "Your password was updated and all previous sessions were signed out.",
                    "/settings/security", false, false, null, null);
        }
        return new ConfirmResult(
                true,
                "Your password has been updated. All existing sessions were signed out. Please sign in with your new password.");
    }

    @Scheduled(
            fixedDelayString = "${app.password-reset.cleanup-interval-ms:900000}",
            initialDelay = 90_000)
    public void scheduledCleanupExpiredTokens() {
        int deleted = cleanupExpiredTokensBatch();
        if (deleted > 0) {
            log.info("Cleaned up {} expired/consumed password reset token(s).", deleted);
        }
    }

    /**
     * Bounded-batch cleanup of expired/consumed/invalidated reset tokens.
     * Strictly preserves still-valid tokens and recent tokens inside the 1-hour rate-limit/cooldown windows.
     */
    @Transactional
    public int cleanupExpiredTokensBatch() {
        Instant now = nowMicros();
        long retentionSeconds = Math.max(
                Duration.ofHours(properties.getTokenCleanupRetentionHours()).toSeconds(),
                Duration.ofHours(1).toSeconds() + properties.getResendCooldownSeconds() + 60L);
        Timestamp cutoff = Timestamp.from(now.minusSeconds(retentionSeconds));
        int batchSize = properties.getTokenCleanupBatchSize();

        return jdbcTemplate.update("""
                DELETE FROM password_reset_tokens
                WHERE token_id IN (
                    SELECT token_id
                    FROM password_reset_tokens
                    WHERE created_at < ?
                      AND (
                          (consumed_at IS NOT NULL AND consumed_at < ?)
                          OR (invalidated_at IS NOT NULL AND invalidated_at < ?)
                          OR expires_at < ?
                      )
                    ORDER BY created_at ASC
                    LIMIT ?
                )
                """, cutoff, cutoff, cutoff, cutoff, batchSize);
    }

    String buildResetUrl(String rawToken) {
        String encoded = URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
        return mailIdentity.getPublicBaseUrl() + "/reset-password#token=" + encoded;
    }

    private IssuedReset planResetIssuance(String normalizedEmail) {
        var opt = userRepository.findByEmail(normalizedEmail);
        if (opt.isEmpty()) {
            return null;
        }
        UserEntity user = userRepository.findByIdForUpdate(opt.get().getUserId()).orElse(null);
        if (user == null
                || user.getAccountStatus() != AccountStatus.ACTIVE
                || !user.isEmailVerified()
                || user.getApprovalStatus() == ApprovalStatus.REJECTED
                || user.getApprovalStatus() == ApprovalStatus.SUSPENDED) {
            return null;
        }

        Instant now = nowMicros();
        if (isOnCooldown(user.getUserId(), now) || isHourlyLimitReached(user.getUserId(), now)) {
            return null;
        }

        invalidateUnusedTokens(user.getUserId(), Timestamp.from(now));
        String rawToken = EmailVerificationService.generateRawToken();
        String tokenHash = EmailVerificationService.sha256Hex(rawToken);
        Instant expiresAt = now.plus(properties.tokenTtl());
        tokenRepository.save(PasswordResetTokenEntity.create(user.getUserId(), tokenHash, now, expiresAt));
        return new IssuedReset(user.getEmail(), rawToken);
    }

    private boolean isOnCooldown(UUID userId, Instant now) {
        int cooldownSecs = properties.getResendCooldownSeconds();
        if (cooldownSecs <= 0) {
            return false;
        }
        List<Timestamp> latest = jdbcTemplate.query("""
                SELECT created_at FROM password_reset_tokens
                WHERE user_id = ?
                ORDER BY created_at DESC
                LIMIT 1
                """, (rs, i) -> rs.getTimestamp(1), userId);
        return !latest.isEmpty() && now.isBefore(latest.get(0).toInstant().plusSeconds(cooldownSecs));
    }

    private boolean isHourlyLimitReached(UUID userId, Instant now) {
        Timestamp windowStart = Timestamp.from(now.minus(Duration.ofHours(1)));
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM password_reset_tokens
                WHERE user_id = ? AND created_at >= ?
                """, Integer.class, userId, windowStart);
        return count != null && count >= properties.getMaxRequestsPerHour();
    }

    private void invalidateUnusedTokens(UUID userId, Timestamp ts) {
        jdbcTemplate.update("""
                UPDATE password_reset_tokens
                SET invalidated_at = GREATEST(created_at, ?)
                WHERE user_id = ?
                  AND consumed_at IS NULL
                  AND invalidated_at IS NULL
                """, ts, userId);
    }

    private void dispatchAsync(Runnable task) {
        try {
            mailExecutor.execute(task);
        } catch (RejectedExecutionException ex) {
            log.warn("Password recovery email task rejected due to saturated mail executor.");
        }
    }

    private void sendResetEmailSafely(String recipientEmail, String resetUrl) {
        try {
            emailSender.sendPasswordResetEmail(recipientEmail, resetUrl, properties.tokenTtl());
        } catch (RuntimeException ex) {
            log.warn("Password reset email delivery failed (reason={}).", ex.getClass().getSimpleName());
        }
    }

    private void sendPasswordChangedSafely(String recipientEmail, Instant changedAt) {
        try {
            emailSender.sendPasswordChangedNotification(recipientEmail, changedAt);
        } catch (RuntimeException ex) {
            log.warn("Password-changed notification delivery failed (reason={}).", ex.getClass().getSimpleName());
        }
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static RequestResult genericAccepted() {
        return new RequestResult(GENERIC_REQUEST_MESSAGE);
    }

    private static ApiException invalidOrExpired() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "invalid-or-expired-token",
                "Invalid or Expired Link",
                "This password reset link is invalid, has already been used, or has expired. Please request a new one.",
                "INVALID_OR_EXPIRED_TOKEN");
    }

    private static Executor createDefaultMailExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "obstrix-password-mail");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private record IssuedReset(String email, String rawToken) {
        @Override
        public String toString() {
            return "IssuedReset{email='[REDACTED]', rawToken=[REDACTED]}";
        }
    }

    private record ChangedAccount(UUID userId, String email, Instant changedAt) {
    }
}
