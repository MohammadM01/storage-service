package com.objectstorage.security;

import com.objectstorage.common.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Centralised security event recording, deterministic suspicious-activity detection,
 * owner-scoped user Notification Centre, durable email outbox delivery, admin incident
 * investigation lifecycle, and retention cleanup.
 *
 * Security invariants:
 * - Monitoring failures never grant access and never break authentication workflows.
 * - Uses {@code PROPAGATION_REQUIRES_NEW} so security evidence survives business rollbacks.
 * - Never claims AI detection and never auto-suspends accounts based on heuristics.
 * - Never stores credentials, raw IPs, tokens, session IDs, or sensitive filenames.
 */
@Service
public class SecurityEventService {

    private static final Logger log = LoggerFactory.getLogger(SecurityEventService.class);
    private static final Set<String> VALID_SEVERITIES = Set.of("INFO", "LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> VALID_STATUSES = Set.of("OPEN", "INVESTIGATING", "RESOLVED", "FALSE_POSITIVE");

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTx;
    private final SecurityAlertEmailSender emailSender;
    private final SecurityMonitoringProperties props;
    private final Clock clock;

    public SecurityEventService(JdbcTemplate jdbcTemplate,
                                PlatformTransactionManager txManager,
                                SecurityAlertEmailSender emailSender,
                                SecurityMonitoringProperties props,
                                Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        TransactionTemplate tt = new TransactionTemplate(Objects.requireNonNull(txManager));
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewTx = tt;
        this.emailSender = Objects.requireNonNull(emailSender);
        this.props = Objects.requireNonNull(props);
        this.clock = Objects.requireNonNull(clock);
    }

    public record NotificationItemDto(
            UUID notificationId,
            String eventType,
            String severity,
            String title,
            String message,
            String actionRoute,
            boolean read,
            Instant readAt,
            Instant createdAt
    ) {}

    public record NotificationPageDto(
            List<NotificationItemDto> items,
            long unreadCount,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {}

    public record NotificationPreferencesDto(
            boolean quotaEmailEnabled,
            boolean suspiciousActivityEmailEnabled,
            boolean essentialSecurityAlertsMandatory
    ) {}

    public record SecurityTrendPointDto(String date, long totalEvents, long highOrCritical) {}

    public record AdminSecuritySummaryDto(
            long eventsLast24h,
            long failedLoginsLast24h,
            long failedMfaLast24h,
            long rateLimitViolationsLast24h,
            long malwareDetectionsLast24h,
            long openIncidents,
            long highOrCriticalOpen,
            List<SecurityTrendPointDto> trend7d,
            List<SecurityTrendPointDto> trend30d
    ) {}

    public record SecurityEventAdminItemDto(
            UUID eventId,
            String eventType,
            String severity,
            String category,
            UUID affectedUserId,
            String affectedEmail,
            String deviceSummary,
            String maskedIp,
            String correlationId,
            String description,
            int occurrenceCount,
            String incidentStatus,
            UUID resolvedBy,
            Instant resolvedAt,
            String internalNotes,
            Instant occurredAt,
            Instant lastSeenAt
    ) {}

    public record SecurityEventAdminPageDto(
            List<SecurityEventAdminItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {}

    public record OutboxDeliverySummary(int sent, int retried, int failed) {}
    public record CleanupSummary(int deletedEvents, int deletedNotifications, int deletedOutbox) {}

    /**
     * Records a deduplicated security event, optional user notification, and optional durable email alert.
     * Swallows unexpected errors safely so monitoring never breaks authentication or core storage flows.
     */
    public void recordSafely(String eventType,
                             String severity,
                             String category,
                             UUID affectedUserId,
                             String deviceSummary,
                             String maskedIp,
                             String correlationId,
                             String description,
                             String dedupKey,
                             boolean notifyUser,
                             String notifTitle,
                             String notifMessage,
                             String safeRoute,
                             boolean enqueueEmail,
                             boolean mandatoryEmail,
                             String emailSubject,
                             String emailSummary) {
        try {
            recordInternal(eventType, severity, category, affectedUserId, deviceSummary, maskedIp,
                    correlationId, description, dedupKey, notifyUser, notifTitle, notifMessage,
                    safeRoute, enqueueEmail, mandatoryEmail, emailSubject, emailSummary);
        } catch (RuntimeException ex) {
            log.warn("Security event recording failed safely (type={}, reason={}).",
                    sanitizeToken(eventType, 64), ex.getClass().getSimpleName());
        }
    }

    public UUID recordInternal(String eventType,
                               String severity,
                               String category,
                               UUID affectedUserId,
                               String deviceSummary,
                               String maskedIp,
                               String correlationId,
                               String description,
                               String dedupKey,
                               boolean notifyUser,
                               String notifTitle,
                               String notifMessage,
                               String safeRoute,
                               boolean enqueueEmail,
                               boolean mandatoryEmail,
                               String emailSubject,
                               String emailSummary) {
        String safeType = sanitizeToken(eventType, 64);
        String safeSev = VALID_SEVERITIES.contains(severity) ? severity : "INFO";
        String safeCat = Set.of("CONFIRMED", "SUSPICIOUS", "ACCOUNT", "STORAGE").contains(category) ? category : "ACCOUNT";
        String safeDesc = sanitizeText(description, 500);
        String safeDevice = deviceSummary != null ? sanitizeText(deviceSummary, 128) : null;
        String safeIp = maskedIp != null ? sanitizeText(maskedIp, 64) : null;
        String safeCorr = correlationId != null ? sanitizeText(correlationId, 64) : null;
        String safeDedup = dedupKey != null ? sanitizeText(dedupKey, 128) : null;
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        return requiresNewTx.execute(tx -> {
            UUID candidateId = UUID.randomUUID();
            boolean isNew;
            UUID eventId;
            if (safeDedup != null) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                        INSERT INTO security_events (
                            event_id, event_type, severity, category, affected_user_id,
                            device_summary, masked_ip, correlation_id, description, dedup_key,
                            occurrence_count, incident_status, occurred_at, last_seen_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 'OPEN', ?, ?)
                        ON CONFLICT (dedup_key) WHERE dedup_key IS NOT NULL DO UPDATE SET
                            occurrence_count = security_events.occurrence_count + 1,
                            last_seen_at = GREATEST(security_events.last_seen_at, EXCLUDED.last_seen_at)
                        RETURNING event_id, (occurrence_count = 1) AS inserted
                        """,
                        candidateId, safeType, safeSev, safeCat, affectedUserId,
                        safeDevice, safeIp, safeCorr, safeDesc, safeDedup, ts, ts);
                eventId = (UUID) rows.get(0).get("event_id");
                isNew = Boolean.TRUE.equals(rows.get(0).get("inserted"));
            } else {
                jdbcTemplate.update("""
                        INSERT INTO security_events (
                            event_id, event_type, severity, category, affected_user_id,
                            device_summary, masked_ip, correlation_id, description, dedup_key,
                            occurrence_count, incident_status, occurred_at, last_seen_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 1, 'OPEN', ?, ?)
                        """,
                        candidateId, safeType, safeSev, safeCat, affectedUserId,
                        safeDevice, safeIp, safeCorr, safeDesc, ts, ts);
                eventId = candidateId;
                isNew = true;
            }

            if (isNew && notifyUser && affectedUserId != null) {
                jdbcTemplate.update("""
                        INSERT INTO user_notifications (
                            notification_id, user_id, security_event_id, event_type, severity,
                            title, message, action_route, is_read, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?)
                        """,
                        UUID.randomUUID(), affectedUserId, eventId, safeType, safeSev,
                        sanitizeText(notifTitle, 120),
                        sanitizeText(notifMessage, 400),
                        sanitizeRoute(safeRoute),
                        ts);
            }

            if (isNew && enqueueEmail && affectedUserId != null && shouldEnqueueEmail(affectedUserId, safeCat, mandatoryEmail)) {
                String outboxDedup = safeDedup != null ? "mail:" + safeDedup : "mail:" + eventId;
                jdbcTemplate.update("""
                        INSERT INTO security_email_outbox (
                            outbox_id, user_id, event_type, severity, subject, summary,
                            dedup_key, delivery_state, attempts, max_attempts, next_attempt_at, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, 3, ?, ?)
                        ON CONFLICT (dedup_key) DO NOTHING
                        """,
                        UUID.randomUUID(), affectedUserId, safeType, safeSev,
                        sanitizeText(emailSubject != null ? emailSubject : notifTitle, 160),
                        sanitizeText(emailSummary != null ? emailSummary : notifMessage, 500),
                        sanitizeText(outboxDedup, 128), ts, ts);
            }
            return eventId;
        });
    }

    /**
     * Deterministic detection: repeated failed logins within configured window.
     */
    public void evaluateFailedLoginThreshold(UUID userId, String maskedIp, String correlationId) {
        if (userId == null) return;
        try {
            Instant now = nowMicros();
            Timestamp since = Timestamp.from(now.minus(Duration.ofMinutes(props.getFailedLoginWindowMinutes())));
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM login_history_events
                    WHERE user_id = ? AND event_type = 'LOGIN_FAILED' AND occurred_at >= ?
                    """, Integer.class, userId, since);
            if (count != null && count >= props.getFailedLoginThreshold()) {
                String bucket = hourBucket(now);
                recordSafely("FAILED_LOGIN_THRESHOLD", "MEDIUM", "SUSPICIOUS", userId, null, maskedIp,
                        correlationId,
                        count + " failed sign-in attempts detected in the last " + props.getFailedLoginWindowMinutes() + " minutes.",
                        "failed-login:" + userId + ":" + bucket,
                        true,
                        "Multiple failed sign-in attempts",
                        "We detected repeated failed sign-in attempts on your account. Review recent login activity under Security Settings.",
                        "/settings/security",
                        true, false,
                        "Security Alert: Repeated failed sign-in attempts",
                        "OBSTRIX detected repeated failed sign-in attempts on your account. If this was not you, consider rotating your password and enabling two-factor authentication.");
            }
        } catch (RuntimeException ex) {
            log.debug("Failed login rule evaluation skipped (reason={}).", ex.getClass().getSimpleName());
        }
    }

    /**
     * Deterministic detection: repeated failed MFA verifications within configured window.
     */
    public void evaluateFailedMfaThreshold(UUID userId, String correlationId) {
        if (userId == null) return;
        try {
            Instant now = nowMicros();
            Timestamp since = Timestamp.from(now.minus(Duration.ofMinutes(props.getFailedMfaWindowMinutes())));
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM mfa_audit_events
                    WHERE user_id = ? AND event_type = 'MFA_CHALLENGE_FAILED' AND occurred_at >= ?
                    """, Integer.class, userId, since);
            if (count != null && count >= props.getFailedMfaThreshold()) {
                String bucket = hourBucket(now);
                recordSafely("FAILED_MFA_THRESHOLD", "HIGH", "SUSPICIOUS", userId, null, null,
                        correlationId,
                        count + " failed two-factor verification attempts in the last " + props.getFailedMfaWindowMinutes() + " minutes.",
                        "failed-mfa:" + userId + ":" + bucket,
                        true,
                        "Repeated failed 2FA attempts",
                        "Multiple incorrect two-factor codes were entered for your account. Review active devices and change your password if unexpected.",
                        "/settings/security",
                        true, true,
                        "Security Alert: Repeated failed 2FA attempts",
                        "OBSTRIX detected repeated failed two-factor authentication attempts on your account. This mandatory alert cannot be disabled.");
            }
        } catch (RuntimeException ex) {
            log.debug("Failed MFA rule evaluation skipped (reason={}).", ex.getClass().getSimpleName());
        }
    }

    public void evaluatePasswordResetSpike(UUID userId, String maskedIp, String correlationId) {
        if (userId == null) return;
        try {
            Instant now = nowMicros();
            Timestamp since = Timestamp.from(now.minus(Duration.ofMinutes(props.getPasswordResetWindowMinutes())));
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM password_reset_tokens
                    WHERE user_id = ? AND created_at >= ?
                    """, Integer.class, userId, since);
            if (count != null && count >= props.getPasswordResetSpikeThreshold()) {
                String bucket = hourBucket(now);
                recordSafely("PASSWORD_RESET_SPIKE", "MEDIUM", "SUSPICIOUS", userId, null, maskedIp,
                        correlationId,
                        count + " password reset requests in the last " + props.getPasswordResetWindowMinutes() + " minutes.",
                        "pwd-reset-spike:" + userId + ":" + bucket,
                        true,
                        "Unusual password reset activity",
                        "Multiple password reset requests were submitted for your account recently.",
                        "/settings/security",
                        false, false, null, null);
            }
        } catch (RuntimeException ex) {
            log.debug("Password reset spike evaluation skipped (reason={}).", ex.getClass().getSimpleName());
        }
    }

    /**
     * Counts completed application downloads only (never signed URL issuance).
     */
    public void evaluateDownloadSpike(UUID userId, String correlationId) {
        if (userId == null) return;
        try {
            Instant now = nowMicros();
            Timestamp since = Timestamp.from(now.minus(Duration.ofMinutes(props.getDownloadWindowMinutes())));
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM activity_events
                    WHERE actor_user_id = ? AND event_type = 'DOWNLOAD_COMPLETED' AND occurred_at >= ?
                    """, Integer.class, userId, since);
            if (count != null && count >= props.getDownloadSpikeThreshold()) {
                String bucket = hourBucket(now);
                recordSafely("DOWNLOAD_FREQUENCY_SPIKE", "MEDIUM", "SUSPICIOUS", userId, null, null,
                        correlationId,
                        count + " completed downloads in the last " + props.getDownloadWindowMinutes() + " minutes (note: direct signed S3 downloads bypass this count).",
                        "download-spike:" + userId + ":" + bucket,
                        true,
                        "Unusual download frequency",
                        "High download volume was recorded on your account recently. Review your activity log if unexpected.",
                        "/activity",
                        true, false,
                        "Security Alert: Unusual download frequency",
                        "OBSTRIX recorded unusually frequent completed downloads on your account. Direct pre-signed downloads are tracked separately at issuance only.");
            }
        } catch (RuntimeException ex) {
            log.debug("Download spike evaluation skipped (reason={}).", ex.getClass().getSimpleName());
        }
    }

    public void evaluateSharingSpike(UUID userId, String correlationId) {
        if (userId == null) return;
        try {
            Instant now = nowMicros();
            Timestamp since = Timestamp.from(now.minus(Duration.ofMinutes(props.getSharingWindowMinutes())));
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM share_links
                    WHERE owner_user_id = ? AND created_at >= ?
                    """, Integer.class, userId, since);
            if (count != null && count >= props.getSharingSpikeThreshold()) {
                String bucket = hourBucket(now);
                recordSafely("SHARING_ACTIVITY_SPIKE", "MEDIUM", "SUSPICIOUS", userId, null, null,
                        correlationId,
                        count + " sharing links created in the last " + props.getSharingWindowMinutes() + " minutes.",
                        "sharing-spike:" + userId + ":" + bucket,
                        true,
                        "High sharing link activity",
                        "Many new sharing links were created on your account recently. Review active links under Sharing Links.",
                        "/shares",
                        true, false,
                        "Security Alert: Unusual sharing activity",
                        "OBSTRIX detected a spike in newly created sharing links on your account.");
            }
        } catch (RuntimeException ex) {
            log.debug("Sharing spike evaluation skipped (reason={}).", ex.getClass().getSimpleName());
        }
    }

    public void recordMalwareDetected(UUID ownerUserId, String threatSummary, String correlationId) {
        String safeThreat = threatSummary != null ? sanitizeText(threatSummary, 100) : "Malicious content";
        recordSafely("MALWARE_DETECTED", "CRITICAL", "CONFIRMED", ownerUserId, null, null,
                correlationId,
                "Confirmed malware detected and quarantined for deletion (signature: " + safeThreat + ").",
                "malware:" + ownerUserId + ":" + UUID.randomUUID(),
                true,
                "Malware detected & quarantined",
                "An uploaded file failed antivirus scanning, was blocked from access, and has been queued for permanent removal.",
                "/",
                true, true,
                "CRITICAL: Malware upload quarantined",
                "An upload on your OBSTRIX account failed ClamAV scanning, was quarantined immediately, and scheduled for permanent deletion.");
    }

    public void checkQuotaThresholds(UUID userId, long accountedBytes, long maxQuotaBytes) {
        if (userId == null || maxQuotaBytes <= 0) return;
        double pct = (accountedBytes * 100.0) / maxQuotaBytes;
        String day = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toString();
        if (pct >= 100.0) {
            recordSafely("QUOTA_THRESHOLD_100", "HIGH", "STORAGE", userId, null, null, null,
                    "Account storage reached 100% of allocated quota.",
                    "quota:100:" + userId + ":" + day,
                    true, "Storage quota reached (100%)",
                    "Your storage is full. Delete unused files or empty your recycle bin to free space.",
                    "/trash", true, false,
                    "OBSTRIX Storage Quota Reached (100%)",
                    "Your OBSTRIX account has reached 100% of its allocated storage quota. New uploads may fail until space is freed.");
        } else if (pct >= 90.0) {
            recordSafely("QUOTA_THRESHOLD_90", "MEDIUM", "STORAGE", userId, null, null, null,
                    "Account storage reached 90% of allocated quota.",
                    "quota:90:" + userId + ":" + day,
                    true, "Storage quota warning (90%)",
                    "You have used over 90% of your allocated storage quota.",
                    "/", true, false,
                    "OBSTRIX Storage Quota Warning (90%)",
                    "Your OBSTRIX account has exceeded 90% of its allocated storage quota.");
        } else if (pct >= 80.0) {
            recordSafely("QUOTA_THRESHOLD_80", "LOW", "STORAGE", userId, null, null, null,
                    "Account storage reached 80% of allocated quota.",
                    "quota:80:" + userId + ":" + day,
                    true, "Storage quota notice (80%)",
                    "You have used over 80% of your allocated storage quota.",
                    "/", true, false,
                    "OBSTRIX Storage Quota Notice (80%)",
                    "Your OBSTRIX account has exceeded 80% of its allocated storage quota.");
        }
    }

    public void recordRateLimitViolation(String scope, String maskedIp, String correlationId) {
        String safeScope = sanitizeToken(scope, 48);
        String bucket = hourBucket(nowMicros());
        recordSafely("RATE_LIMIT_VIOLATION_SPIKE", "LOW", "SUSPICIOUS", null, null, maskedIp,
                correlationId,
                "Rate-limit threshold exceeded on policy scope " + safeScope + ".",
                "rl:" + safeScope + ":" + (maskedIp != null ? maskedIp : "unknown") + ":" + bucket,
                false, null, null, null, false, false, null, null);
    }

    // ---- User Notification Centre ----

    @Transactional(readOnly = true)
    public long getUnreadCount(UUID userId) {
        return Objects.requireNonNullElse(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_notifications WHERE user_id = ? AND is_read = FALSE",
                Long.class, userId), 0L);
    }

    @Transactional(readOnly = true)
    public NotificationPageDto listNotifications(UUID userId, boolean unreadOnly, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter",
                    "Page must be >= 1 and size between 1 and 100.", "INVALID_PARAMETER");
        }
        String where = unreadOnly ? "WHERE user_id = ? AND is_read = FALSE " : "WHERE user_id = ? ";
        long total = Objects.requireNonNullElse(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_notifications " + where, Long.class, userId), 0L);
        long unread = getUnreadCount(userId);
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        List<NotificationItemDto> items = total == 0L || offset >= total ? List.of() : jdbcTemplate.query("""
                SELECT notification_id, event_type, severity, title, message, action_route,
                       is_read, read_at, created_at
                FROM user_notifications
                """ + where + """
                ORDER BY created_at DESC, notification_id DESC
                LIMIT ? OFFSET ?
                """,
                (rs, i) -> new NotificationItemDto(
                        rs.getObject("notification_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("severity"),
                        rs.getString("title"),
                        rs.getString("message"),
                        rs.getString("action_route"),
                        rs.getBoolean("is_read"),
                        rs.getTimestamp("read_at") != null ? rs.getTimestamp("read_at").toInstant() : null,
                        rs.getTimestamp("created_at").toInstant()),
                userId, size, offset);
        return new NotificationPageDto(items, unread, page, size, total, totalPages);
    }

    @Transactional
    public void markAsRead(UUID userId, UUID notificationId) {
        int updated = jdbcTemplate.update("""
                UPDATE user_notifications
                SET is_read = TRUE, read_at = COALESCE(read_at, ?)
                WHERE notification_id = ? AND user_id = ?
                """, Timestamp.from(nowMicros()), notificationId, userId);
        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "notification-not-found", "Notification Not Found",
                    "The requested notification was not found.", "NOTIFICATION_NOT_FOUND");
        }
    }

    @Transactional
    public int markAllAsRead(UUID userId) {
        return jdbcTemplate.update("""
                UPDATE user_notifications
                SET is_read = TRUE, read_at = ?
                WHERE user_id = ? AND is_read = FALSE
                """, Timestamp.from(nowMicros()), userId);
    }

    @Transactional(readOnly = true)
    public NotificationPreferencesDto getPreferences(UUID userId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT quota_email_enabled, suspicious_activity_email_enabled FROM notification_preferences WHERE user_id = ?",
                userId);
        if (rows.isEmpty()) {
            return new NotificationPreferencesDto(true, true, true);
        }
        return new NotificationPreferencesDto(
                Boolean.TRUE.equals(rows.get(0).get("quota_email_enabled")),
                Boolean.TRUE.equals(rows.get(0).get("suspicious_activity_email_enabled")),
                true);
    }

    @Transactional
    public NotificationPreferencesDto updatePreferences(UUID userId, boolean quotaEmail, boolean suspiciousEmail) {
        Timestamp ts = Timestamp.from(nowMicros());
        jdbcTemplate.update("""
                INSERT INTO notification_preferences (user_id, quota_email_enabled, suspicious_activity_email_enabled, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET
                    quota_email_enabled = EXCLUDED.quota_email_enabled,
                    suspicious_activity_email_enabled = EXCLUDED.suspicious_activity_email_enabled,
                    updated_at = EXCLUDED.updated_at
                """, userId, quotaEmail, suspiciousEmail, ts);
        return new NotificationPreferencesDto(quotaEmail, suspiciousEmail, true);
    }

    // ---- Admin Security Dashboard & Incidents ----

    @Transactional(readOnly = true)
    public AdminSecuritySummaryDto getAdminSummary() {
        Instant now = nowMicros();
        Timestamp dayAgo = Timestamp.from(now.minus(Duration.ofHours(24)));
        long events24h = queryLong("SELECT COUNT(*) FROM security_events WHERE last_seen_at >= ?", dayAgo);
        long failedLogins24h = queryLong("SELECT COUNT(*) FROM login_history_events WHERE event_type = 'LOGIN_FAILED' AND occurred_at >= ?", dayAgo);
        long failedMfa24h = queryLong("SELECT COUNT(*) FROM mfa_audit_events WHERE event_type = 'MFA_CHALLENGE_FAILED' AND occurred_at >= ?", dayAgo);
        long rl24h = queryLong("SELECT COALESCE(SUM(occurrence_count), 0) FROM security_events WHERE event_type = 'RATE_LIMIT_VIOLATION_SPIKE' AND last_seen_at >= ?", dayAgo);
        long malware24h = queryLong("SELECT COUNT(*) FROM security_events WHERE event_type = 'MALWARE_DETECTED' AND occurred_at >= ?", dayAgo);
        long openIncidents = queryLong("SELECT COUNT(*) FROM security_events WHERE incident_status IN ('OPEN', 'INVESTIGATING')");
        long highCritOpen = queryLong("SELECT COUNT(*) FROM security_events WHERE incident_status IN ('OPEN', 'INVESTIGATING') AND severity IN ('HIGH', 'CRITICAL')");

        return new AdminSecuritySummaryDto(
                events24h, failedLogins24h, failedMfa24h, rl24h, malware24h,
                openIncidents, highCritOpen, queryTrends(7, now), queryTrends(30, now));
    }

    @Transactional(readOnly = true)
    public SecurityEventAdminPageDto listAdminEvents(String severity,
                                                     String eventType,
                                                     String status,
                                                     String query,
                                                     Instant from,
                                                     Instant to,
                                                     int page,
                                                     int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter",
                    "Page must be >= 1 and size between 1 and 100.", "INVALID_PARAMETER");
        }
        StringBuilder where = new StringBuilder("WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        if (severity != null && !severity.isBlank() && !"ALL".equalsIgnoreCase(severity)) {
            String s = severity.trim().toUpperCase(Locale.ROOT);
            if (!VALID_SEVERITIES.contains(s)) throw invalidParam("Unsupported severity filter.");
            where.append("AND se.severity = ? ");
            params.add(s);
        }
        if (eventType != null && !eventType.isBlank() && !"ALL".equalsIgnoreCase(eventType)) {
            where.append("AND se.event_type = ? ");
            params.add(sanitizeToken(eventType, 64));
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            String st = status.trim().toUpperCase(Locale.ROOT);
            if (!VALID_STATUSES.contains(st)) throw invalidParam("Unsupported incident status filter.");
            where.append("AND se.incident_status = ? ");
            params.add(st);
        }
        if (from != null) {
            where.append("AND se.occurred_at >= ? ");
            params.add(Timestamp.from(from));
        }
        if (to != null) {
            where.append("AND se.occurred_at <= ? ");
            params.add(Timestamp.from(to));
        }
        if (query != null && !query.isBlank()) {
            where.append("AND LOWER(COALESCE(u.email, '')) LIKE ? ");
            params.add("%" + query.trim().toLowerCase(Locale.ROOT) + "%");
        }

        String fromSql = "FROM security_events se LEFT JOIN users u ON u.user_id = se.affected_user_id ";
        long total = Objects.requireNonNullElse(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) " + fromSql + where, Long.class, params.toArray()), 0L);
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new SecurityEventAdminPageDto(List.of(), page, size, total, totalPages);
        }
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add(offset);
        List<SecurityEventAdminItemDto> items = jdbcTemplate.query("""
                SELECT se.event_id, se.event_type, se.severity, se.category, se.affected_user_id,
                       u.email AS affected_email, se.device_summary, se.masked_ip, se.correlation_id,
                       se.description, se.occurrence_count, se.incident_status, se.resolved_by,
                       se.resolved_at, se.internal_notes, se.occurred_at, se.last_seen_at
                """ + fromSql + where + """
                ORDER BY se.last_seen_at DESC, se.event_id DESC
                LIMIT ? OFFSET ?
                """,
                (rs, i) -> new SecurityEventAdminItemDto(
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("severity"),
                        rs.getString("category"),
                        rs.getObject("affected_user_id", UUID.class),
                        rs.getString("affected_email"),
                        rs.getString("device_summary"),
                        rs.getString("masked_ip"),
                        rs.getString("correlation_id"),
                        rs.getString("description"),
                        rs.getInt("occurrence_count"),
                        rs.getString("incident_status"),
                        rs.getObject("resolved_by", UUID.class),
                        rs.getTimestamp("resolved_at") != null ? rs.getTimestamp("resolved_at").toInstant() : null,
                        rs.getString("internal_notes"),
                        rs.getTimestamp("occurred_at").toInstant(),
                        rs.getTimestamp("last_seen_at").toInstant()),
                pageParams.toArray());
        return new SecurityEventAdminPageDto(items, page, size, total, totalPages);
    }

    @Transactional
    public SecurityEventAdminItemDto updateIncidentStatus(UUID actorUserId,
                                                          UUID eventId,
                                                          String newStatus,
                                                          String internalNotes) {
        String status = newStatus != null ? newStatus.trim().toUpperCase(Locale.ROOT) : "";
        if (!VALID_STATUSES.contains(status)) {
            throw invalidParam("Invalid incident status.");
        }
        String safeNotes = internalNotes != null ? sanitizeText(internalNotes, 1000) : null;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT incident_status, affected_user_id FROM security_events WHERE event_id = ? FOR UPDATE",
                eventId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "incident-not-found", "Incident Not Found",
                    "Security incident not found.", "INCIDENT_NOT_FOUND");
        }
        String prevStatus = (String) rows.get(0).get("incident_status");
        UUID affectedUserId = (UUID) rows.get(0).get("affected_user_id");
        boolean closing = "RESOLVED".equals(status) || "FALSE_POSITIVE".equals(status);
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);

        jdbcTemplate.update("""
                UPDATE security_events
                SET incident_status = ?,
                    internal_notes = COALESCE(?, internal_notes),
                    resolved_by = CASE WHEN ? THEN ? ELSE resolved_by END,
                    resolved_at = CASE WHEN ? THEN CAST(? AS timestamptz) ELSE NULL END
                WHERE event_id = ?
                """, status, safeNotes, closing, actorUserId, closing, ts, eventId);

        // Append immutable admin audit record (target_user_id falls back to actor if event has no user).
        jdbcTemplate.update("""
                INSERT INTO admin_audit_logs (
                    audit_id, actor_user_id, target_user_id, action_type,
                    previous_state, new_state, reason, created_at
                ) VALUES (?, ?, ?, 'INCIDENT_UPDATE', ?, ?, ?, ?)
                """,
                UUID.randomUUID(), actorUserId, affectedUserId != null ? affectedUserId : actorUserId,
                prevStatus, status,
                safeNotes != null ? sanitizeText("Incident " + eventId + ": " + safeNotes, 500) : "Incident " + eventId,
                ts);

        return listAdminEvents(null, null, null, null, null, null, 1, 100).items().stream()
                .filter(i -> eventId.equals(i.eventId()))
                .findFirst()
                .orElseThrow();
    }

    // ---- Durable Outbox Delivery Worker & Cleanup ----

    @Scheduled(fixedDelayString = "${app.security-monitoring.outbox-interval-ms:30000}", initialDelay = 30_000)
    public void scheduledProcessOutbox() {
        if (!props.isWorkerEnabled()) return;
        processOutboxBatch();
    }

    public OutboxDeliverySummary processOutboxBatch() {
        int sent = 0, retried = 0, failed = 0;
        Timestamp now = Timestamp.from(nowMicros());
        List<Map<String, Object>> batch = requiresNewTx.execute(tx -> jdbcTemplate.queryForList("""
                SELECT o.outbox_id, u.email, o.subject, o.severity, o.summary, o.attempts, o.max_attempts, o.created_at
                FROM security_email_outbox o
                JOIN users u ON u.user_id = o.user_id
                WHERE o.delivery_state = 'PENDING' AND o.next_attempt_at <= ?
                ORDER BY o.next_attempt_at ASC
                LIMIT ?
                FOR UPDATE OF o SKIP LOCKED
                """, now, props.getOutboxBatchSize()));
        if (batch == null || batch.isEmpty()) {
            return new OutboxDeliverySummary(0, 0, 0);
        }
        for (Map<String, Object> row : batch) {
            UUID outboxId = (UUID) row.get("outbox_id");
            int nextAttempts = ((Number) row.get("attempts")).intValue() + 1;
            int maxAttempts = ((Number) row.get("max_attempts")).intValue();
            try {
                emailSender.sendSecurityAlert(
                        (String) row.get("email"),
                        (String) row.get("subject"),
                        (String) row.get("severity"),
                        (String) row.get("summary"),
                        ((Timestamp) row.get("created_at")).toInstant());
                Timestamp done = Timestamp.from(nowMicros());
                requiresNewTx.executeWithoutResult(tx -> jdbcTemplate.update("""
                        UPDATE security_email_outbox
                        SET delivery_state = 'SENT', attempts = ?, sent_at = ?, last_error = NULL
                        WHERE outbox_id = ?
                        """, nextAttempts, done, outboxId));
                sent++;
            } catch (RuntimeException ex) {
                String errCode = sanitizeToken(ex.getClass().getSimpleName(), 64);
                boolean terminal = nextAttempts >= maxAttempts;
                Timestamp retryAt = Timestamp.from(nowMicros().plusSeconds(Math.min(900L, 30L * (1L << Math.min(5, nextAttempts)))));
                requiresNewTx.executeWithoutResult(tx -> jdbcTemplate.update("""
                        UPDATE security_email_outbox
                        SET delivery_state = ?, attempts = ?, next_attempt_at = ?, last_error = ?
                        WHERE outbox_id = ?
                        """, terminal ? "FAILED" : "PENDING", nextAttempts, retryAt, errCode, outboxId));
                if (terminal) failed++; else retried++;
            }
        }
        return new OutboxDeliverySummary(sent, retried, failed);
    }

    @Scheduled(fixedDelayString = "${app.security-monitoring.cleanup-interval-ms:900000}", initialDelay = 210_000)
    public void scheduledCleanup() {
        if (!props.isWorkerEnabled()) return;
        cleanupExpiredRecordsBatch();
    }

    public CleanupSummary cleanupExpiredRecordsBatch() {
        Instant now = nowMicros();
        int batch = props.getCleanupBatchSize();
        Timestamp eventCutoff = Timestamp.from(now.minus(Duration.ofDays(props.getEventRetentionDays())));
        Timestamp notifCutoff = Timestamp.from(now.minus(Duration.ofDays(props.getReadNotificationRetentionDays())));
        Timestamp outboxCutoff = Timestamp.from(now.minus(Duration.ofDays(props.getOutboxRetentionDays())));
        return Objects.requireNonNullElse(requiresNewTx.execute(tx -> {
            // Strictly preserve OPEN and INVESTIGATING incidents!
            int events = jdbcTemplate.update("""
                    DELETE FROM security_events
                    WHERE event_id IN (
                        SELECT event_id FROM security_events
                        WHERE incident_status IN ('RESOLVED', 'FALSE_POSITIVE')
                          AND last_seen_at < ?
                        ORDER BY last_seen_at ASC
                        LIMIT ?
                    )
                    """, eventCutoff, batch);
            int notifs = jdbcTemplate.update("""
                    DELETE FROM user_notifications
                    WHERE notification_id IN (
                        SELECT notification_id FROM user_notifications
                        WHERE is_read = TRUE AND created_at < ?
                        ORDER BY created_at ASC
                        LIMIT ?
                    )
                    """, notifCutoff, batch);
            int outbox = jdbcTemplate.update("""
                    DELETE FROM security_email_outbox
                    WHERE outbox_id IN (
                        SELECT outbox_id FROM security_email_outbox
                        WHERE delivery_state IN ('SENT', 'FAILED') AND created_at < ?
                        ORDER BY created_at ASC
                        LIMIT ?
                    )
                    """, outboxCutoff, batch);
            return new CleanupSummary(events, notifs, outbox);
        }), new CleanupSummary(0, 0, 0));
    }

    private boolean shouldEnqueueEmail(UUID userId, String category, boolean mandatory) {
        if (mandatory) return true;
        NotificationPreferencesDto pref = getPreferences(userId);
        if ("STORAGE".equals(category)) return pref.quotaEmailEnabled();
        if ("SUSPICIOUS".equals(category)) return pref.suspiciousActivityEmailEnabled();
        return true;
    }

    private List<SecurityTrendPointDto> queryTrends(int days, Instant now) {
        Timestamp start = Timestamp.from(now.minus(Duration.ofDays(days)));
        return jdbcTemplate.query("""
                SELECT TO_CHAR(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD') AS day,
                       COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE severity IN ('HIGH', 'CRITICAL')) AS high_crit
                FROM security_events
                WHERE occurred_at >= ?
                GROUP BY day
                ORDER BY day ASC
                """,
                (rs, i) -> new SecurityTrendPointDto(
                        rs.getString("day"), rs.getLong("total"), rs.getLong("high_crit")),
                start);
    }

    private long queryLong(String sql, Object... args) {
        return Objects.requireNonNullElse(jdbcTemplate.queryForObject(sql, Long.class, args), 0L);
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String hourBucket(Instant now) {
        return now.truncatedTo(ChronoUnit.HOURS).toString();
    }

    private static String sanitizeText(String value, int maxLen) {
        if (value == null) return "";
        String clean = value.replaceAll("[\\x00-\\x1F\\x7F<>]", " ").replaceAll("\\s+", " ").trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen);
    }

    private static String sanitizeToken(String value, int maxLen) {
        if (value == null) return "UNKNOWN";
        String clean = value.replaceAll("[^A-Za-z0-9_:-]", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty()) return "UNKNOWN";
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen);
    }

    private static String sanitizeRoute(String route) {
        if (route == null || !route.startsWith("/") || route.contains("..") || route.contains("?")) {
            return null;
        }
        return route.length() <= 120 ? route : null;
    }

    private static ApiException invalidParam(String msg) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Parameter", msg, "INVALID_PARAMETER");
    }
}
