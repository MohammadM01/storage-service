-- OBSTRIX Phase 08: Secure Device & Session Management + Login History
-- Keeps Spring Session JDBC (SPRING_SESSION / SPRING_SESSION_ATTRIBUTES) as the
-- authoritative HTTP session store while adding opaque public session metadata
-- and bounded-retention login history without exposing raw Spring Session IDs.

CREATE TABLE user_sessions (
    public_session_id   UUID         NOT NULL,
    user_id             UUID         NOT NULL,
    spring_session_id   VARCHAR(255) NOT NULL,
    auth_method         TEXT         NOT NULL,
    browser_name        VARCHAR(64)  NOT NULL,
    browser_version     VARCHAR(32)  NOT NULL DEFAULT '',
    os_name             VARCHAR(64)  NOT NULL,
    os_version          VARCHAR(32)  NOT NULL DEFAULT '',
    device_category     TEXT         NOT NULL,
    masked_ip           VARCHAR(64)  NOT NULL,
    user_agent_summary  VARCHAR(255) NOT NULL DEFAULT '',
    created_at          TIMESTAMPTZ  NOT NULL,
    last_activity_at    TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ  NOT NULL,
    revoked_at          TIMESTAMPTZ  NULL,
    revocation_reason   TEXT         NULL,

    CONSTRAINT pk_user_sessions PRIMARY KEY (public_session_id),
    CONSTRAINT fk_user_sessions_user
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_user_sessions_spring_session_id UNIQUE (spring_session_id),
    CONSTRAINT chk_user_sessions_auth_method
        CHECK (auth_method IN ('PASSWORD', 'MFA_TOTP', 'MFA_RECOVERY_CODE')),
    CONSTRAINT chk_user_sessions_device_category
        CHECK (device_category IN ('DESKTOP', 'MOBILE', 'TABLET', 'UNKNOWN')),
    CONSTRAINT chk_user_sessions_times
        CHECK (last_activity_at >= created_at AND expires_at > created_at),
    CONSTRAINT chk_user_sessions_revocation_reason
        CHECK (revocation_reason IS NULL OR revocation_reason IN (
            'USER_LOGOUT',
            'REMOTE_REVOCATION',
            'REVOKE_OTHERS',
            'REVOKE_EVERYWHERE',
            'PASSWORD_RESET',
            'ACCOUNT_SUSPENDED',
            'ACCOUNT_REJECTED',
            'MFA_SECURITY_CHANGE',
            'EXPIRED'
        ))
);

CREATE INDEX idx_user_sessions_active
    ON user_sessions (user_id, last_activity_at DESC)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_user_sessions_user_revoked
    ON user_sessions (user_id, revoked_at);

CREATE INDEX idx_user_sessions_cleanup
    ON user_sessions (expires_at, revoked_at);

CREATE TABLE login_history_events (
    event_id          UUID        NOT NULL,
    user_id           UUID        NOT NULL,
    public_session_id UUID        NULL,
    event_type        TEXT        NOT NULL,
    outcome           TEXT        NOT NULL,
    auth_method       TEXT        NULL,
    browser_name      VARCHAR(64) NOT NULL DEFAULT 'Unknown',
    os_name           VARCHAR(64) NOT NULL DEFAULT 'Unknown',
    device_category   TEXT        NOT NULL DEFAULT 'UNKNOWN',
    masked_ip         VARCHAR(64) NOT NULL,
    failure_code      VARCHAR(64) NULL,
    occurred_at       TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_login_history_events PRIMARY KEY (event_id),
    CONSTRAINT fk_login_history_user
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_login_history_event_type
        CHECK (event_type IN (
            'LOGIN_SUCCEEDED',
            'LOGIN_FAILED',
            'MFA_LOGIN_SUCCEEDED',
            'RECOVERY_CODE_LOGIN_SUCCEEDED',
            'SESSION_REVOKED',
            'OTHER_SESSIONS_REVOKED',
            'ALL_SESSIONS_REVOKED',
            'LOGOUT',
            'PASSWORD_RESET_INVALIDATION',
            'SESSION_EXPIRED'
        )),
    CONSTRAINT chk_login_history_outcome
        CHECK (outcome IN ('SUCCESS', 'FAILURE', 'INFO')),
    CONSTRAINT chk_login_history_auth_method
        CHECK (auth_method IS NULL OR auth_method IN ('PASSWORD', 'MFA_TOTP', 'MFA_RECOVERY_CODE')),
    CONSTRAINT chk_login_history_device_category
        CHECK (device_category IN ('DESKTOP', 'MOBILE', 'TABLET', 'UNKNOWN'))
);

CREATE INDEX idx_login_history_user_time
    ON login_history_events (user_id, occurred_at DESC, event_id);

CREATE INDEX idx_login_history_retention
    ON login_history_events (occurred_at ASC);
