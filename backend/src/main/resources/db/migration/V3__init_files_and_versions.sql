-- Stage 1B.4: Core files and file_versions schema (PostgreSQL 17).
-- Tables: files, file_versions.
-- Strictly follows docs/04-database-design.md without triggers, stored procedures,
-- extensions, circular foreign keys, or IF NOT EXISTS drift masks.
-- Note: display_name uses a case-insensitive partial unique index rather than an
-- undocumented normalized_name column; PENDING_CREATION does not reserve filenames.

CREATE TABLE files (
    file_id       UUID        NOT NULL,
    owner_user_id UUID        NOT NULL,
    display_name  TEXT        NOT NULL,
    file_state    TEXT        NOT NULL DEFAULT 'PENDING_CREATION',
    deleted_at    TIMESTAMPTZ,
    purge_after   TIMESTAMPTZ,
    lock_version  BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_files PRIMARY KEY (file_id),
    -- Referenced by composite ownership FKs in file_versions and future V4 upload_sessions.
    CONSTRAINT uq_files_id_owner UNIQUE (file_id, owner_user_id),
    CONSTRAINT fk_files_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_files_display_name_present CHECK (
        char_length(btrim(display_name)) > 0
        AND btrim(display_name) = display_name
        AND char_length(display_name) <= 255
    ),
    CONSTRAINT chk_files_state CHECK (
        file_state IN ('PENDING_CREATION', 'ACTIVE', 'SOFT_DELETED', 'PENDING_PURGE', 'PURGED', 'FAILED')
    ),
    -- PENDING_PURGE/PURGED allow both timestamps NULL (direct manual permanent delete from ACTIVE)
    -- or both non-NULL with purge_after >= deleted_at (purge after 7-day recycle bin retention).
    CONSTRAINT chk_files_lifecycle CHECK (
        (file_state IN ('PENDING_CREATION', 'ACTIVE', 'FAILED')
            AND deleted_at IS NULL
            AND purge_after IS NULL)
        OR
        (file_state = 'SOFT_DELETED'
            AND deleted_at IS NOT NULL
            AND purge_after IS NOT NULL
            AND purge_after >= deleted_at)
        OR
        (file_state IN ('PENDING_PURGE', 'PURGED')
            AND (
                (deleted_at IS NULL AND purge_after IS NULL)
                OR (deleted_at IS NOT NULL AND purge_after IS NOT NULL AND purge_after >= deleted_at)
            ))
    ),
    CONSTRAINT chk_files_lock_version_non_negative CHECK (lock_version >= 0),
    CONSTRAINT chk_files_timestamps CHECK (updated_at >= created_at)
);

-- Per-user case-insensitive active filename uniqueness.
-- Soft-deleted, purged, failed, and pending-creation files do not block active names.
CREATE UNIQUE INDEX uq_files_active_owner_lower_name
    ON files (owner_user_id, lower(display_name))
    WHERE file_state = 'ACTIVE';

-- Active file listing sorted deterministically by updated_at DESC, file_id.
CREATE INDEX idx_files_active_owner_updated_at
    ON files (owner_user_id, updated_at DESC, file_id)
    WHERE file_state = 'ACTIVE';

-- Per-user recycle bin listing ordered by expiration.
CREATE INDEX idx_files_trash_owner_purge_after
    ON files (owner_user_id, purge_after)
    WHERE file_state = 'SOFT_DELETED';

-- Global sweep for soft-deleted files eligible for scheduled purge.
CREATE INDEX idx_files_trash_purge_after
    ON files (purge_after)
    WHERE file_state = 'SOFT_DELETED';

CREATE TABLE file_versions (
    version_id     UUID        NOT NULL,
    file_id        UUID        NOT NULL,
    owner_user_id  UUID        NOT NULL,
    version_number INTEGER     NOT NULL,
    object_key     TEXT        NOT NULL,
    size_bytes     BIGINT      NOT NULL,
    content_type   TEXT        NOT NULL,
    sha256_hex     TEXT,
    version_state  TEXT        NOT NULL DEFAULT 'PENDING',
    fencing_token  BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    purged_at      TIMESTAMPTZ,

    CONSTRAINT pk_file_versions PRIMARY KEY (version_id),
    -- Supports future composite ownership and parent-file references in V4 and V5.
    CONSTRAINT uq_file_versions_id_file UNIQUE (version_id, file_id),
    CONSTRAINT uq_file_versions_id_owner UNIQUE (version_id, owner_user_id),
    CONSTRAINT uq_file_versions_file_version_number UNIQUE (file_id, version_number),
    CONSTRAINT uq_file_versions_object_key UNIQUE (object_key),
    -- Composite FK guarantees a version cannot belong to a different user than its logical file.
    CONSTRAINT fk_file_versions_file_owner FOREIGN KEY (file_id, owner_user_id)
        REFERENCES files (file_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_file_versions_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_file_versions_version_number_positive CHECK (version_number > 0),
    CONSTRAINT chk_file_versions_object_key_present CHECK (
        char_length(btrim(object_key)) > 0
        AND btrim(object_key) = object_key
        AND char_length(object_key) <= 1024
    ),
    CONSTRAINT chk_file_versions_size_positive CHECK (size_bytes > 0),
    CONSTRAINT chk_file_versions_content_type_present CHECK (
        char_length(btrim(content_type)) > 0
        AND btrim(content_type) = content_type
        AND char_length(content_type) <= 255
    ),
    CONSTRAINT chk_file_versions_sha256_format CHECK (
        sha256_hex IS NULL OR sha256_hex ~ '^[0-9a-f]{64}$'
    ),
    -- Verified downloadable/restorable versions must never lack a SHA-256 digest.
    CONSTRAINT chk_file_versions_verified_has_sha256 CHECK (
        version_state NOT IN ('ACTIVE', 'SUPERSEDED') OR sha256_hex IS NOT NULL
    ),
    CONSTRAINT chk_file_versions_state CHECK (
        version_state IN ('PENDING', 'ACTIVE', 'SUPERSEDED', 'PENDING_CLEANUP', 'PURGED', 'FAILED')
    ),
    CONSTRAINT chk_file_versions_fencing_non_negative CHECK (fencing_token >= 0),
    CONSTRAINT chk_file_versions_lifecycle CHECK (
        (version_state = 'PURGED' AND purged_at IS NOT NULL AND purged_at >= created_at)
        OR
        (version_state <> 'PURGED' AND purged_at IS NULL)
    )
);

-- Guarantees at most one ACTIVE version per logical file (app enforces exactly one for ACTIVE files).
CREATE UNIQUE INDEX uq_file_versions_one_active_per_file
    ON file_versions (file_id)
    WHERE version_state = 'ACTIVE';

-- Partial index for pending physical cleanup sweeps (version_state omitted as constant).
CREATE INDEX idx_file_versions_pending_cleanup_created_at
    ON file_versions (created_at)
    WHERE version_state = 'PENDING_CLEANUP';
