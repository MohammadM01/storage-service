-- OBSTRIX Phase 13.2: Durable Asynchronous Bulk Operations, Lease Recovery & Item Tracking
-- Preserves V1-V23 unchanged. Zero destructive changes.

-- 1. Extend background_jobs constraints to allow durable BULK_OPERATION jobs.
ALTER TABLE background_jobs
    DROP CONSTRAINT chk_background_jobs_type;

ALTER TABLE background_jobs
    ADD CONSTRAINT chk_background_jobs_type CHECK (
        job_type IN (
            'OBJECT_CLEANUP',
            'TRASH_EXPIRY',
            'UPLOAD_VERIFICATION',
            'MALWARE_SCAN',
            'UPLOAD_EXPIRY',
            'ORPHAN_RECONCILIATION',
            'SHARE_REVOCATION',
            'ACCOUNT_PURGE',
            'BULK_OPERATION'
        )
    );

ALTER TABLE background_jobs
    DROP CONSTRAINT chk_background_jobs_target_type;

ALTER TABLE background_jobs
    ADD CONSTRAINT chk_background_jobs_target_type CHECK (
        target_type IN (
            'USER',
            'FILE',
            'FILE_VERSION',
            'UPLOAD_SESSION',
            'SHARE_LINK',
            'BULK_OPERATION'
        )
    );

-- 2. Extend bulk_operations with execution_mode and cancelled_items counter.
ALTER TABLE bulk_operations
    ADD COLUMN execution_mode  TEXT    NOT NULL DEFAULT 'SYNC',
    ADD COLUMN cancelled_items INTEGER NOT NULL DEFAULT 0;

ALTER TABLE bulk_operations
    ADD CONSTRAINT chk_bulk_operations_exec_mode CHECK (
        execution_mode IN ('SYNC', 'ASYNC')
    );

ALTER TABLE bulk_operations
    DROP CONSTRAINT chk_bulk_operations_counts;

ALTER TABLE bulk_operations
    ADD CONSTRAINT chk_bulk_operations_counts CHECK (
        total_items >= 0
        AND completed_items >= 0
        AND skipped_items >= 0
        AND failed_items >= 0
        AND cancelled_items >= 0
    );

CREATE INDEX idx_bulk_operations_active_state
    ON bulk_operations (created_at ASC, operation_id ASC)
    WHERE operation_state IN ('QUEUED', 'RUNNING', 'CANCELLING');

-- 3. Extend bulk_operation_items for topological dependencies, worker leases, fencing tokens,
--    bounded retries, and crash-safe pending copy recovery (between S3 CopyObject and DB commit).
ALTER TABLE bulk_operation_items
    ADD COLUMN seq_no                              INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN depends_on_item_id                  UUID        NULL,
    ADD COLUMN target_folder_id                    UUID        NULL,
    ADD COLUMN fencing_token                       BIGINT      NOT NULL DEFAULT 0,
    ADD COLUMN lease_expires_at                    TIMESTAMPTZ NULL,
    ADD COLUMN attempts                            INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN max_attempts                        INTEGER     NOT NULL DEFAULT 3,
    ADD COLUMN next_run_at                         TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN pending_file_id                     UUID        NULL,
    ADD COLUMN pending_version_id                  UUID        NULL,
    ADD COLUMN pending_object_key                  TEXT        NULL,
    ADD COLUMN pending_reservation_id              UUID        NULL,
    ADD COLUMN pending_is_replace                  BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN pending_expected_active_version_id  UUID        NULL,
    ADD COLUMN pending_expected_lock_version       BIGINT      NULL,
    ADD COLUMN pending_sha256_hex                  VARCHAR(64) NULL,
    ADD COLUMN pending_size_bytes                  BIGINT      NULL;

ALTER TABLE bulk_operation_items
    ADD CONSTRAINT fk_bulk_op_items_depends FOREIGN KEY (depends_on_item_id)
        REFERENCES bulk_operation_items (item_id) ON DELETE SET NULL;

ALTER TABLE bulk_operation_items
    DROP CONSTRAINT chk_bulk_operation_items_state;

ALTER TABLE bulk_operation_items
    ADD CONSTRAINT chk_bulk_operation_items_state CHECK (
        item_state IN ('PENDING', 'CLAIMED', 'COMPLETED', 'SKIPPED', 'FAILED', 'CANCELLED')
    );

ALTER TABLE bulk_operation_items
    ADD CONSTRAINT chk_bulk_op_items_fencing CHECK (
        fencing_token >= 0
    );

ALTER TABLE bulk_operation_items
    ADD CONSTRAINT chk_bulk_op_items_attempts CHECK (
        attempts >= 0 AND max_attempts > 0 AND attempts <= max_attempts
    );

ALTER TABLE bulk_operation_items
    ADD CONSTRAINT chk_bulk_op_items_lease CHECK (
        (item_state = 'CLAIMED' AND lease_expires_at IS NOT NULL)
        OR
        (item_state <> 'CLAIMED' AND lease_expires_at IS NULL)
    );

CREATE INDEX idx_bulk_op_items_claimable
    ON bulk_operation_items (operation_id, seq_no ASC, item_id ASC)
    WHERE item_state = 'PENDING';

CREATE INDEX idx_bulk_op_items_claimed_lease
    ON bulk_operation_items (lease_expires_at)
    WHERE item_state = 'CLAIMED';

CREATE INDEX idx_bulk_op_items_depends
    ON bulk_operation_items (depends_on_item_id)
    WHERE depends_on_item_id IS NOT NULL;
