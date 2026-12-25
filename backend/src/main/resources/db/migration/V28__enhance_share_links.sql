-- OBSTRIX Phase 19: Advanced Secure File Sharing & Access Management (PostgreSQL 17/18).
-- Preserves V1-V27 unchanged. Additive columns, constraints, and idempotency table only;
-- all existing V5 share_links rows remain valid with safe defaults.
-- NOTE: Do NOT apply to Neon until explicitly approved by the developer.

ALTER TABLE share_links
    ADD COLUMN password_hash      TEXT        NULL,
    ADD COLUMN access_mode        TEXT        NOT NULL DEFAULT 'PREVIEW_AND_DOWNLOAD',
    ADD COLUMN max_downloads      INTEGER     NULL,
    ADD COLUMN downloads_consumed INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN view_count         BIGINT      NOT NULL DEFAULT 0,
    ADD COLUMN policy_revision    BIGINT      NOT NULL DEFAULT 0,
    ADD COLUMN last_accessed_at   TIMESTAMPTZ NULL;

ALTER TABLE share_links
    ADD CONSTRAINT chk_share_links_access_mode CHECK (
        access_mode IN ('PREVIEW_AND_DOWNLOAD', 'PREVIEW_ONLY', 'DOWNLOAD_ONLY')
    ),
    ADD CONSTRAINT chk_share_links_max_downloads CHECK (
        max_downloads IS NULL OR max_downloads > 0
    ),
    ADD CONSTRAINT chk_share_links_downloads_consumed CHECK (
        downloads_consumed >= 0 AND (max_downloads IS NULL OR downloads_consumed <= max_downloads)
    ),
    ADD CONSTRAINT chk_share_links_view_count CHECK (
        view_count >= 0
    ),
    ADD CONSTRAINT chk_share_links_policy_revision CHECK (
        policy_revision >= 0
    ),
    ADD CONSTRAINT chk_share_links_last_accessed_at CHECK (
        last_accessed_at IS NULL OR last_accessed_at >= created_at
    );

-- Bounded idempotency log so legitimate retry requests never double-consume limited/one-time shares.
-- Contains zero personal data (no IPs, user agents, or plaintext tokens).
CREATE TABLE share_download_redemptions (
    share_link_id   UUID        NOT NULL,
    idempotency_key TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_share_download_redemptions PRIMARY KEY (share_link_id, idempotency_key),
    CONSTRAINT fk_share_redemptions_link FOREIGN KEY (share_link_id)
        REFERENCES share_links (share_link_id) ON DELETE CASCADE,
    CONSTRAINT chk_share_redemptions_key_len CHECK (
        char_length(idempotency_key) BETWEEN 1 AND 128
    )
);

CREATE INDEX idx_share_download_redemptions_created_at
    ON share_download_redemptions (created_at);
