-- OBSTRIX Phase 13: Advanced File & Folder Management (Bulk Move, Copy, Delete, Restore)
-- Preserves V1-V22 unchanged. Zero destructive changes.
-- Reuses existing files, folders, file_versions, storage_quotas, quota_reservations, and background_jobs.

CREATE TABLE bulk_operations (
    operation_id           UUID         NOT NULL,
    owner_user_id          UUID         NOT NULL,
    operation_type         TEXT         NOT NULL,
    operation_state        TEXT         NOT NULL,
    destination_folder_id  UUID         NULL,
    conflict_policy        TEXT         NOT NULL DEFAULT 'KEEP_BOTH',
    idempotency_key        VARCHAR(128) NULL,
    total_items            INTEGER      NOT NULL DEFAULT 0,
    completed_items        INTEGER      NOT NULL DEFAULT 0,
    skipped_items          INTEGER      NOT NULL DEFAULT 0,
    failed_items           INTEGER      NOT NULL DEFAULT 0,
    error_summary          VARCHAR(400) NULL,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at           TIMESTAMPTZ  NULL,

    CONSTRAINT pk_bulk_operations PRIMARY KEY (operation_id),
    CONSTRAINT fk_bulk_operations_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_bulk_operations_dest_folder FOREIGN KEY (destination_folder_id, owner_user_id)
        REFERENCES folders (folder_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_bulk_operations_type CHECK (
        operation_type IN ('MOVE', 'COPY', 'DELETE', 'RESTORE')
    ),
    CONSTRAINT chk_bulk_operations_state CHECK (
        operation_state IN (
            'QUEUED', 'RUNNING', 'COMPLETED', 'PARTIALLY_COMPLETED',
            'FAILED', 'CANCELLING', 'CANCELLED'
        )
    ),
    CONSTRAINT chk_bulk_operations_conflict CHECK (
        conflict_policy IN ('KEEP_BOTH', 'SKIP', 'REPLACE')
    ),
    CONSTRAINT chk_bulk_operations_counts CHECK (
        total_items >= 0 AND completed_items >= 0 AND skipped_items >= 0 AND failed_items >= 0
    )
);

CREATE UNIQUE INDEX uq_bulk_operations_owner_idempotency
    ON bulk_operations (owner_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_bulk_operations_owner_created
    ON bulk_operations (owner_user_id, created_at DESC, operation_id);

CREATE TABLE bulk_operation_items (
    item_id        UUID         NOT NULL,
    operation_id   UUID         NOT NULL,
    entry_type     TEXT         NOT NULL,
    source_id      UUID         NOT NULL,
    source_name    VARCHAR(255) NULL,
    item_state     TEXT         NOT NULL,
    result_id      UUID         NULL,
    result_name    VARCHAR(255) NULL,
    error_code     VARCHAR(64)  NULL,
    error_message  VARCHAR(300) NULL,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_bulk_operation_items PRIMARY KEY (item_id),
    CONSTRAINT fk_bulk_operation_items_op FOREIGN KEY (operation_id)
        REFERENCES bulk_operations (operation_id) ON DELETE CASCADE,
    CONSTRAINT chk_bulk_operation_items_type CHECK (
        entry_type IN ('FILE', 'FOLDER')
    ),
    CONSTRAINT chk_bulk_operation_items_state CHECK (
        item_state IN ('PENDING', 'COMPLETED', 'SKIPPED', 'FAILED', 'CANCELLED')
    )
);

CREATE INDEX idx_bulk_operation_items_op
    ON bulk_operation_items (operation_id, item_state, item_id);
