-- OBSTRIX Phase 07: Optional RFC 6238 TOTP Two-Factor Authentication.
-- Preserves V1-V16 untouched. Existing accounts remain non-MFA by default.
-- Secrets are stored strictly AES-256-GCM encrypted with per-row nonce, key_id, and user-bound AAD.
-- Recovery codes are stored strictly as lowercase SHA-256 hex digests.

CREATE TABLE user_mfa_totp (
    user_id               UUID        NOT NULL,
    status                TEXT        NOT NULL,
    encrypted_secret      BYTEA       NOT NULL,
    nonce                 BYTEA       NOT NULL,
    encryption_key_id     TEXT        NOT NULL,
    enrollment_expires_at TIMESTAMPTZ,
    last_used_time_step   BIGINT,
    enabled_at            TIMESTAMPTZ,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_user_mfa_totp PRIMARY KEY (user_id),
    CONSTRAINT fk_user_mfa_totp_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_user_mfa_totp_status CHECK (status IN ('PENDING', 'ENABLED')),
    CONSTRAINT chk_user_mfa_totp_secret_len CHECK (octet_length(encrypted_secret) >= 32),
    CONSTRAINT chk_user_mfa_totp_nonce_len CHECK (octet_length(nonce) = 12),
    CONSTRAINT chk_user_mfa_totp_key_id CHECK (char_length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    CONSTRAINT chk_user_mfa_totp_lifecycle CHECK (
        (status = 'PENDING' AND enrollment_expires_at IS NOT NULL AND enabled_at IS NULL)
        OR
        (status = 'ENABLED' AND enrollment_expires_at IS NULL AND enabled_at IS NOT NULL)
    )
);

CREATE INDEX idx_user_mfa_totp_pending_expires
    ON user_mfa_totp (enrollment_expires_at)
    WHERE status = 'PENDING';

CREATE TABLE mfa_recovery_codes (
    code_id     UUID        NOT NULL,
    user_id     UUID        NOT NULL,
    code_hash   TEXT        NOT NULL,
    consumed_at TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_mfa_recovery_codes PRIMARY KEY (code_id),
    CONSTRAINT fk_mfa_recovery_codes_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_mfa_recovery_codes_hash UNIQUE (code_hash),
    CONSTRAINT chk_mfa_recovery_codes_sha256 CHECK (code_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_mfa_recovery_codes_consumed CHECK (consumed_at IS NULL OR consumed_at >= created_at)
);

CREATE INDEX idx_mfa_recovery_codes_user_active
    ON mfa_recovery_codes (user_id)
    WHERE consumed_at IS NULL;

CREATE TABLE mfa_challenges (
    challenge_id    UUID        NOT NULL,
    user_id         UUID        NOT NULL,
    session_id      TEXT        NOT NULL,
    failed_attempts INTEGER     NOT NULL DEFAULT 0,
    max_attempts    INTEGER     NOT NULL DEFAULT 5,
    expires_at      TIMESTAMPTZ NOT NULL,
    consumed_at     TIMESTAMPTZ,
    invalidated_at  TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_mfa_challenges PRIMARY KEY (challenge_id),
    CONSTRAINT fk_mfa_challenges_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_mfa_challenges_attempts CHECK (failed_attempts >= 0 AND max_attempts BETWEEN 1 AND 10 AND failed_attempts <= max_attempts),
    CONSTRAINT chk_mfa_challenges_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_mfa_challenges_session_id CHECK (char_length(btrim(session_id)) BETWEEN 1 AND 255)
);

CREATE INDEX idx_mfa_challenges_user_active
    ON mfa_challenges (user_id)
    WHERE consumed_at IS NULL AND invalidated_at IS NULL;

CREATE INDEX idx_mfa_challenges_created_at
    ON mfa_challenges (created_at);

CREATE TABLE mfa_audit_events (
    event_id    UUID        NOT NULL,
    user_id     UUID        NOT NULL,
    event_type  TEXT        NOT NULL,
    detail_code TEXT,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_mfa_audit_events PRIMARY KEY (event_id),
    CONSTRAINT fk_mfa_audit_events_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_mfa_audit_events_type CHECK (
        event_type IN (
            'ENROLLMENT_STARTED',
            'MFA_ENABLED',
            'MFA_CHALLENGE_FAILED',
            'MFA_CHALLENGE_PASSED',
            'RECOVERY_CODE_USED',
            'RECOVERY_CODES_REGENERATED',
            'MFA_DISABLED'
        )
    ),
    CONSTRAINT chk_mfa_audit_events_detail_len CHECK (detail_code IS NULL OR char_length(detail_code) <= 64)
);

CREATE INDEX idx_mfa_audit_events_user_occurred
    ON mfa_audit_events (user_id, occurred_at DESC);
