-- OBSTRIX Phase 11: Secure Account Deletion, 7-Day Recovery & Durable Purge Lifecycle
-- Preserves V1-V20 unchanged. Reuses existing users.account_status ('ACTIVE', 'DISABLED', 'PURGING', 'PURGED'),
-- disabled_at, purge_after, recovery_tokens, and background_jobs (OBJECT_CLEANUP).
-- Zero destructive cascading deletes before verified physical storage cleanup.

ALTER TABLE users
    ADD COLUMN purge_started_at        TIMESTAMPTZ  NULL,
    ADD COLUMN purge_completed_at      TIMESTAMPTZ  NULL,
    ADD COLUMN purge_lease_expires_at  TIMESTAMPTZ  NULL,
    ADD COLUMN purge_fencing_token     BIGINT       NOT NULL DEFAULT 0,
    ADD COLUMN purge_attempts          INTEGER      NOT NULL DEFAULT 0,
    ADD COLUMN purge_last_error        VARCHAR(200) NULL;

ALTER TABLE users
    ADD CONSTRAINT chk_users_purge_fencing_non_negative CHECK (purge_fencing_token >= 0),
    ADD CONSTRAINT chk_users_purge_attempts_non_negative CHECK (purge_attempts >= 0);

-- Fast due-purge sweep for DISABLED accounts whose 7-day recovery window has elapsed.
CREATE INDEX idx_users_disabled_purge_after
    ON users (purge_after ASC, user_id ASC)
    WHERE account_status = 'DISABLED';

-- Resumable recovery of expired PURGING worker leases after process crash/interruption.
CREATE INDEX idx_users_purging_lease
    ON users (purge_lease_expires_at ASC, user_id ASC)
    WHERE account_status = 'PURGING';

-- Supports per-account cooldown (60s) and hourly issuance rate-limit checks on recovery_tokens.
CREATE INDEX idx_recovery_tokens_user_created_at
    ON recovery_tokens (user_id, created_at DESC);
