-- OBSTRIX Phase 20.1: Private User-to-User Sharing & Shared with Me (PostgreSQL 17/18).
-- Preserves V1-V28 unchanged. Strictly additive table, constraints, and indexes.
-- Keeps private authenticated collaboration completely separate from Phase 19 anonymous share_links.
-- NOTE: Do NOT apply to Neon until explicitly approved by the developer.

CREATE TABLE resource_shares (
    share_id           UUID        NOT NULL,
    resource_type      TEXT        NOT NULL,
    file_id            UUID        NULL,
    folder_id          UUID        NULL,
    owner_user_id      UUID        NOT NULL,
    recipient_user_id  UUID        NOT NULL,
    permission         TEXT        NOT NULL,
    message            TEXT        NULL,
    revision           BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at         TIMESTAMPTZ NULL,

    CONSTRAINT pk_resource_shares PRIMARY KEY (share_id),
    CONSTRAINT fk_resource_shares_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_resource_shares_recipient FOREIGN KEY (recipient_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    -- Enforceable owner-bound foreign keys prevent unchecked polymorphic IDs or cross-owner spoofing.
    CONSTRAINT fk_resource_shares_file_owner FOREIGN KEY (file_id, owner_user_id)
        REFERENCES files (file_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_resource_shares_folder_owner FOREIGN KEY (folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_resource_shares_type CHECK (
        resource_type IN ('FILE', 'FOLDER')
    ),
    CONSTRAINT chk_resource_shares_target_xor CHECK (
        (resource_type = 'FILE' AND file_id IS NOT NULL AND folder_id IS NULL)
        OR
        (resource_type = 'FOLDER' AND folder_id IS NOT NULL AND file_id IS NULL)
    ),
    CONSTRAINT chk_resource_shares_permission CHECK (
        permission IN ('VIEWER', 'DOWNLOADER')
    ),
    CONSTRAINT chk_resource_shares_no_self_share CHECK (
        owner_user_id <> recipient_user_id
    ),
    CONSTRAINT chk_resource_shares_message_len CHECK (
        message IS NULL OR char_length(message) <= 280
    ),
    CONSTRAINT chk_resource_shares_revision_non_negative CHECK (
        revision >= 0
    ),
    CONSTRAINT chk_resource_shares_updated_at CHECK (
        updated_at >= created_at
    ),
    CONSTRAINT chk_resource_shares_revoked_at CHECK (
        revoked_at IS NULL OR revoked_at >= created_at
    )
);

-- Concurrency-safe uniqueness preventing duplicate active grants for the same resource & recipient.
CREATE UNIQUE INDEX uq_resource_shares_active_file
    ON resource_shares (file_id, recipient_user_id)
    WHERE resource_type = 'FILE' AND revoked_at IS NULL;

CREATE UNIQUE INDEX uq_resource_shares_active_folder
    ON resource_shares (folder_id, recipient_user_id)
    WHERE resource_type = 'FOLDER' AND revoked_at IS NULL;

-- Fast lookup indexes for Shared with Me, collaborator listings, and inherited access resolution.
CREATE INDEX idx_resource_shares_recipient_active
    ON resource_shares (recipient_user_id, created_at DESC, share_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_resource_shares_owner_active
    ON resource_shares (owner_user_id, created_at DESC, share_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_resource_shares_file_active
    ON resource_shares (file_id, recipient_user_id)
    WHERE resource_type = 'FILE' AND revoked_at IS NULL;

CREATE INDEX idx_resource_shares_folder_active
    ON resource_shares (folder_id, recipient_user_id)
    WHERE resource_type = 'FOLDER' AND revoked_at IS NULL;
