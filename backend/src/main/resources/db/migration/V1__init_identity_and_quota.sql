-- Stage 1B.2: Identity and Quota baseline schema (PostgreSQL 17).
-- Tables: users, recovery_tokens, storage_quotas.
-- No triggers, stored procedures, extensions, or IF NOT EXISTS drift masks.

CREATE TABLE users (
    user_id        UUID        NOT NULL,
    email          TEXT        NOT NULL,
    password_hash  TEXT        NOT NULL,
    account_status TEXT        NOT NULL DEFAULT 'ACTIVE',
    disabled_at    TIMESTAMPTZ,
    purge_after    TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_users PRIMARY KEY (user_id),
    CONSTRAINT uq_users_email UNIQUE (email),
    CONSTRAINT chk_users_email_normalized CHECK (
        email = lower(email)
        AND btrim(email) = email
        AND char_length(email) BETWEEN 3 AND 320
    ),
    CONSTRAINT chk_users_password_hash_present CHECK (
        char_length(btrim(password_hash)) > 0
        AND char_length(password_hash) <= 512
    ),
    CONSTRAINT chk_users_account_status CHECK (
        account_status IN ('ACTIVE', 'DISABLED', 'PURGING', 'PURGED')
    ),
    CONSTRAINT chk_users_lifecycle CHECK (
        (account_status = 'ACTIVE' AND disabled_at IS NULL AND purge_after IS NULL)
        OR
        (account_status IN ('DISABLED', 'PURGING', 'PURGED')
            AND disabled_at IS NOT NULL
            AND purge_after IS NOT NULL
            AND purge_after >= disabled_at)
    ),
    CONSTRAINT chk_users_timestamps CHECK (updated_at >= created_at)
);

CREATE TABLE recovery_tokens (
    token_id       UUID        NOT NULL,
    user_id        UUID        NOT NULL,
    token_hash     TEXT        NOT NULL,
    expires_at     TIMESTAMPTZ NOT NULL,
    consumed_at    TIMESTAMPTZ,
    invalidated_at TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_recovery_tokens PRIMARY KEY (token_id),
    CONSTRAINT fk_recovery_tokens_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT uq_recovery_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_recovery_tokens_hash_sha256 CHECK (
        token_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_recovery_tokens_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_recovery_tokens_consumed_at CHECK (
        consumed_at IS NULL OR consumed_at >= created_at
    ),
    CONSTRAINT chk_recovery_tokens_invalidated_at CHECK (
        invalidated_at IS NULL OR invalidated_at >= created_at
    )
);

-- Supports revoking a user's unused tokens and efficient FK RESTRICT checks.
CREATE INDEX idx_recovery_tokens_user_id
    ON recovery_tokens (user_id);

-- Partial index for periodic cleanup sweeps of unused expired tokens.
CREATE INDEX idx_recovery_tokens_active_expires_at
    ON recovery_tokens (expires_at)
    WHERE consumed_at IS NULL AND invalidated_at IS NULL;

CREATE TABLE storage_quotas (
    user_id               UUID        NOT NULL,
    max_quota_bytes       BIGINT      NOT NULL DEFAULT 2147483648, -- 2 GiB
    active_bytes          BIGINT      NOT NULL DEFAULT 0,
    historical_bytes      BIGINT      NOT NULL DEFAULT 0,
    recycle_bin_bytes     BIGINT      NOT NULL DEFAULT 0,
    pending_cleanup_bytes BIGINT      NOT NULL DEFAULT 0,
    reserved_bytes        BIGINT      NOT NULL DEFAULT 0,
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_storage_quotas PRIMARY KEY (user_id),
    CONSTRAINT fk_storage_quotas_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_storage_quotas_max_positive CHECK (max_quota_bytes > 0),
    CONSTRAINT chk_storage_quotas_active_non_negative CHECK (active_bytes >= 0),
    CONSTRAINT chk_storage_quotas_historical_non_negative CHECK (historical_bytes >= 0),
    CONSTRAINT chk_storage_quotas_recycle_bin_non_negative CHECK (recycle_bin_bytes >= 0),
    CONSTRAINT chk_storage_quotas_pending_cleanup_non_negative CHECK (pending_cleanup_bytes >= 0),
    CONSTRAINT chk_storage_quotas_reserved_non_negative CHECK (reserved_bytes >= 0),
    -- Cast to NUMERIC so summing large BIGINT buckets cannot overflow signed int64.
    CONSTRAINT chk_storage_quotas_within_limit CHECK (
        (active_bytes::NUMERIC
            + historical_bytes::NUMERIC
            + recycle_bin_bytes::NUMERIC
            + pending_cleanup_bytes::NUMERIC
            + reserved_bytes::NUMERIC) <= max_quota_bytes::NUMERIC
    )
);
