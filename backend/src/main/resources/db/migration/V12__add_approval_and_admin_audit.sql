-- Prompt 82.1: Approval-based registration, admin audit history, and platform storage budget.
-- Preserves V1-V11 untouched. All pre-existing users safely default to APPROVED.
-- Zero automatic admin promotions, zero seed users, zero destructive operations.

-- 1. Separate registration/account approval state from role (USER/ADMIN) and deletion lifecycle (account_status).
ALTER TABLE users
    ADD COLUMN approval_status     TEXT        NOT NULL DEFAULT 'APPROVED',
    ADD COLUMN approval_updated_at TIMESTAMPTZ;

ALTER TABLE users
    ADD CONSTRAINT chk_users_approval_status CHECK (
        approval_status IN ('PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'SUSPENDED')
    );

CREATE INDEX idx_users_approval_status
    ON users (approval_status, created_at DESC, user_id);

CREATE INDEX idx_users_pending_approval
    ON users (created_at DESC, user_id)
    WHERE approval_status = 'PENDING_APPROVAL';

-- 2. Durable append-only administrative action history.
-- Stores metadata only: never passwords, credentials, file contents, raw sharing tokens, or signed URLs.
CREATE TABLE admin_audit_logs (
    audit_id             UUID        NOT NULL,
    actor_user_id        UUID        NOT NULL,
    target_user_id       UUID        NOT NULL,
    action_type          TEXT        NOT NULL,
    previous_state       TEXT,
    new_state            TEXT,
    previous_quota_bytes BIGINT,
    new_quota_bytes      BIGINT,
    reason               TEXT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_admin_audit_logs PRIMARY KEY (audit_id),
    CONSTRAINT fk_admin_audit_logs_actor FOREIGN KEY (actor_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_admin_audit_logs_target FOREIGN KEY (target_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_admin_audit_logs_action_type CHECK (
        action_type IN (
            'APPROVE',
            'REJECT',
            'SUSPEND',
            'REACTIVATE',
            'QUOTA_UPDATE',
            'BULK_APPROVE'
        )
    ),
    CONSTRAINT chk_admin_audit_logs_quota_non_negative CHECK (
        (previous_quota_bytes IS NULL OR previous_quota_bytes > 0)
        AND (new_quota_bytes IS NULL OR new_quota_bytes > 0)
    ),
    CONSTRAINT chk_admin_audit_logs_reason_length CHECK (
        reason IS NULL OR char_length(reason) <= 500
    )
);

CREATE INDEX idx_admin_audit_logs_created_at
    ON admin_audit_logs (created_at DESC, audit_id);

CREATE INDEX idx_admin_audit_logs_target_created_at
    ON admin_audit_logs (target_user_id, created_at DESC);

CREATE INDEX idx_admin_audit_logs_actor_created_at
    ON admin_audit_logs (actor_user_id, created_at DESC);

-- 3. Singleton platform storage budget ledger for atomic global quota reservation enforcement.
-- Default budget: 7 GiB (7,516,192,768 bytes) conservative limit within a 10 GB cloud allowance.
-- Seeded accurately from existing storage_quotas rows so pre-existing accounts and files are counted.
CREATE TABLE platform_storage_config (
    config_id          INTEGER     NOT NULL,
    max_platform_bytes BIGINT      NOT NULL,
    accounted_bytes    BIGINT      NOT NULL,
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_platform_storage_config PRIMARY KEY (config_id),
    CONSTRAINT chk_platform_storage_config_singleton CHECK (config_id = 1),
    CONSTRAINT chk_platform_storage_config_max_positive CHECK (max_platform_bytes > 0),
    CONSTRAINT chk_platform_storage_config_accounted_non_negative CHECK (accounted_bytes >= 0)
);

INSERT INTO platform_storage_config (config_id, max_platform_bytes, accounted_bytes, updated_at)
SELECT
    1,
    7516192768,
    COALESCE(
        SUM(active_bytes + historical_bytes + recycle_bin_bytes + pending_cleanup_bytes + reserved_bytes),
        0
    ),
    now()
FROM storage_quotas;
