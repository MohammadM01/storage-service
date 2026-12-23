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

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Core service for optional RFC 6238 TOTP Two-Factor Authentication.
 *
 * Enforces:
 * - AES-256-GCM encrypted TOTP secrets with per-row nonce, key_id, and user-bound AAD.
 * - Atomic OTP replay prevention via {@code last_used_time_step < matchedStep}.
 * - 10 single-use SHA-256 hashed high-entropy recovery codes (80-bit each).
 * - Session- and user-bound 5-minute login challenges (max 5 failed attempts).
 * - Immediate revocation of other sessions on security-sensitive MFA changes.
 * - Full audit trail in {@code mfa_audit_events} without logging secrets/OTPs/codes.
 */
@Service
public class MfaService {

    private static final Logger log = LoggerFactory.getLogger(MfaService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // 32 chars (5 bits/char)

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final MfaSecretCipher secretCipher;
    private final TotpVerifier totpVerifier;
    private final MfaNotificationSender notificationSender;
    private final MfaProperties properties;
    private final Clock clock;
    private final Executor mailExecutor;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    @Autowired
    public MfaService(JdbcTemplate jdbcTemplate,
                      TransactionTemplate transactionTemplate,
                      UserRepository userRepository,
                      PasswordHasher passwordHasher,
                      MfaSecretCipher secretCipher,
                      TotpVerifier totpVerifier,
                      MfaNotificationSender notificationSender,
                      MfaProperties properties,
                      Clock clock) {
        this(jdbcTemplate, transactionTemplate, userRepository, passwordHasher, secretCipher,
                totpVerifier, notificationSender, properties, clock, createDefaultMailExecutor());
    }

    MfaService(JdbcTemplate jdbcTemplate,
               TransactionTemplate transactionTemplate,
               UserRepository userRepository,
               PasswordHasher passwordHasher,
               MfaSecretCipher secretCipher,
               TotpVerifier totpVerifier,
               MfaNotificationSender notificationSender,
               MfaProperties properties,
               Clock clock,
               Executor mailExecutor) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.secretCipher = Objects.requireNonNull(secretCipher);
        this.totpVerifier = Objects.requireNonNull(totpVerifier);
        this.notificationSender = Objects.requireNonNull(notificationSender);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
        this.mailExecutor = Objects.requireNonNull(mailExecutor);
    }

    public record MfaAuditEventDto(UUID eventId, String eventType, String detailCode, Instant occurredAt) {
    }

    public record MfaStatusDto(
            boolean mfaAvailable,
            boolean enabled,
            boolean pendingEnrollment,
            Instant pendingExpiresAt,
            int remainingRecoveryCodes,
            Instant enabledAt,
            List<MfaAuditEventDto> recentEvents
    ) {
    }

    public record EnrollmentStartDto(String manualKey, String otpauthUri, Instant expiresAt) {
        @Override
        public String toString() {
            return "EnrollmentStartDto{manualKey=[REDACTED], otpauthUri=[REDACTED], expiresAt=" + expiresAt + "}";
        }
    }

    public record RecoveryCodesDto(List<String> recoveryCodes) {
        @Override
        public String toString() {
            return "RecoveryCodesDto{count=" + recoveryCodes.size() + ", codes=[REDACTED]}";
        }
    }

    public record ChallengeDto(UUID challengeId, Instant expiresAt) {
    }

    public boolean isMfaAvailable() {
        return properties.isEnabled() && secretCipher.isConfigured();
    }

    @Transactional(readOnly = true)
    public boolean isMfaEnabled(UUID userId) {
        if (!isMfaAvailable()) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_mfa_totp WHERE user_id = ? AND status = 'ENABLED'",
                Integer.class, userId);
        return count != null && count > 0;
    }

    @Transactional(readOnly = true)
    public MfaStatusDto getStatus(UUID userId) {
        Instant now = nowMicros();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT status, enrollment_expires_at, enabled_at FROM user_mfa_totp WHERE user_id = ?",
                userId);
        boolean enabled = false;
        boolean pending = false;
        Instant pendingExp = null;
        Instant enabledAt = null;
        if (!rows.isEmpty()) {
            String status = (String) rows.get(0).get("status");
            Timestamp expTs = (Timestamp) rows.get(0).get("enrollment_expires_at");
            Timestamp enTs = (Timestamp) rows.get(0).get("enabled_at");
            if ("ENABLED".equals(status)) {
                enabled = true;
                enabledAt = enTs != null ? enTs.toInstant() : null;
            } else if ("PENDING".equals(status) && expTs != null && expTs.toInstant().isAfter(now)) {
                pending = true;
                pendingExp = expTs.toInstant();
            }
        }
        int remainingCodes = enabled
                ? Objects.requireNonNullElse(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM mfa_recovery_codes WHERE user_id = ? AND consumed_at IS NULL",
                        Integer.class, userId), 0)
                : 0;
        List<MfaAuditEventDto> events = jdbcTemplate.query("""
                SELECT event_id, event_type, detail_code, occurred_at
                FROM mfa_audit_events
                WHERE user_id = ?
                ORDER BY occurred_at DESC
                LIMIT 20
                """,
                (rs, i) -> new MfaAuditEventDto(
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("detail_code"),
                        rs.getTimestamp("occurred_at").toInstant()),
                userId);
        return new MfaStatusDto(isMfaAvailable(), enabled, pending, pendingExp, remainingCodes, enabledAt, events);
    }

    public EnrollmentStartDto startEnrollment(UUID userId, String rawPassword) {
        ensureAvailable();
        UserSnapshot user = requireEligibleVerifiedUserAndVerifyPassword(userId, rawPassword);

        byte[] secretBytes = totpVerifier.generateSecretBytes();
        MfaSecretCipher.EncryptedPayload enc = secretCipher.encrypt(userId, secretBytes);
        Instant now = nowMicros();
        Instant expiresAt = now.plus(properties.enrollmentTtl());

        transactionTemplate.executeWithoutResult(tx -> {
            if (isMfaEnabled(userId)) {
                throw new ApiException(HttpStatus.CONFLICT, "mfa-already-enabled",
                        "Two-Factor Already Enabled",
                        "Disable existing two-factor authentication before enrolling a new authenticator.",
                        "MFA_ALREADY_ENABLED");
            }
            jdbcTemplate.update("DELETE FROM user_mfa_totp WHERE user_id = ? AND status = 'PENDING'", userId);
            jdbcTemplate.update("""
                    INSERT INTO user_mfa_totp (
                        user_id, status, encrypted_secret, nonce, encryption_key_id,
                        enrollment_expires_at, last_used_time_step, enabled_at, created_at, updated_at
                    ) VALUES (?, 'PENDING', ?, ?, ?, ?, NULL, NULL, ?, ?)
                    """,
                    userId, enc.ciphertext(), enc.nonce(), enc.keyId(),
                    Timestamp.from(expiresAt), Timestamp.from(now), Timestamp.from(now));
            insertAudit(userId, "ENROLLMENT_STARTED", null, now);
        });

        String manualKey = Base32Codec.encodeNoPadding(secretBytes);
        String otpauthUri = totpVerifier.buildOtpAuthUri(properties.getIssuer(), user.email(), secretBytes);
        return new EnrollmentStartDto(manualKey, otpauthUri, expiresAt);
    }

    @Transactional
    public RecoveryCodesDto confirmEnrollment(UUID userId, String otpCode, String currentSessionId) {
        ensureAvailable();
        Instant now = nowMicros();
        UserEntity user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "Unauthorized", "Authentication is required.", "UNAUTHORIZED"));

        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT status, encrypted_secret, nonce, encryption_key_id, enrollment_expires_at
                FROM user_mfa_totp
                WHERE user_id = ?
                FOR UPDATE
                """, userId);
        if (rows.isEmpty() || !"PENDING".equals(rows.get(0).get("status"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "no-pending-enrollment",
                    "No Pending Enrollment", "Start two-factor setup first.", "MFA_NO_PENDING_ENROLLMENT");
        }
        Timestamp expTs = (Timestamp) rows.get(0).get("enrollment_expires_at");
        if (expTs == null || !expTs.toInstant().isAfter(now)) {
            jdbcTemplate.update("DELETE FROM user_mfa_totp WHERE user_id = ? AND status = 'PENDING'", userId);
            throw new ApiException(HttpStatus.BAD_REQUEST, "enrollment-expired",
                    "Enrollment Expired", "Two-factor setup expired. Start enrollment again.", "MFA_ENROLLMENT_EXPIRED");
        }

        byte[] secretBytes = secretCipher.decrypt(
                userId,
                (byte[]) rows.get(0).get("encrypted_secret"),
                (byte[]) rows.get(0).get("nonce"),
                (String) rows.get(0).get("encryption_key_id"));
        OptionalLong matchedStep = totpVerifier.verifyCode(secretBytes, otpCode, now);
        if (matchedStep.isEmpty()) {
            insertAudit(userId, "MFA_CHALLENGE_FAILED", "ENROLL_INVALID_OTP", now);
            throw invalidOtp();
        }

        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE user_mfa_totp
                SET status = 'ENABLED',
                    enrollment_expires_at = NULL,
                    enabled_at = ?,
                    last_used_time_step = ?,
                    updated_at = ?
                WHERE user_id = ? AND status = 'PENDING'
                """, ts, matchedStep.getAsLong(), ts, userId);

        List<String> plaintextCodes = replaceRecoveryCodes(userId, now);
        revokeOtherSessions(userId, user.getEmail(), currentSessionId);
        invalidateChallengesForUser(userId);
        insertAudit(userId, "MFA_ENABLED", null, now);
        dispatchNotice(user.getEmail(), "Two-factor authentication enabled",
                "TOTP two-factor authentication was enabled on your OBSTRIX account.", now);
        return new RecoveryCodesDto(plaintextCodes);
    }

    @Transactional
    public ChallengeDto createLoginChallenge(UUID userId, String sessionId) {
        ensureAvailable();
        Instant now = nowMicros();
        invalidateChallengesForUser(userId);
        UUID challengeId = UUID.randomUUID();
        Instant expiresAt = now.plus(properties.challengeTtl());
        jdbcTemplate.update("""
                INSERT INTO mfa_challenges (
                    challenge_id, user_id, session_id, failed_attempts, max_attempts,
                    expires_at, created_at
                ) VALUES (?, ?, ?, 0, ?, ?, ?)
                """,
                challengeId, userId, sessionId, properties.getChallengeMaxAttempts(),
                Timestamp.from(expiresAt), Timestamp.from(now));
        return new ChallengeDto(challengeId, expiresAt);
    }

    /**
     * Verifies a login challenge using either a 6-digit TOTP code (with atomic replay guard)
     * or a single-use recovery code. Binds strictly to the initiating session ID.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public UUID verifyLoginChallenge(UUID challengeId, String sessionId, String otpCode, String recoveryCode) {
        ensureAvailable();
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT user_id, session_id, failed_attempts, max_attempts, expires_at, consumed_at, invalidated_at
                FROM mfa_challenges
                WHERE challenge_id = ?
                FOR UPDATE
                """, challengeId);
        if (rows.isEmpty()) {
            throw invalidChallenge();
        }
        Map<String, Object> ch = rows.get(0);
        UUID userId = (UUID) ch.get("user_id");
        String boundSessionId = (String) ch.get("session_id");
        int failedAttempts = ((Number) ch.get("failed_attempts")).intValue();
        int maxAttempts = ((Number) ch.get("max_attempts")).intValue();
        Instant expiresAt = ((Timestamp) ch.get("expires_at")).toInstant();
        if (boundSessionId == null || !boundSessionId.equals(sessionId)
                || ch.get("consumed_at") != null
                || ch.get("invalidated_at") != null
                || !expiresAt.isAfter(now)
                || failedAttempts >= maxAttempts) {
            if (ch.get("invalidated_at") == null && ch.get("consumed_at") == null && !expiresAt.isAfter(now)) {
                jdbcTemplate.update("UPDATE mfa_challenges SET invalidated_at = ? WHERE challenge_id = ?", ts, challengeId);
                insertAudit(userId, "MFA_CHALLENGE_FAILED", "EXPIRED_CHALLENGE", now);
            }
            throw invalidChallenge();
        }

        boolean hasOtp = otpCode != null && !otpCode.isBlank();
        boolean hasRecovery = recoveryCode != null && !recoveryCode.isBlank();
        if (hasOtp == hasRecovery) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-mfa-request",
                    "Invalid Verification Input",
                    "Provide either a 6-digit authenticator code or a recovery code.",
                    "INVALID_MFA_REQUEST");
        }

        boolean passed;
        String detailCode;
        if (hasOtp) {
            VerificationAttempt attempt = verifyTotpAtomic(userId, otpCode, now);
            passed = attempt.verified();
            detailCode = attempt.reason();
        } else {
            passed = consumeRecoveryCodeAtomic(userId, recoveryCode, ts);
            detailCode = passed ? "RECOVERY_CODE" : "INVALID_RECOVERY_CODE";
        }

        if (!passed) {
            int nextFails = failedAttempts + 1;
            boolean lock = nextFails >= maxAttempts;
            jdbcTemplate.update("""
                    UPDATE mfa_challenges
                    SET failed_attempts = ?,
                        invalidated_at = CASE WHEN ? THEN ? ELSE invalidated_at END
                    WHERE challenge_id = ?
                    """, nextFails, lock, ts, challengeId);
            insertAudit(userId, "MFA_CHALLENGE_FAILED", lock ? "CHALLENGE_LOCKED" : detailCode, now);
            if (lock) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "mfa-challenge-locked",
                        "Too Many Failed Attempts",
                        "Too many invalid codes. Please sign in again to start a new challenge.",
                        "MFA_CHALLENGE_LOCKED");
            }
            throw hasRecovery ? invalidRecoveryCode() : invalidOtp();
        }

        int consumed = jdbcTemplate.update("""
                UPDATE mfa_challenges
                SET consumed_at = ?
                WHERE challenge_id = ?
                  AND consumed_at IS NULL
                  AND invalidated_at IS NULL
                """, ts, challengeId);
        if (consumed != 1) {
            throw invalidChallenge();
        }

        insertAudit(userId, hasRecovery ? "RECOVERY_CODE_USED" : "MFA_CHALLENGE_PASSED", detailCode, now);
        if (hasRecovery) {
            userRepository.findById(userId).ifPresent(u ->
                    dispatchNotice(u.getEmail(), "Recovery code used for sign-in",
                            "A single-use MFA recovery code was used to sign in to your OBSTRIX account.", now));
        }
        return userId;
    }

    /**
     * Verifies a second factor (OTP or single-use recovery code) for sensitive authenticated
     * actions such as bulk session revocation.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public void verifySecondFactorForSensitiveAction(UUID userId, String otpCode, String recoveryCode) {
        ensureAvailable();
        boolean hasOtp = otpCode != null && !otpCode.isBlank();
        boolean hasRecovery = recoveryCode != null && !recoveryCode.isBlank();
        if (hasOtp == hasRecovery) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-mfa-request",
                    "Second Factor Required",
                    "Provide either a 6-digit authenticator code or a valid recovery code.",
                    "INVALID_MFA_REQUEST");
        }
        Instant now = nowMicros();
        boolean verified = hasOtp
                ? verifyTotpAtomic(userId, otpCode, now).verified()
                : consumeRecoveryCodeAtomic(userId, recoveryCode, Timestamp.from(now));
        if (!verified) {
            insertAudit(userId, "MFA_CHALLENGE_FAILED",
                    hasOtp ? "SENSITIVE_ACTION_INVALID_OTP" : "SENSITIVE_ACTION_INVALID_RECOVERY", now);
            throw hasOtp ? invalidOtp() : invalidRecoveryCode();
        }
    }

    public RecoveryCodesDto regenerateRecoveryCodes(UUID userId, String rawPassword, String otpCode, String currentSessionId) {
        ensureAvailable();
        UserSnapshot user = requireEligibleVerifiedUserAndVerifyPassword(userId, rawPassword);
        return transactionTemplate.execute(tx -> {
            Instant now = nowMicros();
            VerificationAttempt attempt = verifyTotpAtomic(userId, otpCode, now);
            if (!attempt.verified()) {
                insertAudit(userId, "MFA_CHALLENGE_FAILED", attempt.reason(), now);
                throw invalidOtp();
            }
            List<String> codes = replaceRecoveryCodes(userId, now);
            revokeOtherSessions(userId, user.email(), currentSessionId);
            insertAudit(userId, "RECOVERY_CODES_REGENERATED", null, now);
            dispatchNotice(user.email(), "MFA recovery codes regenerated",
                    "New two-factor recovery codes were generated. All previous recovery codes are now invalid.", now);
            return new RecoveryCodesDto(codes);
        });
    }

    public void disableMfa(UUID userId, String rawPassword, String otpCode, String recoveryCode, String currentSessionId) {
        ensureAvailable();
        UserSnapshot user = requireEligibleVerifiedUserAndVerifyPassword(userId, rawPassword);
        boolean hasOtp = otpCode != null && !otpCode.isBlank();
        boolean hasRecovery = recoveryCode != null && !recoveryCode.isBlank();
        if (hasOtp == hasRecovery) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-mfa-request",
                    "Second Factor Required",
                    "Provide either a 6-digit authenticator code or a valid recovery code to disable 2FA.",
                    "INVALID_MFA_REQUEST");
        }

        transactionTemplate.executeWithoutResult(tx -> {
            Instant now = nowMicros();
            if (!isMfaEnabled(userId)) {
                throw new ApiException(HttpStatus.CONFLICT, "mfa-not-enabled",
                        "Two-Factor Not Enabled", "Two-factor authentication is not currently enabled.",
                        "MFA_NOT_ENABLED");
            }
            boolean verified = hasOtp
                    ? verifyTotpAtomic(userId, otpCode, now).verified()
                    : consumeRecoveryCodeAtomic(userId, recoveryCode, Timestamp.from(now));
            if (!verified) {
                insertAudit(userId, "MFA_CHALLENGE_FAILED", hasOtp ? "DISABLE_INVALID_OTP" : "DISABLE_INVALID_RECOVERY", now);
                throw hasOtp ? invalidOtp() : invalidRecoveryCode();
            }
            jdbcTemplate.update("DELETE FROM mfa_recovery_codes WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM user_mfa_totp WHERE user_id = ?", userId);
            invalidateChallengesForUser(userId);
            revokeOtherSessions(userId, user.email(), currentSessionId);
            insertAudit(userId, "MFA_DISABLED", hasRecovery ? "VIA_RECOVERY_CODE" : "VIA_OTP", now);
            dispatchNotice(user.email(), "Two-factor authentication disabled",
                    "TOTP two-factor authentication was disabled on your OBSTRIX account.", now);
        });
    }

    public void invalidateChallengesForUser(UUID userId) {
        jdbcTemplate.update("""
                UPDATE mfa_challenges
                SET invalidated_at = GREATEST(created_at, ?)
                WHERE user_id = ?
                  AND consumed_at IS NULL
                  AND invalidated_at IS NULL
                """, Timestamp.from(nowMicros()), userId);
    }

    @Scheduled(fixedDelayString = "${app.mfa.cleanup-interval-ms:900000}", initialDelay = 120_000)
    public void scheduledCleanupExpiredMfaRecords() {
        int cleaned = cleanupExpiredRecordsBatch();
        if (cleaned > 0) {
            log.info("Cleaned up {} expired MFA challenge/enrollment record(s).", cleaned);
        }
    }

    @Transactional
    public int cleanupExpiredRecordsBatch() {
        Instant now = nowMicros();
        Timestamp cutoff = Timestamp.from(now.minus(Duration.ofHours(properties.getCleanupRetentionHours())));
        int batch = properties.getCleanupBatchSize();
        int challenges = jdbcTemplate.update("""
                DELETE FROM mfa_challenges
                WHERE challenge_id IN (
                    SELECT challenge_id FROM mfa_challenges
                    WHERE created_at < ?
                      AND (consumed_at IS NOT NULL OR invalidated_at IS NOT NULL OR expires_at < ?)
                    ORDER BY created_at ASC
                    LIMIT ?
                )
                """, cutoff, Timestamp.from(now), batch);
        int pending = jdbcTemplate.update("""
                DELETE FROM user_mfa_totp
                WHERE status = 'PENDING' AND enrollment_expires_at < ?
                """, Timestamp.from(now));
        return challenges + pending;
    }

    private VerificationAttempt verifyTotpAtomic(UUID userId, String otpCode, Instant now) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT encrypted_secret, nonce, encryption_key_id, last_used_time_step
                FROM user_mfa_totp
                WHERE user_id = ? AND status = 'ENABLED'
                """, userId);
        if (rows.isEmpty()) {
            return new VerificationAttempt(false, "MFA_NOT_ENABLED");
        }
        Map<String, Object> r = rows.get(0);
        byte[] secretBytes = secretCipher.decrypt(
                userId,
                (byte[]) r.get("encrypted_secret"),
                (byte[]) r.get("nonce"),
                (String) r.get("encryption_key_id"));
        OptionalLong matchedStep = totpVerifier.verifyCode(secretBytes, otpCode, now);
        if (matchedStep.isEmpty()) {
            return new VerificationAttempt(false, "INVALID_OTP");
        }
        long step = matchedStep.getAsLong();
        // Atomic replay prevention across concurrent requests and multiple instances!
        int updated = jdbcTemplate.update("""
                UPDATE user_mfa_totp
                SET last_used_time_step = ?, updated_at = ?
                WHERE user_id = ?
                  AND status = 'ENABLED'
                  AND (last_used_time_step IS NULL OR last_used_time_step < ?)
                """, step, Timestamp.from(now), userId, step);
        if (updated != 1) {
            return new VerificationAttempt(false, "REPLAY_BLOCKED");
        }
        return new VerificationAttempt(true, "TOTP");
    }

    private boolean consumeRecoveryCodeAtomic(UUID userId, String rawRecoveryCode, Timestamp ts) {
        String normalized = normalizeRecoveryCode(rawRecoveryCode);
        if (normalized == null) {
            return false;
        }
        String hash = EmailVerificationService.sha256Hex(normalized);
        int updated = jdbcTemplate.update("""
                UPDATE mfa_recovery_codes
                SET consumed_at = ?
                WHERE user_id = ?
                  AND code_hash = ?
                  AND consumed_at IS NULL
                """, ts, userId, hash);
        return updated == 1;
    }

    private List<String> replaceRecoveryCodes(UUID userId, Instant now) {
        jdbcTemplate.update("DELETE FROM mfa_recovery_codes WHERE user_id = ?", userId);
        List<String> plaintext = new ArrayList<>(properties.getRecoveryCodeCount());
        Timestamp ts = Timestamp.from(now);
        for (int i = 0; i < properties.getRecoveryCodeCount(); i++) {
            String code = generateRecoveryCode();
            String hash = EmailVerificationService.sha256Hex(normalizeRecoveryCode(code));
            jdbcTemplate.update("""
                    INSERT INTO mfa_recovery_codes (code_id, user_id, code_hash, created_at)
                    VALUES (?, ?, ?, ?)
                    """, UUID.randomUUID(), userId, hash, ts);
            plaintext.add(code);
        }
        return plaintext;
    }

    private static String generateRecoveryCode() {
        StringBuilder sb = new StringBuilder(19); // XXXX-XXXX-XXXX-XXXX (16 chars = 80 bits entropy)
        for (int i = 0; i < 16; i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(RECOVERY_ALPHABET.charAt(RANDOM.nextInt(RECOVERY_ALPHABET.length())));
        }
        return sb.toString();
    }

    static String normalizeRecoveryCode(String raw) {
        if (raw == null) return null;
        String cleaned = raw.trim().toUpperCase(Locale.ROOT).replace("-", "").replace(" ", "");
        return cleaned.length() == 16 ? cleaned : null;
    }

    private UserSnapshot requireEligibleVerifiedUserAndVerifyPassword(UUID userId, String rawPassword) {
        UserSnapshot snapshot = transactionTemplate.execute(tx -> {
            UserEntity u = userRepository.findById(userId)
                    .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized",
                            "Unauthorized", "Authentication is required.", "UNAUTHORIZED"));
            if (u.getAccountStatus() != AccountStatus.ACTIVE
                    || u.getApprovalStatus() != ApprovalStatus.APPROVED
                    || !u.isEmailVerified()) {
                throw new ApiException(HttpStatus.FORBIDDEN, "mfa-not-eligible",
                        "Account Not Eligible",
                        "Only verified, approved, active accounts can manage two-factor authentication.",
                        "MFA_NOT_ELIGIBLE");
            }
            return new UserSnapshot(u.getEmail(), u.getPasswordHash());
        });
        // Argon2id verification outside DB transaction.
        if (snapshot == null || rawPassword == null
                || !passwordHasher.matches(rawPassword, new EncodedPassword(snapshot.passwordHash()))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid-password",
                    "Authentication Failed", "Current password is incorrect.", "INVALID_CREDENTIALS");
        }
        return snapshot;
    }

    private void revokeOtherSessions(UUID userId, String email, String currentSessionId) {
        Timestamp ts = Timestamp.from(nowMicros());
        if (currentSessionId == null || currentSessionId.isBlank()) {
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?), revocation_reason = 'MFA_SECURITY_CHANGE'
                    WHERE user_id = ? AND revoked_at IS NULL
                    """, ts, userId);
            jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", email);
        } else {
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?), revocation_reason = 'MFA_SECURITY_CHANGE'
                    WHERE user_id = ? AND revoked_at IS NULL AND spring_session_id <> ?
                    """, ts, userId, currentSessionId);
            jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ? AND SESSION_ID <> ?",
                    email, currentSessionId);
        }
    }

    private void insertAudit(UUID userId, String eventType, String detailCode, Instant now) {
        jdbcTemplate.update("""
                INSERT INTO mfa_audit_events (event_id, user_id, event_type, detail_code, occurred_at)
                VALUES (?, ?, ?, ?, ?)
                """, UUID.randomUUID(), userId, eventType, detailCode, Timestamp.from(now));
        if (securityEventService != null) {
            switch (eventType) {
                case "MFA_ENABLED" -> securityEventService.recordSafely("MFA_ENABLED", "INFO", "ACCOUNT", userId,
                        null, null, null, "Two-factor authentication enabled.", null,
                        true, "Two-factor authentication enabled", "Your account is now protected with TOTP 2FA.",
                        "/settings/security", false, false, null, null);
                case "MFA_DISABLED" -> securityEventService.recordSafely("MFA_DISABLED", "MEDIUM", "ACCOUNT", userId,
                        null, null, null, "Two-factor authentication disabled.", null,
                        true, "Two-factor authentication disabled", "TOTP 2FA was turned off on your account.",
                        "/settings/security", false, false, null, null);
                case "RECOVERY_CODES_REGENERATED" -> securityEventService.recordSafely("RECOVERY_CODES_REGENERATED", "INFO", "ACCOUNT", userId,
                        null, null, null, "MFA recovery codes regenerated.", null,
                        true, "Recovery codes regenerated", "New recovery codes were generated; previous codes are invalid.",
                        "/settings/security", false, false, null, null);
                case "MFA_CHALLENGE_FAILED" -> securityEventService.evaluateFailedMfaThreshold(userId, null);
                default -> {}
            }
        }
    }

    private void dispatchNotice(String email, String summary, String detail, Instant now) {
        try {
            mailExecutor.execute(() -> {
                try {
                    notificationSender.sendMfaEventNotification(email, summary, detail, now);
                } catch (RuntimeException ex) {
                    log.warn("MFA security notification failed (reason={}).", ex.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException ex) {
            log.warn("MFA notification executor saturated.");
        }
    }

    private void ensureAvailable() {
        if (!isMfaAvailable()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "mfa-unavailable",
                    "Two-Factor Unavailable",
                    "Two-factor authentication is not available in this environment.",
                    "MFA_UNAVAILABLE");
        }
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException invalidOtp() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-otp",
                "Invalid Verification Code", "The 6-digit authenticator code is invalid or already used.",
                "INVALID_OTP");
    }

    private static ApiException invalidRecoveryCode() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-recovery-code",
                "Invalid Recovery Code", "The recovery code is invalid or has already been used.",
                "INVALID_RECOVERY_CODE");
    }

    private static ApiException invalidChallenge() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid-mfa-challenge",
                "Challenge Expired or Invalid", "Your sign-in verification challenge expired. Please sign in again.",
                "INVALID_MFA_CHALLENGE");
    }

    private static Executor createDefaultMailExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "obstrix-mfa-mail");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private record UserSnapshot(String email, String passwordHash) {
    }

    private record VerificationAttempt(boolean verified, String reason) {
    }
}
