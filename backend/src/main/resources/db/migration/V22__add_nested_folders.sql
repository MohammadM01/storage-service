-- OBSTRIX Phase 12: Nested Folders & Hierarchical Directory Management (PostgreSQL 17).
-- Preserves V1-V21 unchanged. Zero destructive data loss; existing files stay at virtual root (folder_id IS NULL).
-- Uses adjacency list (parent_folder_id) with composite owner FKs and recursive CTE traversal.

CREATE TABLE folders (
    folder_id            UUID        NOT NULL,
    owner_user_id        UUID        NOT NULL,
    parent_folder_id     UUID        NULL,
    display_name         TEXT        NOT NULL,
    normalized_name      TEXT        NOT NULL,
    folder_state         TEXT        NOT NULL DEFAULT 'ACTIVE',
    deleted_by_folder_id UUID        NULL,
    deleted_at           TIMESTAMPTZ NULL,
    purge_after          TIMESTAMPTZ NULL,
    lock_version         BIGINT      NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_folders PRIMARY KEY (folder_id),
    -- Supports composite ownership FKs from child folders, files, and upload_sessions.
    CONSTRAINT uq_folders_id_owner UNIQUE (folder_id, owner_user_id),
    CONSTRAINT fk_folders_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    -- Enforces same-owner parent/child hierarchy integrity at the database level.
    CONSTRAINT fk_folders_parent_owner FOREIGN KEY (parent_folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_folders_no_self_parent CHECK (
        parent_folder_id IS NULL OR parent_folder_id <> folder_id
    ),
    CONSTRAINT chk_folders_display_name CHECK (
        char_length(btrim(display_name)) BETWEEN 1 AND 255
        AND btrim(display_name) = display_name
        AND display_name NOT IN ('.', '..')
    ),
    CONSTRAINT chk_folders_normalized_name CHECK (
        normalized_name = lower(display_name)
    ),
    CONSTRAINT chk_folders_state CHECK (
        folder_state IN ('ACTIVE', 'SOFT_DELETED', 'PENDING_PURGE', 'PURGED')
    ),
    CONSTRAINT chk_folders_lifecycle CHECK (
        (folder_state = 'ACTIVE' AND deleted_at IS NULL AND purge_after IS NULL AND deleted_by_folder_id IS NULL)
        OR
        (folder_state = 'SOFT_DELETED' AND deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
        OR
        (folder_state IN ('PENDING_PURGE', 'PURGED'))
    ),
    CONSTRAINT chk_folders_lock_version_non_negative CHECK (lock_version >= 0),
    CONSTRAINT chk_folders_timestamps CHECK (updated_at >= created_at)
);

-- Concurrency-safe active folder name uniqueness (handles NULL root parent distinctly).
CREATE UNIQUE INDEX uq_folders_active_owner_root_name
    ON folders (owner_user_id, normalized_name)
    WHERE folder_state = 'ACTIVE' AND parent_folder_id IS NULL;

CREATE UNIQUE INDEX uq_folders_active_owner_parent_name
    ON folders (owner_user_id, parent_folder_id, normalized_name)
    WHERE folder_state = 'ACTIVE' AND parent_folder_id IS NOT NULL;

-- Fast listing and sorting indexes.
CREATE INDEX idx_folders_active_owner_parent_updated
    ON folders (owner_user_id, parent_folder_id, updated_at DESC, folder_id)
    WHERE folder_state = 'ACTIVE';

CREATE INDEX idx_folders_active_owner_parent_name
    ON folders (owner_user_id, parent_folder_id, normalized_name, folder_id)
    WHERE folder_state = 'ACTIVE';

-- Fast trash lookup for top-level deleted folders only.
CREATE INDEX idx_folders_trash_owner_purge_after
    ON folders (owner_user_id, purge_after, folder_id)
    WHERE folder_state = 'SOFT_DELETED' AND deleted_by_folder_id IS NULL;

CREATE INDEX idx_folders_deleted_by_folder
    ON folders (owner_user_id, deleted_by_folder_id)
    WHERE deleted_by_folder_id IS NOT NULL;

-- Extend files with nullable directory reference and deletion provenance.
ALTER TABLE files
    ADD COLUMN folder_id            UUID NULL,
    ADD COLUMN deleted_by_folder_id UUID NULL;

ALTER TABLE files
    ADD CONSTRAINT fk_files_folder_owner FOREIGN KEY (folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT;

-- Replace global active filename uniqueness with directory-scoped uniqueness (preserving all existing root files).
DROP INDEX uq_files_active_owner_lower_name;

CREATE UNIQUE INDEX uq_files_active_owner_root_name
    ON files (owner_user_id, lower(display_name))
    WHERE file_state = 'ACTIVE' AND folder_id IS NULL;

CREATE UNIQUE INDEX uq_files_active_owner_folder_name
    ON files (owner_user_id, folder_id, lower(display_name))
    WHERE file_state = 'ACTIVE' AND folder_id IS NOT NULL;

CREATE INDEX idx_files_active_owner_folder_updated
    ON files (owner_user_id, folder_id, updated_at DESC, file_id)
    WHERE file_state = 'ACTIVE';

CREATE INDEX idx_files_deleted_by_folder
    ON files (owner_user_id, deleted_by_folder_id)
    WHERE deleted_by_folder_id IS NOT NULL;

-- Extend upload_sessions with nullable destination folder reference (verified at init & finalize).
ALTER TABLE upload_sessions
    ADD COLUMN destination_folder_id UUID NULL;

ALTER TABLE upload_sessions
    ADD CONSTRAINT fk_upload_sessions_folder_owner FOREIGN KEY (destination_folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT;

-- Extend activity_events event_type check for folder audit events.
ALTER TABLE activity_events
    DROP CONSTRAINT chk_activity_events_type;

ALTER TABLE activity_events
    ADD CONSTRAINT chk_activity_events_type CHECK (
        event_type IN (
            'UPLOAD_ATTEMPT',
            'UPLOAD_SUCCEEDED',
            'UPLOAD_FAILED',
            'DOWNLOAD_REQUESTED',
            'DOWNLOAD_STREAM_COMPLETED',
            'DOWNLOAD_FAILED',
            'FILE_SOFT_DELETED',
            'FILE_RENAMED',
            'FILE_RESTORED',
            'FILE_PERMANENTLY_DELETED',
            'VERSION_UPLOADED',
            'VERSION_DOWNLOADED',
            'VERSION_RESTORED',
            'VERSION_PRUNED',
            'SHARE_LINK_CREATED',
            'SHARE_LINK_REVOKED',
            'SHARE_PUBLIC_DOWNLOAD_REQUESTED',
            'SHARE_PUBLIC_DOWNLOAD_COMPLETED',
            'SHARE_PUBLIC_DOWNLOAD_FAILED',
            'MULTIPART_UPLOAD_INITIATED',
            'MULTIPART_UPLOAD_PAUSED',
            'MULTIPART_UPLOAD_RESUMED',
            'MULTIPART_UPLOAD_COMPLETED',
            'MULTIPART_UPLOAD_FAILED',
            'MULTIPART_UPLOAD_CANCELLED',
            'MULTIPART_UPLOAD_EXPIRED',
            'DOWNLOAD_URL_ISSUED',
            'DIRECT_PART_URL_ISSUED',
            'DIRECT_PART_CONFIRMED',
            'FILE_SCAN_QUEUED',
            'FILE_SCAN_CLEAN',
            'FILE_SCAN_INFECTED',
            'FILE_SCAN_FAILED',
            'FOLDER_CREATED',
            'FOLDER_RENAMED',
            'FOLDER_SOFT_DELETED',
            'FOLDER_RESTORED',
            'FOLDER_PERMANENTLY_DELETED'
        )
    );
