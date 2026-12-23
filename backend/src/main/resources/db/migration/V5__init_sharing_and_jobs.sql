-- Stage 1B.6: Sharing links and durable background jobs schema (PostgreSQL 17).
-- Tables: share_links, background_jobs.
-- Final planned baseline migration (completes 10 application + 2 Spring Session tables).
-- Strictly follows docs/04-database-design.md and approved LLD job handlers.
-- No triggers, stored procedures, extensions, volatile now() index predicates, or IF NOT EXISTS masks.

CREATE TABLE share_links (
    share_link_id   UUID        NOT NULL,
    owner_user_id   UUID        NOT NULL,
    file_version_id UUID        NOT NULL,
    token_hash      TEXT        NOT NULL,
    expires_at      TIMESTAMPTZ NOT NULL,
    revoked_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_share_links PRIMARY KEY (share_link_id),
    CONSTRAINT uq_share_links_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_share_links_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    -- Composite FK prevents User B from sharing User A's immutable file version.
    CONSTRAINT fk_share_links_version_owner FOREIGN KEY (file_version_id, owner_user_id)
        REFERENCES file_versions (version_id, owner_user_id) ON DELETE RESTRICT,
    -- Never store raw sharing tokens; only lowercase 64-char hex SHA-256 digests.
    CONSTRAINT chk_share_links_token_hash_sha256 CHECK (
        token_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_share_links_expiry CHECK (
        expires_at > created_at
    ),
    CONSTRAINT chk_share_links_revoked_at CHECK (
        revoked_at IS NULL OR revoked_at >= created_at
    )
);

-- Owner-scoped listing of sharing links ordered newest first.
CREATE INDEX idx_share_links_owner_created_at
    ON share_links (owner_user_id, created_at DESC);

-- Lookup and bulk revocation of active (unrevoked) links pinned to a version.
CREATE INDEX idx_share_links_active_version_id
    ON share_links (file_version_id)
    WHERE revoked_at IS NULL;

-- Periodic expiration and retention sweeps of unrevoked links.
CREATE INDEX idx_share_links_active_expires_at
    ON share_links (expires_at)
    WHERE revoked_at IS NULL;

CREATE TABLE background_jobs (
    job_id           UUID        NOT NULL,
    job_type         TEXT        NOT NULL,
    target_type      TEXT        NOT NULL,
    target_id        UUID        NOT NULL,
    payload          JSONB       NOT NULL DEFAULT '{}'::jsonb,
    job_state        TEXT        NOT NULL DEFAULT 'PENDING',
    fencing_token    BIGINT      NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ,
    attempts         INTEGER     NOT NULL DEFAULT 0,
    max_attempts     INTEGER     NOT NULL DEFAULT 3,
    next_run_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_background_jobs PRIMARY KEY (job_id),
    -- Matches the 7 approved JobHandler categories in docs/05-low-level-design.md.
    CONSTRAINT chk_background_jobs_type CHECK (
        job_type IN (
            'OBJECT_CLEANUP',
            'TRASH_EXPIRY',
            'UPLOAD_VERIFICATION',
            'UPLOAD_EXPIRY',
            'ORPHAN_RECONCILIATION',
            'SHARE_REVOCATION',
            'ACCOUNT_PURGE'
        )
    ),
    CONSTRAINT chk_background_jobs_target_type CHECK (
        target_type IN ('USER', 'FILE', 'FILE_VERSION', 'UPLOAD_SESSION', 'SHARE_LINK')
    ),
    CONSTRAINT chk_background_jobs_payload_object CHECK (
        jsonb_typeof(payload) = 'object'
    ),
    CONSTRAINT chk_background_jobs_state CHECK (
        job_state IN ('PENDING', 'CLAIMED', 'SUCCEEDED', 'FAILED')
    ),
    CONSTRAINT chk_background_jobs_fencing_non_negative CHECK (
        fencing_token >= 0
    ),
    CONSTRAINT chk_background_jobs_attempts CHECK (
        attempts >= 0 AND max_attempts > 0 AND attempts <= max_attempts
    ),
    -- Exhausted jobs (attempts >= max_attempts) may finish executing while CLAIMED,
    -- but must never sit in PENDING waiting for another claim.
    CONSTRAINT chk_background_jobs_pending_has_attempts CHECK (
        job_state <> 'PENDING' OR attempts < max_attempts
    ),
    -- Only CLAIMED jobs may hold an active lease; terminal and pending jobs cannot.
    CONSTRAINT chk_background_jobs_lease_state CHECK (
        (job_state = 'CLAIMED' AND lease_expires_at IS NOT NULL AND lease_expires_at >= created_at)
        OR
        (job_state IN ('PENDING', 'SUCCEEDED', 'FAILED') AND lease_expires_at IS NULL)
    ),
    CONSTRAINT chk_background_jobs_last_error_length CHECK (
        last_error IS NULL OR char_length(last_error) <= 2000
    ),
    CONSTRAINT chk_background_jobs_timestamps CHECK (
        updated_at >= created_at
    )
);

-- Prevents duplicate active jobs of the same type for the same target while permitting
-- distinct job types and legitimate future re-scheduling after SUCCEEDED/FAILED.
CREATE UNIQUE INDEX uq_background_jobs_active_target_type
    ON background_jobs (job_type, target_type, target_id)
    WHERE job_state IN ('PENDING', 'CLAIMED');

-- Efficient claiming of due PENDING (and retryable) jobs via FOR UPDATE SKIP LOCKED.
CREATE INDEX idx_background_jobs_pending_next_run_at
    ON background_jobs (next_run_at, job_id)
    WHERE job_state = 'PENDING';

-- Recovery sweep for CLAIMED jobs whose worker lease has expired.
CREATE INDEX idx_background_jobs_claimed_lease_expires_at
    ON background_jobs (lease_expires_at)
    WHERE job_state = 'CLAIMED';

-- Retention cleanup sweep for terminal SUCCEEDED/FAILED jobs.
CREATE INDEX idx_background_jobs_terminal_updated_at
    ON background_jobs (updated_at)
    WHERE job_state IN ('SUCCEEDED', 'FAILED');
