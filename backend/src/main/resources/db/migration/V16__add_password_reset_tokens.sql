-- OBSTRIX Phase 06: Purpose-separated forgot-password / password-reset tokens.
-- Preserves V1-V15 untouched (including recovery_tokens for account deletion recovery
-- and email_verification_tokens for email verification/initial claim).
-- Stores only 64-char lowercase SHA-256 hex digests — raw 256-bit tokens are never persisted.

CREATE TABLE password_reset_tokens (
    token_id       UUID        NOT NULL,
    user_id        UUID        NOT NULL,
    token_hash     TEXT        NOT NULL,
    expires_at     TIMESTAMPTZ NOT NULL,
    consumed_at    TIMESTAMPTZ,
    invalidated_at TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_password_reset_tokens PRIMARY KEY (token_id),
    CONSTRAINT fk_password_reset_tokens_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_password_reset_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_password_reset_tokens_hash_sha256 CHECK (
        token_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_password_reset_tokens_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_password_reset_tokens_consumed_at CHECK (
        consumed_at IS NULL OR consumed_at >= created_at
    ),
    CONSTRAINT chk_password_reset_tokens_invalidated_at CHECK (
        invalidated_at IS NULL OR invalidated_at >= created_at
    )
);

-- Supports per-account cooldown (60s) and hourly issuance limit queries.
CREATE INDEX idx_password_reset_tokens_user_created_at
    ON password_reset_tokens (user_id, created_at DESC);

-- Supports bounded cleanup sweeps of unused expired tokens.
CREATE INDEX idx_password_reset_tokens_active_expires_at
    ON password_reset_tokens (expires_at)
    WHERE consumed_at IS NULL AND invalidated_at IS NULL;
