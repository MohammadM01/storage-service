-- OBSTRIX Phase 05: Secure email ownership verification status and hashed single-use tokens.
-- Preserves V1-V14 untouched. Existing accounts safely default to email_verified = FALSE
-- (never silently marked verified). Zero seed rows, zero destructive changes.

-- 1. Persist email ownership verification state separately from role (USER/ADMIN),
--    account_status (ACTIVE/DISABLED/PURGING/PURGED), and approval_status.
ALTER TABLE users
    ADD COLUMN email_verified    BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN email_verified_at TIMESTAMPTZ;

ALTER TABLE users
    ADD CONSTRAINT chk_users_email_verified_consistency CHECK (
        (email_verified = FALSE AND email_verified_at IS NULL)
        OR
        (email_verified = TRUE AND email_verified_at IS NOT NULL)
    );

CREATE INDEX idx_users_email_verified
    ON users (email_verified, approval_status, created_at DESC);

-- 2. Single-use, SHA-256 hashed email verification tokens (raw 256-bit tokens are never stored).
CREATE TABLE email_verification_tokens (
    token_id       UUID        NOT NULL,
    user_id        UUID        NOT NULL,
    token_hash     TEXT        NOT NULL,
    expires_at     TIMESTAMPTZ NOT NULL,
    consumed_at    TIMESTAMPTZ,
    invalidated_at TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_email_verification_tokens PRIMARY KEY (token_id),
    CONSTRAINT fk_email_verification_tokens_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_email_verification_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_email_verification_tokens_hash_sha256 CHECK (
        token_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_email_verification_tokens_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_email_verification_tokens_consumed_at CHECK (
        consumed_at IS NULL OR consumed_at >= created_at
    ),
    CONSTRAINT chk_email_verification_tokens_invalidated_at CHECK (
        invalidated_at IS NULL OR invalidated_at >= created_at
    )
);

-- Supports resend cooldown and hourly issuance limit checks per user.
CREATE INDEX idx_email_verification_tokens_user_created_at
    ON email_verification_tokens (user_id, created_at DESC);

-- Supports periodic cleanup sweeps of unused expired tokens.
CREATE INDEX idx_email_verification_tokens_active_expires_at
    ON email_verification_tokens (expires_at)
    WHERE consumed_at IS NULL AND invalidated_at IS NULL;
