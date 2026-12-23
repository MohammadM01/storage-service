-- OBSTRIX Phase 10: Security Alerts, Monitoring, Incident Management & Notification Centre
-- Preserves V1-V19 unchanged. Never stores credentials, raw IPs, tokens, session IDs, or file contents.

CREATE TABLE security_events (
    event_id          UUID         NOT NULL,
    event_type        VARCHAR(64)  NOT NULL,
    severity          TEXT         NOT NULL,
    category          TEXT         NOT NULL,
    affected_user_id  UUID         NULL,
    device_summary    VARCHAR(128) NULL,
    masked_ip         VARCHAR(64)  NULL,
    correlation_id    VARCHAR(64)  NULL,
    description       VARCHAR(500) NOT NULL,
    dedup_key         VARCHAR(128) NULL,
    occurrence_count  INTEGER      NOT NULL DEFAULT 1,
    incident_status   TEXT         NOT NULL DEFAULT 'OPEN',
    resolved_by       UUID         NULL,
    resolved_at       TIMESTAMPTZ  NULL,
    internal_notes    VARCHAR(1000) NULL,
    occurred_at       TIMESTAMPTZ  NOT NULL,
    last_seen_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_security_events PRIMARY KEY (event_id),
    CONSTRAINT fk_security_events_user
        FOREIGN KEY (affected_user_id) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_security_events_resolver
        FOREIGN KEY (resolved_by) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_security_events_severity
        CHECK (severity IN ('INFO', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    CONSTRAINT chk_security_events_category
        CHECK (category IN ('CONFIRMED', 'SUSPICIOUS', 'ACCOUNT', 'STORAGE')),
    CONSTRAINT chk_security_events_status
        CHECK (incident_status IN ('OPEN', 'INVESTIGATING', 'RESOLVED', 'FALSE_POSITIVE')),
    CONSTRAINT chk_security_events_count CHECK (occurrence_count >= 1),
    CONSTRAINT chk_security_events_times CHECK (last_seen_at >= occurred_at)
);

CREATE UNIQUE INDEX uq_security_events_dedup
    ON security_events (dedup_key)
    WHERE dedup_key IS NOT NULL;

CREATE INDEX idx_security_events_time
    ON security_events (occurred_at DESC, event_id);

CREATE INDEX idx_security_events_severity_status
    ON security_events (severity, incident_status, occurred_at DESC);

CREATE INDEX idx_security_events_user_time
    ON security_events (affected_user_id, occurred_at DESC);

CREATE TABLE user_notifications (
    notification_id    UUID         NOT NULL,
    user_id            UUID         NOT NULL,
    security_event_id  UUID         NULL,
    event_type         VARCHAR(64)  NOT NULL,
    severity           TEXT         NOT NULL,
    title              VARCHAR(120) NOT NULL,
    message            VARCHAR(400) NOT NULL,
    action_route       VARCHAR(120) NULL,
    is_read            BOOLEAN      NOT NULL DEFAULT FALSE,
    read_at            TIMESTAMPTZ  NULL,
    created_at         TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_user_notifications PRIMARY KEY (notification_id),
    CONSTRAINT fk_user_notifications_user
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_user_notifications_event
        FOREIGN KEY (security_event_id) REFERENCES security_events(event_id) ON DELETE SET NULL,
    CONSTRAINT chk_user_notifications_severity
        CHECK (severity IN ('INFO', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL'))
);

CREATE INDEX idx_user_notifications_user_created
    ON user_notifications (user_id, created_at DESC, notification_id);

CREATE INDEX idx_user_notifications_unread
    ON user_notifications (user_id)
    WHERE is_read = FALSE;

CREATE TABLE notification_preferences (
    user_id                              UUID        NOT NULL,
    quota_email_enabled                  BOOLEAN     NOT NULL DEFAULT TRUE,
    suspicious_activity_email_enabled    BOOLEAN     NOT NULL DEFAULT TRUE,
    updated_at                           TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_notification_preferences PRIMARY KEY (user_id),
    CONSTRAINT fk_notification_preferences_user
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE RESTRICT
);

CREATE TABLE security_email_outbox (
    outbox_id        UUID         NOT NULL,
    user_id          UUID         NOT NULL,
    event_type       VARCHAR(64)  NOT NULL,
    severity         TEXT         NOT NULL,
    subject          VARCHAR(160) NOT NULL,
    summary          VARCHAR(500) NOT NULL,
    dedup_key        VARCHAR(128) NOT NULL,
    delivery_state   TEXT         NOT NULL DEFAULT 'PENDING',
    attempts         INTEGER      NOT NULL DEFAULT 0,
    max_attempts     INTEGER      NOT NULL DEFAULT 3,
    next_attempt_at  TIMESTAMPTZ  NOT NULL,
    last_error       VARCHAR(200) NULL,
    sent_at          TIMESTAMPTZ  NULL,
    created_at       TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_security_email_outbox PRIMARY KEY (outbox_id),
    CONSTRAINT fk_security_email_outbox_user
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_security_email_outbox_dedup UNIQUE (dedup_key),
    CONSTRAINT chk_security_email_outbox_severity
        CHECK (severity IN ('INFO', 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    CONSTRAINT chk_security_email_outbox_state
        CHECK (delivery_state IN ('PENDING', 'SENT', 'FAILED')),
    CONSTRAINT chk_security_email_outbox_attempts CHECK (attempts >= 0 AND max_attempts > 0)
);

CREATE INDEX idx_security_email_outbox_pending
    ON security_email_outbox (next_attempt_at ASC)
    WHERE delivery_state = 'PENDING';

-- Extend append-only admin_audit_logs action_type allow-list to cover incident updates.
ALTER TABLE admin_audit_logs DROP CONSTRAINT IF EXISTS chk_admin_audit_logs_action_type;
ALTER TABLE admin_audit_logs
    ADD CONSTRAINT chk_admin_audit_logs_action_type CHECK (
        action_type IN (
            'APPROVE',
            'REJECT',
            'SUSPEND',
            'REACTIVATE',
            'QUOTA_UPDATE',
            'BULK_APPROVE',
            'INCIDENT_UPDATE'
        )
    );
