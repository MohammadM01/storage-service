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

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Manages authenticated device session metadata, opaque public session IDs,
 * remote revocation (single, others, everywhere), throttled last-activity updates,
 * login history recording, bounded retention cleanup, and deduplicated security alerts.
 *
 * Keeps Spring Session JDBC ({@code SPRING_SESSION}) as the authoritative HTTP session store.
 * Never exposes or logs raw Spring Session IDs, cookies, tokens, passwords, or OTPs.
 */
@Service
public class UserSessionService {

    static final String PUBLIC_SESSION_ID_ATTR = "objectstorage.session.publicSessionId";
    static final int MAX_HISTORY_PAGE_SIZE = 100;

    private static final Logger log = LoggerFactory.getLogger(UserSessionService.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final MfaService mfaService;
    private final DeviceInfoParser deviceInfoParser;
    private final IpAddressMasker ipAddressMasker;
    private final SessionNotificationSender notificationSender;
    private final RateLimiter rateLimiter;
    private final SessionProperties properties;
    private final Clock clock;
    private final Executor mailExecutor;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    @Autowired
    public UserSessionService(JdbcTemplate jdbcTemplate,
                              TransactionTemplate transactionTemplate,
                              UserRepository userRepository,
                              PasswordHasher passwordHasher,
                              MfaService mfaService,
                              DeviceInfoParser deviceInfoParser,
                              IpAddressMasker ipAddressMasker,
                              SessionNotificationSender notificationSender,
                              RateLimiter rateLimiter,
                              SessionProperties properties,
                              Clock clock) {
        this(jdbcTemplate, transactionTemplate, userRepository, passwordHasher, mfaService,
                deviceInfoParser, ipAddressMasker, notificationSender, rateLimiter, properties,
                clock, createDefaultMailExecutor());
    }

    UserSessionService(JdbcTemplate jdbcTemplate,
                       TransactionTemplate transactionTemplate,
                       UserRepository userRepository,
                       PasswordHasher passwordHasher,
                       MfaService mfaService,
                       DeviceInfoParser deviceInfoParser,
                       IpAddressMasker ipAddressMasker,
                       SessionNotificationSender notificationSender,
                       RateLimiter rateLimiter,
                       SessionProperties properties,
                       Clock clock,
                       Executor mailExecutor) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.passwordHasher = Objects.requireNonNull(passwordHasher);
        this.mfaService = Objects.requireNonNull(mfaService);
        this.deviceInfoParser = Objects.requireNonNull(deviceInfoParser);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.notificationSender = Objects.requireNonNull(notificationSender);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
        this.mailExecutor = Objects.requireNonNull(mailExecutor);
    }

    public enum AuthMethod {
        PASSWORD("Password"),
        MFA_TOTP("Authenticator (TOTP)"),
        MFA_RECOVERY_CODE("Recovery Code");

        private final String displayLabel;

        AuthMethod(String displayLabel) {
            this.displayLabel = displayLabel;
        }

        public String displayLabel() {
            return displayLabel;
        }
    }

    public record SessionItemDto(
            UUID sessionId,
            boolean current,
            String browserName,
            String browserVersion,
            String osName,
            String osVersion,
            String deviceCategory,
            String maskedIp,
            String authMethod,
            Instant loginAt,
            Instant lastActivityAt,
            Instant expiresAt
    ) {
    }

    public record ActiveSessionsDto(int activeCount, List<SessionItemDto> sessions) {
    }

    public record LoginHistoryItemDto(
            UUID eventId,
            String eventType,
            String outcome,
            String authMethod,
            String browserName,
            String osName,
            String deviceCategory,
            String maskedIp,
            String failureCode,
            Instant occurredAt
    ) {
    }

    public record LoginHistoryPageDto(
            List<LoginHistoryItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record BulkRevokeResultDto(int revokedCount, boolean currentSessionRevoked) {
    }

    public record CleanupSummary(int deletedUserSessions, int deletedLoginHistory) {
    }

    public record SessionTouchResult(boolean allowed, String revocationCode) {
        static SessionTouchResult ok() {
            return new SessionTouchResult(true, null);
        }

        static SessionTouchResult revoked() {
            return new SessionTouchResult(false, "SESSION_REVOKED");
        }
    }

    /**
     * Registers a newly authenticated session AFTER session ID rotation (and after MFA completion
     * when MFA is enabled). Incomplete MFA challenges must NEVER call this method.
     */
    public UUID registerAuthenticatedSession(UUID userId,
                                             String email,
                                             String springSessionId,
                                             AuthMethod authMethod,
                                             Instant expiresAt,
                                             String rawUserAgent,
                                             String maskedIp) {
        Objects.requireNonNull(userId);
        Objects.requireNonNull(springSessionId);
        Objects.requireNonNull(authMethod);
        Objects.requireNonNull(expiresAt);

        DeviceInfoParser.DeviceInfo device = deviceInfoParser.parse(rawUserAgent);
        String safeIp = maskedIp != null && !maskedIp.isBlank() ? maskedIp : "unknown";
        UUID publicSessionId = UUID.randomUUID();
        Instant now = nowMicros();
        Instant safeExpiry = expiresAt.truncatedTo(ChronoUnit.MICROS);
        if (!safeExpiry.isAfter(now)) {
            safeExpiry = now.plus(Duration.ofSeconds(1));
        }

        String loginEventType = switch (authMethod) {
            case PASSWORD -> "LOGIN_SUCCEEDED";
            case MFA_TOTP -> "MFA_LOGIN_SUCCEEDED";
            case MFA_RECOVERY_CODE -> "RECOVERY_CODE_LOGIN_SUCCEEDED";
        };

        Timestamp ts = Timestamp.from(now);
        Timestamp expTs = Timestamp.from(safeExpiry);
        transactionTemplate.executeWithoutResult(tx -> {
            // Upsert-safe replacement if a session ID somehow collided (should never happen after rotation).
            jdbcTemplate.update("""
                    INSERT INTO user_sessions (
                        public_session_id, user_id, spring_session_id, auth_method,
                        browser_name, browser_version, os_name, os_version, device_category,
                        masked_ip, user_agent_summary, created_at, last_activity_at, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (spring_session_id) DO UPDATE SET
                        public_session_id = EXCLUDED.public_session_id,
                        user_id = EXCLUDED.user_id,
                        auth_method = EXCLUDED.auth_method,
                        browser_name = EXCLUDED.browser_name,
                        browser_version = EXCLUDED.browser_version,
                        os_name = EXCLUDED.os_name,
                        os_version = EXCLUDED.os_version,
                        device_category = EXCLUDED.device_category,
                        masked_ip = EXCLUDED.masked_ip,
                        user_agent_summary = EXCLUDED.user_agent_summary,
                        created_at = EXCLUDED.created_at,
                        last_activity_at = EXCLUDED.last_activity_at,
                        expires_at = EXCLUDED.expires_at,
                        revoked_at = NULL,
                        revocation_reason = NULL
                    """,
                    publicSessionId, userId, springSessionId, authMethod.name(),
                    device.browserName(), device.browserVersion(), device.osName(), device.osVersion(),
                    device.deviceCategory(), safeIp, device.userAgentSummary(), ts, ts, expTs);

            insertHistoryEvent(userId, publicSessionId, loginEventType, "SUCCESS",
                    authMethod.name(), device, safeIp, null, now);
        });

        maybeSendNewSignInAlert(userId, email, device, authMethod, safeIp, now);
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    loginEventType, "INFO", "ACCOUNT", userId, device.displayLabel(), safeIp, null,
                    "New sign-in via " + authMethod.displayLabel() + " from " + device.displayLabel() + ".",
                    null, true, "New sign-in to your account",
                    device.displayLabel() + " (" + safeIp + ") signed in via " + authMethod.displayLabel() + ".",
                    "/settings/security", false, false, null, null);
        }
        return publicSessionId;
    }

    /**
     * Records a failed login attempt for an existing account without revealing whether unknown
     * emails exist and without storing passwords or tokens.
     */
    public void recordFailedLogin(String normalizedEmail,
                                  String rawUserAgent,
                                  String maskedIp,
                                  String failureCode) {
        if (normalizedEmail == null || normalizedEmail.isBlank()) {
            return;
        }
        try {
            userRepository.findByEmail(normalizedEmail).ifPresent(user -> {
                DeviceInfoParser.DeviceInfo device = deviceInfoParser.parse(rawUserAgent);
                insertHistoryEvent(user.getUserId(), null, "LOGIN_FAILED", "FAILURE",
                        null, device, maskedIp != null ? maskedIp : "unknown",
                        sanitizeCode(failureCode), nowMicros());
                if (securityEventService != null) {
                    securityEventService.evaluateFailedLoginThreshold(user.getUserId(), maskedIp, null);
                }
            });
        } catch (RuntimeException ex) {
            log.debug("Failed to record LOGIN_FAILED event (reason={}).", ex.getClass().getSimpleName());
        }
    }

    public void recordFailedLoginForUser(UUID userId,
                                         String rawUserAgent,
                                         String maskedIp,
                                         String failureCode) {
        if (userId == null) {
            return;
        }
        try {
            DeviceInfoParser.DeviceInfo device = deviceInfoParser.parse(rawUserAgent);
            insertHistoryEvent(userId, null, "LOGIN_FAILED", "FAILURE",
                    null, device, maskedIp != null ? maskedIp : "unknown",
                    sanitizeCode(failureCode), nowMicros());
        } catch (RuntimeException ex) {
            log.debug("Failed to record MFA failure history event (reason={}).", ex.getClass().getSimpleName());
        }
    }

    public record SessionValidationSnapshot(
            boolean allowed,
            String revocationCode,
            SessionUserState userState,
            RegisteredUser userSummary
    ) {
        static SessionValidationSnapshot revoked(String code) {
            return new SessionValidationSnapshot(false, code, null, null);
        }
    }

    /**
     * Single-round-trip combined validation of {@code user_sessions} revocation/expiry
     * AND live {@code users} status/role/email-verification state, eliminating redundant
     * sequential DB round trips on high-RTT cloud links while staying strictly real-time.
     */
    public SessionValidationSnapshot validateAndTouchWithUserState(UUID userId,
                                                                   UUID publicSessionId,
                                                                   String springSessionId) {
        Instant now = nowMicros();
        record CombinedRow(
                UUID userId,
                String email,
                AccountStatus accountStatus,
                ApprovalStatus approvalStatus,
                UserRole role,
                boolean emailVerified,
                Instant emailVerifiedAt,
                Instant createdAt,
                UUID publicSessionId,
                Instant revokedAt,
                Instant expiresAt,
                Instant lastActivityAt
        ) {}

        List<CombinedRow> rows = publicSessionId != null
                ? jdbcTemplate.query("""
                        SELECT u.user_id, u.email, u.account_status, u.approval_status, u.role,
                               u.email_verified, u.email_verified_at, u.created_at,
                               s.public_session_id, s.revoked_at, s.expires_at, s.last_activity_at
                        FROM users u
                        LEFT JOIN user_sessions s
                          ON s.public_session_id = ? AND s.user_id = u.user_id
                        WHERE u.user_id = ?
                        """,
                        (rs, i) -> new CombinedRow(
                                rs.getObject("user_id", UUID.class),
                                rs.getString("email"),
                                AccountStatus.valueOf(rs.getString("account_status")),
                                ApprovalStatus.valueOf(rs.getString("approval_status")),
                                UserRole.valueOf(rs.getString("role")),
                                rs.getBoolean("email_verified"),
                                rs.getTimestamp("email_verified_at") != null ? rs.getTimestamp("email_verified_at").toInstant() : null,
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getObject("public_session_id", UUID.class),
                                rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
                                rs.getTimestamp("expires_at") != null ? rs.getTimestamp("expires_at").toInstant() : null,
                                rs.getTimestamp("last_activity_at") != null ? rs.getTimestamp("last_activity_at").toInstant() : null),
                        publicSessionId, userId)
                : jdbcTemplate.query("""
                        SELECT u.user_id, u.email, u.account_status, u.approval_status, u.role,
                               u.email_verified, u.email_verified_at, u.created_at,
                               s.public_session_id, s.revoked_at, s.expires_at, s.last_activity_at
                        FROM users u
                        LEFT JOIN user_sessions s
                          ON s.spring_session_id = ? AND s.user_id = u.user_id
                        WHERE u.user_id = ?
                        """,
                        (rs, i) -> new CombinedRow(
                                rs.getObject("user_id", UUID.class),
                                rs.getString("email"),
                                AccountStatus.valueOf(rs.getString("account_status")),
                                ApprovalStatus.valueOf(rs.getString("approval_status")),
                                UserRole.valueOf(rs.getString("role")),
                                rs.getBoolean("email_verified"),
                                rs.getTimestamp("email_verified_at") != null ? rs.getTimestamp("email_verified_at").toInstant() : null,
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getObject("public_session_id", UUID.class),
                                rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
                                rs.getTimestamp("expires_at") != null ? rs.getTimestamp("expires_at").toInstant() : null,
                                rs.getTimestamp("last_activity_at") != null ? rs.getTimestamp("last_activity_at").toInstant() : null),
                        springSessionId, userId);

        if (rows.isEmpty()) {
            return new SessionValidationSnapshot(true, null, null, null);
        }
        CombinedRow row = rows.get(0);
        if (row.publicSessionId() == null) {
            if (publicSessionId != null) {
                return SessionValidationSnapshot.revoked("SESSION_REVOKED");
            }
        } else {
            if (row.revokedAt() != null || row.expiresAt() == null || !row.expiresAt().isAfter(now)) {
                return SessionValidationSnapshot.revoked("SESSION_REVOKED");
            }
            int throttleSecs = properties.getActivityUpdateIntervalSeconds();
            if (throttleSecs == 0 || !row.lastActivityAt().plusSeconds(throttleSecs).isAfter(now)) {
                Timestamp ts = Timestamp.from(now);
                Timestamp cutoff = Timestamp.from(now.minusSeconds(throttleSecs));
                jdbcTemplate.update("""
                        UPDATE user_sessions
                        SET last_activity_at = GREATEST(created_at, ?)
                        WHERE public_session_id = ?
                          AND revoked_at IS NULL
                          AND (? = 0 OR last_activity_at <= ?)
                        """, ts, row.publicSessionId(), throttleSecs, cutoff);
            }
        }

        SessionUserState state = new SessionUserState(
                row.accountStatus(), row.approvalStatus(), row.role(), row.emailVerified());
        RegisteredUser summary = new RegisteredUser(
                row.userId(), row.email(), row.accountStatus().name(), row.approvalStatus().name(),
                row.role().name(), row.emailVerified(), row.emailVerifiedAt(), row.createdAt());
        return new SessionValidationSnapshot(true, null, state, summary);
    }

    /**
     * Enforces non-revocation on every authenticated request (blocking in-flight resurrection)
     * and throttles {@code last_activity_at} writes to avoid per-request DB write amplification.
     */
    public SessionTouchResult validateAndTouch(UUID userId,
                                               UUID publicSessionId,
                                               String springSessionId) {
        Instant now = nowMicros();
        List<SessionStateRow> rows = publicSessionId != null
                ? jdbcTemplate.query("""
                        SELECT public_session_id, user_id, revoked_at, expires_at, last_activity_at
                        FROM user_sessions
                        WHERE public_session_id = ?
                        """,
                        (rs, i) -> new SessionStateRow(
                                rs.getObject("public_session_id", UUID.class),
                                rs.getObject("user_id", UUID.class),
                                rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
                                rs.getTimestamp("expires_at").toInstant(),
                                rs.getTimestamp("last_activity_at").toInstant()),
                        publicSessionId)
                : jdbcTemplate.query("""
                        SELECT public_session_id, user_id, revoked_at, expires_at, last_activity_at
                        FROM user_sessions
                        WHERE spring_session_id = ?
                        """,
                        (rs, i) -> new SessionStateRow(
                                rs.getObject("public_session_id", UUID.class),
                                rs.getObject("user_id", UUID.class),
                                rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
                                rs.getTimestamp("expires_at").toInstant(),
                                rs.getTimestamp("last_activity_at").toInstant()),
                        springSessionId);

        if (rows.isEmpty()) {
            // If session explicitly carried a tracked publicSessionId whose record disappeared, fail closed.
            if (publicSessionId != null) {
                return SessionTouchResult.revoked();
            }
            return SessionTouchResult.ok();
        }

        SessionStateRow row = rows.get(0);
        if (!userId.equals(row.userId()) || row.revokedAt() != null || !row.expiresAt().isAfter(now)) {
            return SessionTouchResult.revoked();
        }

        int throttleSecs = properties.getActivityUpdateIntervalSeconds();
        if (throttleSecs == 0 || !row.lastActivityAt().plusSeconds(throttleSecs).isAfter(now)) {
            Timestamp ts = Timestamp.from(now);
            Timestamp cutoff = Timestamp.from(now.minusSeconds(throttleSecs));
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET last_activity_at = GREATEST(created_at, ?)
                    WHERE public_session_id = ?
                      AND revoked_at IS NULL
                      AND (? = 0 OR last_activity_at <= ?)
                    """, ts, row.publicSessionId(), throttleSecs, cutoff);
        }
        return SessionTouchResult.ok();
    }

    public void recordLogout(UUID userId, String springSessionId, String rawUserAgent, String maskedIp) {
        if (userId == null || springSessionId == null || springSessionId.isBlank()) {
            return;
        }
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        transactionTemplate.executeWithoutResult(tx -> {
            List<UUID> revokedIds = jdbcTemplate.query("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = 'USER_LOGOUT'
                    WHERE user_id = ?
                      AND spring_session_id = ?
                      AND revoked_at IS NULL
                    RETURNING public_session_id
                    """,
                    (rs, i) -> rs.getObject(1, UUID.class),
                    ts, userId, springSessionId);
            UUID publicId = revokedIds.isEmpty() ? null : revokedIds.get(0);
            DeviceInfoParser.DeviceInfo device = deviceInfoParser.parse(rawUserAgent);
            insertHistoryEvent(userId, publicId, "LOGOUT", "INFO", null, device,
                    maskedIp != null ? maskedIp : "unknown", null, now);
        });
    }

    public void recordSessionExpired(UUID userId, UUID publicSessionId, String springSessionId,
                                     String rawUserAgent, String maskedIp) {
        if (userId == null) {
            return;
        }
        try {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            if (publicSessionId != null) {
                jdbcTemplate.update("""
                        UPDATE user_sessions
                        SET revoked_at = COALESCE(revoked_at, GREATEST(created_at, ?)),
                            revocation_reason = COALESCE(revocation_reason, 'EXPIRED')
                        WHERE public_session_id = ? AND user_id = ?
                        """, ts, publicSessionId, userId);
            } else if (springSessionId != null) {
                jdbcTemplate.update("""
                        UPDATE user_sessions
                        SET revoked_at = COALESCE(revoked_at, GREATEST(created_at, ?)),
                            revocation_reason = COALESCE(revocation_reason, 'EXPIRED')
                        WHERE spring_session_id = ? AND user_id = ?
                        """, ts, springSessionId, userId);
            }
            DeviceInfoParser.DeviceInfo device = deviceInfoParser.parse(rawUserAgent);
            insertHistoryEvent(userId, publicSessionId, "SESSION_EXPIRED", "INFO", null,
                    device, maskedIp != null ? maskedIp : "unknown", null, now);
        } catch (RuntimeException ex) {
            log.debug("Failed to record SESSION_EXPIRED event (reason={}).", ex.getClass().getSimpleName());
        }
    }

    /**
     * Lists caller's active, non-expired, non-revoked sessions joined against authoritative
     * {@code SPRING_SESSION} rows. Never exposes raw Spring Session IDs.
     */
    @Transactional(readOnly = true)
    public ActiveSessionsDto listActiveSessions(UUID userId, String currentSpringSessionId) {
        Instant now = nowMicros();
        long nowMillis = now.toEpochMilli();
        List<SessionItemDto> items = jdbcTemplate.query("""
                SELECT
                    us.public_session_id,
                    us.spring_session_id,
                    us.browser_name,
                    us.browser_version,
                    us.os_name,
                    us.os_version,
                    us.device_category,
                    us.masked_ip,
                    us.auth_method,
                    us.created_at,
                    us.last_activity_at,
                    us.expires_at
                FROM user_sessions us
                INNER JOIN SPRING_SESSION ss ON ss.SESSION_ID = us.spring_session_id
                WHERE us.user_id = ?
                  AND us.revoked_at IS NULL
                  AND us.expires_at > ?
                  AND ss.EXPIRY_TIME > ?
                ORDER BY (us.spring_session_id = ?) DESC, us.last_activity_at DESC, us.created_at DESC
                """,
                (rs, i) -> {
                    String sid = rs.getString("spring_session_id");
                    boolean isCurrent = currentSpringSessionId != null && currentSpringSessionId.equals(sid);
                    return new SessionItemDto(
                            rs.getObject("public_session_id", UUID.class),
                            isCurrent,
                            rs.getString("browser_name"),
                            rs.getString("browser_version"),
                            rs.getString("os_name"),
                            rs.getString("os_version"),
                            rs.getString("device_category"),
                            rs.getString("masked_ip"),
                            rs.getString("auth_method"),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("last_activity_at").toInstant(),
                            rs.getTimestamp("expires_at").toInstant());
                },
                userId, Timestamp.from(now), nowMillis, currentSpringSessionId != null ? currentSpringSessionId : "");
        return new ActiveSessionsDto(items.size(), items);
    }

    @Transactional(readOnly = true)
    public LoginHistoryPageDto listLoginHistory(UUID userId, int page, int size) {
        if (page < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter",
                    "Page number must be at least 1.", "INVALID_PARAMETER");
        }
        if (size < 1 || size > MAX_HISTORY_PAGE_SIZE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter",
                    "Page size must be between 1 and " + MAX_HISTORY_PAGE_SIZE + ".", "INVALID_PARAMETER");
        }

        long total = Objects.requireNonNullElse(
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM login_history_events WHERE user_id = ?",
                        Long.class, userId),
                0L);
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new LoginHistoryPageDto(List.of(), page, size, total, totalPages);
        }

        List<LoginHistoryItemDto> items = jdbcTemplate.query("""
                SELECT event_id, event_type, outcome, auth_method,
                       browser_name, os_name, device_category, masked_ip,
                       failure_code, occurred_at
                FROM login_history_events
                WHERE user_id = ?
                ORDER BY occurred_at DESC, event_id DESC
                LIMIT ? OFFSET ?
                """,
                (rs, i) -> new LoginHistoryItemDto(
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("outcome"),
                        rs.getString("auth_method"),
                        rs.getString("browser_name"),
                        rs.getString("os_name"),
                        rs.getString("device_category"),
                        rs.getString("masked_ip"),
                        rs.getString("failure_code"),
                        rs.getTimestamp("occurred_at").toInstant()),
                userId, size, offset);
        return new LoginHistoryPageDto(items, page, size, total, totalPages);
    }

    /**
     * Revokes one specific owned session. Returns 404 for unknown OR foreign session IDs (anti-IDOR).
     * Returns 409 when targeting the caller's own current session (use normal logout instead).
     * Repeated revocations of an already-revoked owned session succeed idempotently.
     */
    @Transactional
    public void revokeSessionByPublicId(UUID userId,
                                        UUID publicSessionId,
                                        String currentSpringSessionId,
                                        String rawUserAgent,
                                        String maskedIp) {
        List<SessionLookup> rows = jdbcTemplate.query("""
                SELECT spring_session_id, revoked_at, browser_name, os_name, device_category
                FROM user_sessions
                WHERE public_session_id = ? AND user_id = ?
                FOR UPDATE
                """,
                (rs, i) -> new SessionLookup(
                        rs.getString("spring_session_id"),
                        rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
                        rs.getString("browser_name"),
                        rs.getString("os_name"),
                        rs.getString("device_category")),
                publicSessionId, userId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "session-not-found", "Session Not Found",
                    "The requested session was not found.", "SESSION_NOT_FOUND");
        }
        SessionLookup target = rows.get(0);
        if (currentSpringSessionId != null && currentSpringSessionId.equals(target.springSessionId())) {
            throw new ApiException(HttpStatus.CONFLICT, "use-normal-logout", "Use Sign Out",
                    "To end your current device session, use the standard Sign out button.", "USE_NORMAL_LOGOUT");
        }
        if (target.revokedAt() != null) {
            // Idempotent: ensure backing SPRING_SESSION row is absent and return cleanly.
            jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", target.springSessionId());
            return;
        }

        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        jdbcTemplate.update("""
                UPDATE user_sessions
                SET revoked_at = GREATEST(created_at, ?),
                    revocation_reason = 'REMOTE_REVOCATION'
                WHERE public_session_id = ? AND user_id = ? AND revoked_at IS NULL
                """, ts, publicSessionId, userId);
        jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", target.springSessionId());

        DeviceInfoParser.DeviceInfo device = new DeviceInfoParser.DeviceInfo(
                target.browserName(), "", target.osName(), "", target.deviceCategory(), "");
        insertHistoryEvent(userId, publicSessionId, "SESSION_REVOKED", "INFO", null,
                device, maskedIp != null ? maskedIp : "unknown", null, now);
    }

    /**
     * Bulk revocation of all OTHER active sessions (preserving current session).
     * Requires fresh password + second factor (TOTP or recovery code) when MFA is enabled.
     */
    public BulkRevokeResultDto revokeOtherSessionsWithReauth(UUID userId,
                                                             String currentSpringSessionId,
                                                             String rawPassword,
                                                             String otpCode,
                                                             String recoveryCode,
                                                             String rawUserAgent,
                                                             String maskedIp) {
        UserSnapshot user = verifyFreshAuthentication(userId, rawPassword, otpCode, recoveryCode);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        DeviceInfoParser.DeviceInfo actorDevice = deviceInfoParser.parse(rawUserAgent);

        int revoked = Objects.requireNonNullElse(transactionTemplate.execute(tx -> {
            List<String> targetIds = jdbcTemplate.query("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = 'REVOKE_OTHERS'
                    WHERE user_id = ?
                      AND revoked_at IS NULL
                      AND (? = '' OR spring_session_id <> ?)
                    RETURNING spring_session_id
                    """,
                    (rs, i) -> rs.getString(1),
                    ts, userId,
                    currentSpringSessionId != null ? currentSpringSessionId : "",
                    currentSpringSessionId != null ? currentSpringSessionId : "");

            int springDeleted;
            if (currentSpringSessionId == null || currentSpringSessionId.isBlank()) {
                springDeleted = jdbcTemplate.update(
                        "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", user.email());
            } else {
                springDeleted = jdbcTemplate.update(
                        "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ? AND SESSION_ID <> ?",
                        user.email(), currentSpringSessionId);
            }
            int count = Math.max(targetIds.size(), springDeleted);
            insertHistoryEvent(userId, null, "OTHER_SESSIONS_REVOKED", "INFO", null,
                    actorDevice, maskedIp != null ? maskedIp : "unknown", null, now);
            return count;
        }), 0);

        sendBulkRevocationNotice(user.email(), "Signed out of all other devices", revoked, maskedIp, now);
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "BULK_SESSION_REVOCATION", "MEDIUM", "ACCOUNT", userId, actorDevice.displayLabel(), maskedIp, null,
                    "Signed out " + revoked + " other device session(s).", null,
                    true, "Signed out all other devices",
                    revoked + " other active session(s) were signed out from " + actorDevice.displayLabel() + ".",
                    "/settings/security", false, false, null, null);
        }
        return new BulkRevokeResultDto(revoked, false);
    }

    /**
     * Bulk revocation of ALL sessions everywhere INCLUDING the caller's current session.
     * Requires fresh password + second factor (TOTP or recovery code) when MFA is enabled.
     */
    public BulkRevokeResultDto revokeAllSessionsWithReauth(UUID userId,
                                                           String rawPassword,
                                                           String otpCode,
                                                           String recoveryCode,
                                                           String rawUserAgent,
                                                           String maskedIp) {
        UserSnapshot user = verifyFreshAuthentication(userId, rawPassword, otpCode, recoveryCode);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        DeviceInfoParser.DeviceInfo actorDevice = deviceInfoParser.parse(rawUserAgent);

        int revoked = Objects.requireNonNullElse(transactionTemplate.execute(tx -> {
            int metaCount = jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = 'REVOKE_EVERYWHERE'
                    WHERE user_id = ? AND revoked_at IS NULL
                    """, ts, userId);
            int springDeleted = jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", user.email());
            jdbcTemplate.update("""
                    UPDATE mfa_challenges
                    SET invalidated_at = GREATEST(created_at, ?)
                    WHERE user_id = ? AND consumed_at IS NULL AND invalidated_at IS NULL
                    """, ts, userId);
            int count = Math.max(metaCount, springDeleted);
            insertHistoryEvent(userId, null, "ALL_SESSIONS_REVOKED", "INFO", null,
                    actorDevice, maskedIp != null ? maskedIp : "unknown", null, now);
            return count;
        }), 0);

        sendBulkRevocationNotice(user.email(), "Signed out of all devices everywhere", revoked, maskedIp, now);
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "BULK_SESSION_REVOCATION", "HIGH", "ACCOUNT", userId, actorDevice.displayLabel(), maskedIp, null,
                    "Signed out all devices everywhere (" + revoked + " session(s)).", null,
                    true, "Signed out everywhere",
                    "All active device sessions (" + revoked + ") were signed out.",
                    "/settings/security", false, false, null, null);
        }
        return new BulkRevokeResultDto(revoked, true);
    }

    /**
     * Called inside existing {@code PasswordResetService}, {@code AdminUserManagementService},
     * and {@code MfaService} transactions so metadata stays consistent with {@code SPRING_SESSION}.
     */
    public void markSessionsRevokedForUser(UUID userId, String reason, String excludeSpringSessionId) {
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        if (excludeSpringSessionId == null || excludeSpringSessionId.isBlank()) {
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = ?
                    WHERE user_id = ? AND revoked_at IS NULL
                    """, ts, reason, userId);
        } else {
            jdbcTemplate.update("""
                    UPDATE user_sessions
                    SET revoked_at = GREATEST(created_at, ?),
                        revocation_reason = ?
                    WHERE user_id = ?
                      AND revoked_at IS NULL
                      AND spring_session_id <> ?
                    """, ts, reason, userId, excludeSpringSessionId);
        }
        if ("PASSWORD_RESET".equals(reason)) {
            DeviceInfoParser.DeviceInfo sys = new DeviceInfoParser.DeviceInfo("System", "", "System", "", "UNKNOWN", "");
            insertHistoryEvent(userId, null, "PASSWORD_RESET_INVALIDATION", "INFO", null, sys, "system", null, now);
        }
    }

    @Scheduled(fixedDelayString = "${app.sessions.cleanup-interval-ms:900000}", initialDelay = 150_000)
    public void scheduledCleanupExpiredSessionMetadata() {
        CleanupSummary summary = cleanupExpiredRecordsBatch();
        if (summary.deletedUserSessions() > 0 || summary.deletedLoginHistory() > 0) {
            log.info("Cleaned up {} expired/revoked user session(s) and {} aged login history event(s).",
                    summary.deletedUserSessions(), summary.deletedLoginHistory());
        }
    }

    @Transactional
    public CleanupSummary cleanupExpiredRecordsBatch() {
        Instant now = nowMicros();
        int batch = properties.getCleanupBatchSize();
        Timestamp sessionCutoff = Timestamp.from(now.minus(Duration.ofDays(properties.getRevokedSessionRetentionDays())));
        Timestamp historyCutoff = Timestamp.from(now.minus(Duration.ofDays(properties.getLoginHistoryRetentionDays())));

        int deletedSessions = jdbcTemplate.update("""
                DELETE FROM user_sessions
                WHERE public_session_id IN (
                    SELECT public_session_id
                    FROM user_sessions
                    WHERE (revoked_at IS NOT NULL AND revoked_at < ?)
                       OR (expires_at < ?)
                    ORDER BY COALESCE(revoked_at, expires_at) ASC
                    LIMIT ?
                )
                """, sessionCutoff, sessionCutoff, batch);

        int deletedHistory = jdbcTemplate.update("""
                DELETE FROM login_history_events
                WHERE event_id IN (
                    SELECT event_id
                    FROM login_history_events
                    WHERE occurred_at < ?
                    ORDER BY occurred_at ASC
                    LIMIT ?
                )
                """, historyCutoff, batch);

        return new CleanupSummary(deletedSessions, deletedHistory);
    }

    private UserSnapshot verifyFreshAuthentication(UUID userId,
                                                   String rawPassword,
                                                   String otpCode,
                                                   String recoveryCode) {
        UserSnapshot snapshot = transactionTemplate.execute(tx -> {
            UserEntity user = userRepository.findById(userId)
                    .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized",
                            "Unauthorized", "Authentication is required.", "UNAUTHORIZED"));
            if (user.getAccountStatus() != AccountStatus.ACTIVE
                    || user.getApprovalStatus() == ApprovalStatus.SUSPENDED
                    || user.getApprovalStatus() == ApprovalStatus.REJECTED) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "Unauthorized", "Your account is not active.", "UNAUTHORIZED");
            }
            return new UserSnapshot(user.getEmail(), user.getPasswordHash());
        });

        // Argon2id verification strictly outside DB transaction.
        if (snapshot == null || rawPassword == null || rawPassword.isBlank()
                || !passwordHasher.matches(rawPassword, new EncodedPassword(snapshot.passwordHash()))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid-password",
                    "Authentication Failed", "Current password is incorrect.", "INVALID_CREDENTIALS");
        }

        if (mfaService.isMfaEnabled(userId)) {
            mfaService.verifySecondFactorForSensitiveAction(userId, otpCode, recoveryCode);
        }
        return snapshot;
    }

    private void maybeSendNewSignInAlert(UUID userId,
                                         String email,
                                         DeviceInfoParser.DeviceInfo device,
                                         AuthMethod authMethod,
                                         String maskedIp,
                                         Instant now) {
        if (!properties.isNotificationsEnabled()) {
            return;
        }
        // Deduplicate per (user, browser, os, maskedIp) window AND cap hourly alerts per account.
        String dedupKey = "signin:notice:" + userId + ":" + device.browserName()
                + ":" + device.osName() + ":" + maskedIp;
        RateLimiter.RateLimitDecision dedup = rateLimiter.tryConsume(
                dedupKey, 1, Duration.ofMinutes(properties.getSigninNoticeDedupMinutes()));
        if (!dedup.allowed()) {
            return;
        }
        RateLimiter.RateLimitDecision hourly = rateLimiter.tryConsume(
                "signin:notice:hour:" + userId, properties.getSigninNoticeMaxPerHour(), Duration.ofHours(1));
        if (!hourly.allowed()) {
            return;
        }
        String label = device.displayLabel();
        dispatchAsync(() -> notificationSender.sendNewSignInAlert(
                email, label, authMethod.displayLabel(), maskedIp, now));
    }

    private void sendBulkRevocationNotice(String email,
                                          String summary,
                                          int count,
                                          String maskedIp,
                                          Instant now) {
        if (!properties.isNotificationsEnabled()) {
            return;
        }
        String safeIp = maskedIp != null && !maskedIp.isBlank() ? maskedIp : "unknown";
        dispatchAsync(() -> notificationSender.sendBulkRevocationAlert(email, summary, count, safeIp, now));
    }

    private void dispatchAsync(Runnable task) {
        try {
            mailExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    log.warn("Session security notification failed (reason={}).", ex.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException ex) {
            log.warn("Session notification executor saturated.");
        }
    }

    private void insertHistoryEvent(UUID userId,
                                    UUID publicSessionId,
                                    String eventType,
                                    String outcome,
                                    String authMethod,
                                    DeviceInfoParser.DeviceInfo device,
                                    String maskedIp,
                                    String failureCode,
                                    Instant occurredAt) {
        jdbcTemplate.update("""
                INSERT INTO login_history_events (
                    event_id, user_id, public_session_id, event_type, outcome,
                    auth_method, browser_name, os_name, device_category,
                    masked_ip, failure_code, occurred_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                userId,
                publicSessionId,
                eventType,
                outcome,
                authMethod,
                device != null ? device.browserName() : "Unknown",
                device != null ? device.osName() : "Unknown",
                device != null ? device.deviceCategory() : "UNKNOWN",
                maskedIp != null && !maskedIp.isBlank() ? maskedIp : "unknown",
                failureCode,
                Timestamp.from(occurredAt));
    }

    private static String sanitizeCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String clean = code.replaceAll("[^A-Za-z0-9_]", "");
        return clean.length() <= 64 ? clean : clean.substring(0, 64);
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Executor createDefaultMailExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "obstrix-session-mail");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private record UserSnapshot(String email, String passwordHash) {
    }

    private record SessionStateRow(UUID publicSessionId, UUID userId, Instant revokedAt,
                                   Instant expiresAt, Instant lastActivityAt) {
    }

    private record SessionLookup(String springSessionId, Instant revokedAt,
                                 String browserName, String osName, String deviceCategory) {
    }
}
