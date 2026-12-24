-- OBSTRIX Phase 14.1: Authoritative folder upload batch provenance & multi-batch consistency.
-- Preserves V1-V24 unchanged. Zero destructive changes.
-- Guarantees:
--   1. cleanupEmptyFolders can ONLY delete folders actually created by that specific batchId
--      (never pre-existing empty folders belonging to the same user).
--   2. ensure-batch chunks (>500 folder paths) share consistent KEEP_BOTH / MERGE / SKIP mappings.

CREATE TABLE folder_upload_batches (
    batch_id               UUID        NOT NULL,
    owner_user_id          UUID        NOT NULL,
    destination_folder_id  UUID        NULL,
    conflict_policy        TEXT        NOT NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancelled_at           TIMESTAMPTZ NULL,

    CONSTRAINT pk_folder_upload_batches PRIMARY KEY (batch_id),
    CONSTRAINT fk_folder_upload_batches_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_folder_upload_batches_dest FOREIGN KEY (destination_folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_folder_upload_batches_policy CHECK (
        conflict_policy IN ('MERGE', 'KEEP_BOTH', 'SKIP')
    )
);

CREATE INDEX idx_folder_upload_batches_owner_created
    ON folder_upload_batches (owner_user_id, created_at DESC);

CREATE TABLE folder_upload_batch_folders (
    batch_id         UUID         NOT NULL,
    normalized_path  TEXT         NOT NULL,
    folder_id        UUID         NULL,
    owner_user_id    UUID         NOT NULL,
    display_name     VARCHAR(255) NOT NULL,
    was_created      BOOLEAN      NOT NULL DEFAULT FALSE,
    was_skipped      BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_folder_upload_batch_folders PRIMARY KEY (batch_id, normalized_path),
    CONSTRAINT fk_fubf_batch FOREIGN KEY (batch_id)
        REFERENCES folder_upload_batches (batch_id) ON DELETE CASCADE,
    CONSTRAINT chk_fubf_state CHECK (
        (was_skipped = TRUE AND folder_id IS NULL AND was_created = FALSE)
        OR
        (was_skipped = FALSE AND folder_id IS NOT NULL)
    )
);

CREATE INDEX idx_fubf_batch_created_folder
    ON folder_upload_batch_folders (batch_id, folder_id)
    WHERE was_created = TRUE AND folder_id IS NOT NULL;
