package com.objectstorage.identity;

import com.objectstorage.common.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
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
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Core application service for secure email ownership verification.
 *
 * Security invariants:
 * - Generates 256-bit CSPRNG tokens; stores strictly SHA-256 hex digests in PostgreSQL.
 * - Single-use atomic conditional UPDATE prevents replay and concurrent consumption races.
 * - Resending invalidates all prior unused tokens for the user.
 * - Enforces configurable 60s resend cooldown and hourly issuance limit per account.
 * - Never logs raw tokens, verification URLs, or credentials.
 * - Never grants ADMIN or modifies approval_status upon verification.
 * - Never holds a database transaction open during SMTP network I/O.
 */
@Service
public class EmailVerificationService {

    private static final Logger log = LoggerFactory.getLogger(EmailVerificationService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int TOKEN_RANDOM_BYTES = 32; // 256 bits
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{40,128}$");
    private static final String ANONYMOUS_RESEND_MESSAGE =
            "If an unverified account matches that email address, a verification link has been sent.";

    private final EmailVerificationTokenRepository tokenRepository;
    private final UserRepository userRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EmailVerificationEmailSender emailSender;
    private final EmailVerificationProperties properties;
    private final PasswordHasher passwordHasher;
    private final Clock clock;

    EmailVerificationService(EmailVerificationTokenRepository tokenRepository,
                             UserRepository userRepository,
                             JdbcTemplate jdbcTemplate,
                             TransactionTemplate transactionTemplate,
                             EmailVerificationEmailSender emailSender,
                             EmailVerificationProperties properties,
                             PasswordHasher passwordHasher,
                             Clock clock) {
        this.tokenRepository = Objects.requireNonNull(tokenRepository);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate);
        this.emailSender = Objects.requireNonNull(emailSender);
        this.properties = Objects.requireNonNull(properties);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.clock = Objects.requireNonNull(clock);
    }

    public record IssuedToken(UUID tokenId, String rawToken, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedToken{tokenId=" + tokenId + ", rawToken=[REDACTED], expiresAt=" + expiresAt + "}";
        }
    }

    public record ConfirmResult(boolean verified, boolean alreadyVerified, String approvalStatus) {
    }

    public record ResendResult(boolean emailSent,
                               boolean alreadyVerified,
                               int cooldownSeconds,
                               String message,
                               String errorCode) {
        public ResendResult(boolean emailSent, boolean alreadyVerified, int cooldownSeconds, String message) {
            this(emailSent, alreadyVerified, cooldownSeconds, message, null);
        }
    }

    public boolean isVerificationEnabled() {
        return properties.isEnabled();
    }

    public boolean isVerificationRequired() {
        return properties.isRequired();
    }

    /**
     * Persists a freshly hashed verification token inside an existing outer transaction
     * (e.g., {@code RegistrationCoordinator.register}) without performing SMTP I/O.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public IssuedToken issueInitialToken(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return createAndStoreToken(userId, nowMicros());
    }

    /**
     * Sends a verification email OUTSIDE any database transaction.
     * Failures are caught and logged safely without exposing tokens, URLs, or recipient emails.
     */
    public boolean sendVerificationEmailSafely(String recipientEmail, String rawToken) {
        if (!properties.isEnabled()) {
            return false;
        }
        String verificationUrl = buildVerificationUrl(rawToken);
        try {
            emailSender.sendVerificationEmail(recipientEmail, verificationUrl, properties.tokenTtl());
            return true;
        } catch (RuntimeException ex) {
            log.warn("Email verification delivery failed (reason={}). User may resend.", ex.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Atomically verifies email ownership, establishes the owner's Argon2id password,
     * consumes the single-use token, invalidates all pre-existing sessions, and invalidates
     * all other outstanding tokens for the account.
     *
     * Argon2id hashing executes strictly OUTSIDE the database transaction.
     * Refuses to modify already-verified accounts, role, or approval_status.
     */
    public ConfirmResult confirmTokenAndSetPassword(String rawToken, String rawPassword) {
        if (rawToken == null || !TOKEN_FORMAT.matcher(rawToken.trim()).matches()) {
            throw invalidOrExpired();
        }
        if (rawPassword == null || rawPassword.length() < 12 || rawPassword.length() > 128) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "validation-failed",
                    "Validation Failed",
                    "Password must be between 12 and 128 characters.",
                    "VALIDATION_FAILED");
        }
        String tokenHash = sha256Hex(rawToken.trim());
        // Hash outside the DB transaction so no JDBC connection/lock is held during Argon2id.
        EncodedPassword encoded = passwordHasher.encode(rawPassword);

        ConfirmResult result = transactionTemplate.execute(status -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);

            List<UUID> consumedUserIds = jdbcTemplate.query("""
                    UPDATE email_verification_tokens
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
                    .orElseThrow(EmailVerificationService::invalidOrExpired);

            if (user.getAccountStatus() != AccountStatus.ACTIVE
                    || user.getApprovalStatus() == ApprovalStatus.REJECTED
                    || user.getApprovalStatus() == ApprovalStatus.SUSPENDED
                    || user.isEmailVerified()) {
                // Never reset an already-verified account through email registration/verification.
                throw invalidOrExpired();
            }

            user.establishPasswordAndVerifyEmail(encoded.value(), now);
            userRepository.saveAndFlush(user);

            // Invalidate every pre-existing session and every other outstanding verification token.
            int invalidatedSessions = jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?",
                    user.getEmail());
            if (invalidatedSessions > 0) {
                log.info("Account claimed for userId={}; invalidated {} pre-existing session(s).",
                        userId, invalidatedSessions);
            }
            invalidateUnusedTokens(userId, ts);

            return new ConfirmResult(true, false, user.getApprovalStatus().name());
        });
        if (result == null) {
            throw invalidOrExpired();
        }
        return result;
    }

    /**
     * Re-issues a verification/claim token strictly for an existing UNVERIFIED account during
     * duplicate registration. Never resets or notifies verified accounts. Returns whether an
     * email was sent (caller must still emit a generic neutral response to prevent enumeration).
     */
    public boolean reissueForExistingUnverifiedEmail(String rawEmail) {
        if (!properties.isEnabled() || rawEmail == null) {
            return false;
        }
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(rawEmail);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        ResendPlan plan = transactionTemplate.execute(status -> planAnonymousResend(normalized));
        if (plan != null && plan.issuedToken() != null) {
            return sendVerificationEmailSafely(plan.email(), plan.issuedToken().rawToken());
        }
        return false;
    }

    /**
     * Legacy token-only confirmation retained strictly for non-passwordless compatibility.
     */
    @Transactional
    public ConfirmResult confirmToken(String rawToken) {
        if (rawToken == null || !TOKEN_FORMAT.matcher(rawToken.trim()).matches()) {
            throw invalidOrExpired();
        }
        String tokenHash = sha256Hex(rawToken.trim());
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        List<UUID> consumedUserIds = jdbcTemplate.query("""
                UPDATE email_verification_tokens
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
                .orElseThrow(EmailVerificationService::invalidOrExpired);

        if (user.getAccountStatus() != AccountStatus.ACTIVE
                || user.getApprovalStatus() == ApprovalStatus.REJECTED
                || user.getApprovalStatus() == ApprovalStatus.SUSPENDED) {
            throw invalidOrExpired();
        }

        boolean alreadyVerified = user.isEmailVerified();
        if (!alreadyVerified) {
            user.markEmailVerified(now);
            userRepository.saveAndFlush(user);
            // Pre-registration defense: terminate every pre-existing session for this account so an
            // attacker who pre-registered the victim's email cannot retain an authenticated session.
            int invalidatedSessions = jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?",
                    user.getEmail());
            if (invalidatedSessions > 0) {
                log.info("Email verified for userId={}; invalidated {} pre-existing session(s).",
                        userId, invalidatedSessions);
            }
        }

        // Invalidate any remaining unused tokens for this account.
        invalidateUnusedTokens(userId, ts);

        return new ConfirmResult(true, alreadyVerified, user.getApprovalStatus().name());
    }

    /**
     * Scheduled bounded-batch cleanup of expired, consumed, or invalidated verification tokens.
     * Strictly preserves rows inside the cooldown and 1-hour resend rate-limit windows.
     */
    @Scheduled(
            fixedDelayString = "${app.email-verification.cleanup-interval-ms:900000}",
            initialDelay = 60_000)
    public void scheduledCleanupExpiredTokens() {
        int deleted = cleanupExpiredTokensBatch();
        if (deleted > 0) {
            log.info("Cleaned up {} expired/consumed email verification token(s).", deleted);
        }
    }

    @Transactional
    public int cleanupExpiredTokensBatch() {
        Instant now = nowMicros();
        long retentionSeconds = Math.max(
                Duration.ofHours(properties.getTokenCleanupRetentionHours()).toSeconds(),
                Duration.ofHours(1).toSeconds() + properties.getResendCooldownSeconds() + 60L);
        Timestamp cutoff = Timestamp.from(now.minusSeconds(retentionSeconds));
        int batchSize = properties.getTokenCleanupBatchSize();

        return jdbcTemplate.update("""
                DELETE FROM email_verification_tokens
                WHERE token_id IN (
                    SELECT token_id
                    FROM email_verification_tokens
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

    /**
     * Resends a verification link for an authenticated user, returning exact cooldown state
     * so the frontend can display an accurate countdown. SMTP runs strictly outside DB tx.
     */
    public ResendResult resendForAuthenticatedUser(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        ResendPlan plan = transactionTemplate.execute(status -> planAuthenticatedResend(userId));
        if (plan == null) {
            throw new IllegalStateException("Unexpected null resend plan");
        }
        if (plan.alreadyVerified()) {
            return new ResendResult(false, true, 0, "Your email address is already verified.");
        }
        if (plan.throttledErrorCode() != null) {
            return new ResendResult(false, false, plan.retryAfterSeconds(), plan.throttledMessage(), plan.throttledErrorCode());
        }
        boolean sent = sendVerificationEmailSafely(plan.email(), plan.issuedToken().rawToken());
        if (!sent) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "email-delivery-unavailable",
                    "Email Delivery Unavailable",
                    "We could not send the verification email right now. Please try again shortly.",
                    "EMAIL_DELIVERY_UNAVAILABLE");
        }
        return new ResendResult(
                true,
                false,
                properties.getResendCooldownSeconds(),
                "A new verification email has been sent.");
    }

    /**
     * Public anonymous resend endpoint — always returns a neutral generic response to prevent
     * email enumeration. Enforces account cooldown and hourly limits silently.
     */
    public ResendResult resendForAnonymousEmail(String rawEmail) {
        if (!properties.isEnabled() || rawEmail == null) {
            return neutralAccepted();
        }
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(rawEmail);
        } catch (IllegalArgumentException ex) {
            return neutralAccepted();
        }

        ResendPlan plan = transactionTemplate.execute(status -> planAnonymousResend(normalized));
        if (plan != null && plan.issuedToken() != null) {
            sendVerificationEmailSafely(plan.email(), plan.issuedToken().rawToken());
        }
        return neutralAccepted();
    }

    String buildVerificationUrl(String rawToken) {
        String encoded = URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
        // Use URL fragment (#token=...) so tokens are never transmitted in HTTP request URLs or logs.
        return properties.getPublicBaseUrl() + "/verify-email#token=" + encoded;
    }

    static String generateRawToken() {
        byte[] bytes = new byte[TOKEN_RANDOM_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Hex(String rawToken) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private ResendPlan planAuthenticatedResend(UUID userId) {
        UserEntity user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                        "Authentication is required.", "UNAUTHORIZED"));

        if (user.getAccountStatus() != AccountStatus.ACTIVE
                || user.getApprovalStatus() == ApprovalStatus.REJECTED
                || user.getApprovalStatus() == ApprovalStatus.SUSPENDED) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "account-restricted", "Account Restricted",
                    "This account is not eligible for email verification.", "ACCOUNT_RESTRICTED");
        }
        if (user.isEmailVerified()) {
            return new ResendPlan(user.getEmail(), true, null, null, null, 0);
        }

        Instant now = nowMicros();
        long cooldownRemaining = computeCooldownRemainingSeconds(userId, now);
        if (cooldownRemaining > 0) {
            return new ResendPlan(
                    user.getEmail(),
                    false,
                    null,
                    "RESEND_COOLDOWN",
                    "Please wait " + cooldownRemaining + " seconds before requesting another verification email.",
                    (int) Math.min(Integer.MAX_VALUE, cooldownRemaining));
        }
        long hourlyRemaining = computeHourlyWindowRemainingSeconds(userId, now);
        if (hourlyRemaining > 0) {
            return new ResendPlan(
                    user.getEmail(),
                    false,
                    null,
                    "RESEND_LIMIT_EXCEEDED",
                    "Too many verification emails have been requested. Please try again later.",
                    (int) Math.min(Integer.MAX_VALUE, hourlyRemaining));
        }

        invalidateUnusedTokens(userId, Timestamp.from(now));
        IssuedToken issued = createAndStoreToken(userId, now);
        return new ResendPlan(user.getEmail(), false, issued, null, null, 0);
    }

    private ResendPlan planAnonymousResend(String normalizedEmail) {
        var opt = userRepository.findByEmail(normalizedEmail);
        if (opt.isEmpty()) {
            return null;
        }
        UserEntity user = userRepository.findByIdForUpdate(opt.get().getUserId()).orElse(null);
        if (user == null
                || user.isEmailVerified()
                || user.getAccountStatus() != AccountStatus.ACTIVE
                || user.getApprovalStatus() == ApprovalStatus.REJECTED
                || user.getApprovalStatus() == ApprovalStatus.SUSPENDED) {
            return null;
        }

        Instant now = nowMicros();
        if (computeCooldownRemainingSeconds(user.getUserId(), now) > 0) {
            return null;
        }
        if (computeHourlyWindowRemainingSeconds(user.getUserId(), now) > 0) {
            return null;
        }

        invalidateUnusedTokens(user.getUserId(), Timestamp.from(now));
        IssuedToken issued = createAndStoreToken(user.getUserId(), now);
        return new ResendPlan(user.getEmail(), false, issued, null, null, 0);
    }

    private IssuedToken createAndStoreToken(UUID userId, Instant now) {
        String rawToken = generateRawToken();
        String tokenHash = sha256Hex(rawToken);
        Instant expiresAt = now.plus(properties.tokenTtl());
        EmailVerificationTokenEntity entity =
                EmailVerificationTokenEntity.create(userId, tokenHash, now, expiresAt);
        tokenRepository.save(entity);
        return new IssuedToken(entity.getTokenId(), rawToken, expiresAt);
    }

    private void invalidateUnusedTokens(UUID userId, Timestamp ts) {
        jdbcTemplate.update("""
                UPDATE email_verification_tokens
                SET invalidated_at = GREATEST(created_at, ?)
                WHERE user_id = ?
                  AND consumed_at IS NULL
                  AND invalidated_at IS NULL
                """, ts, userId);
    }

    private long computeCooldownRemainingSeconds(UUID userId, Instant now) {
        int cooldownSecs = properties.getResendCooldownSeconds();
        if (cooldownSecs <= 0) {
            return 0L;
        }
        List<Timestamp> latest = jdbcTemplate.query("""
                SELECT created_at
                FROM email_verification_tokens
                WHERE user_id = ?
                ORDER BY created_at DESC
                LIMIT 1
                """, (rs, rowNum) -> rs.getTimestamp(1), userId);
        if (latest.isEmpty()) {
            return 0L;
        }
        Instant nextAllowed = latest.get(0).toInstant().plusSeconds(cooldownSecs);
        if (!now.isBefore(nextAllowed)) {
            return 0L;
        }
        return Math.max(1L, Duration.between(now, nextAllowed).toSeconds() + 1L);
    }

    private long computeHourlyWindowRemainingSeconds(UUID userId, Instant now) {
        Instant windowStart = now.minus(Duration.ofHours(1));
        List<Timestamp> recent = jdbcTemplate.query("""
                SELECT created_at
                FROM email_verification_tokens
                WHERE user_id = ?
                  AND created_at >= ?
                ORDER BY created_at ASC
                """, (rs, rowNum) -> rs.getTimestamp(1), userId, Timestamp.from(windowStart));
        if (recent.size() < properties.getMaxResendsPerHour()) {
            return 0L;
        }
        Instant oldestReset = recent.get(0).toInstant().plus(Duration.ofHours(1));
        return Math.max(1L, Duration.between(now, oldestReset).toSeconds() + 1L);
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ResendResult neutralAccepted() {
        return new ResendResult(false, false, 0, ANONYMOUS_RESEND_MESSAGE);
    }

    private static ApiException invalidOrExpired() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "invalid-or-expired-token",
                "Invalid or Expired Link",
                "This verification link is invalid, has already been used, or has expired. Please request a new one.",
                "INVALID_OR_EXPIRED_TOKEN");
    }

    private record ResendPlan(String email,
                              boolean alreadyVerified,
                              IssuedToken issuedToken,
                              String throttledErrorCode,
                              String throttledMessage,
                              int retryAfterSeconds) {
    }
}
