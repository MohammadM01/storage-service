-- Stage 1B.5: Upload sessions, multipart parts, and quota reservations schema (PostgreSQL 17).
-- Tables: upload_sessions, upload_parts, quota_reservations.
-- Strictly follows docs/04-database-design.md without triggers, stored procedures,
-- extensions, volatile now() index predicates, or IF NOT EXISTS drift masks.
-- Cross-user and cross-file isolation enforced via composite foreign keys to V3.

CREATE TABLE upload_sessions (
    upload_id           UUID        NOT NULL,
    owner_user_id       UUID        NOT NULL,
    target_file_id      UUID,
    target_version_id   UUID,
    provider_upload_id  TEXT,
    object_key          TEXT        NOT NULL,
    upload_mode         TEXT        NOT NULL,
    expected_size_bytes BIGINT      NOT NULL,
    part_size_bytes     INTEGER,
    expected_sha256_hex TEXT,
    duplicate_policy    TEXT        NOT NULL,
    declared_filename   TEXT        NOT NULL,
    idempotency_key     TEXT        NOT NULL,
    request_fingerprint TEXT        NOT NULL,
    session_state       TEXT        NOT NULL DEFAULT 'INITIATING',
    fencing_token       BIGINT      NOT NULL DEFAULT 1,
    lease_expires_at    TIMESTAMPTZ,
    last_activity_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at          TIMESTAMPTZ NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_upload_sessions PRIMARY KEY (upload_id),
    -- Supports composite ownership FK from quota_reservations.
    CONSTRAINT uq_upload_sessions_id_owner UNIQUE (upload_id, owner_user_id),
    CONSTRAINT uq_upload_sessions_object_key UNIQUE (object_key),
    -- User-scoped idempotency uniqueness (request_fingerprint verifies metadata equality).
    CONSTRAINT uq_upload_sessions_owner_idempotency_key UNIQUE (owner_user_id, idempotency_key),
    CONSTRAINT fk_upload_sessions_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    -- Composite FK guarantees target_file_id belongs to owner_user_id (when non-null).
    CONSTRAINT fk_upload_sessions_target_file_owner FOREIGN KEY (target_file_id, owner_user_id)
        REFERENCES files (file_id, owner_user_id) ON DELETE RESTRICT,
    -- Composite FK guarantees target_version_id belongs to owner_user_id (when non-null).
    CONSTRAINT fk_upload_sessions_target_version_owner FOREIGN KEY (target_version_id, owner_user_id)
        REFERENCES file_versions (version_id, owner_user_id) ON DELETE RESTRICT,
    -- Composite FK guarantees target_version_id belongs to target_file_id (paired with non-null check below).
    CONSTRAINT fk_upload_sessions_target_version_file FOREIGN KEY (target_version_id, target_file_id)
        REFERENCES file_versions (version_id, file_id) ON DELETE RESTRICT,
    -- Blocks PostgreSQL MATCH SIMPLE from skipping the file-version FK when target_file_id is NULL.
    CONSTRAINT chk_upload_sessions_version_requires_file CHECK (
        target_version_id IS NULL OR target_file_id IS NOT NULL
    ),
    -- A COMPLETED upload must reference both its finalized logical file and version.
    CONSTRAINT chk_upload_sessions_completed_has_targets CHECK (
        session_state <> 'COMPLETED'
        OR (target_file_id IS NOT NULL AND target_version_id IS NOT NULL)
    ),
    CONSTRAINT chk_upload_sessions_duplicate_policy CHECK (
        duplicate_policy IN ('KEEP_BOTH', 'NEW_VERSION', 'CANCEL')
    ),
    CONSTRAINT chk_upload_sessions_new_version_requires_file CHECK (
        duplicate_policy <> 'NEW_VERSION' OR target_file_id IS NOT NULL
    ),
    CONSTRAINT chk_upload_sessions_provider_upload_id CHECK (
        (provider_upload_id IS NULL)
        OR (char_length(btrim(provider_upload_id)) > 0
            AND btrim(provider_upload_id) = provider_upload_id
            AND char_length(provider_upload_id) <= 1024)
    ),
    CONSTRAINT chk_upload_sessions_object_key_present CHECK (
        char_length(btrim(object_key)) > 0
        AND btrim(object_key) = object_key
        AND char_length(object_key) <= 1024
    ),
    CONSTRAINT chk_upload_sessions_upload_mode CHECK (
        upload_mode IN ('SIMPLE', 'MULTIPART')
    ),
    CONSTRAINT chk_upload_sessions_simple_no_provider_id CHECK (
        upload_mode <> 'SIMPLE' OR provider_upload_id IS NULL
    ),
    CONSTRAINT chk_upload_sessions_expected_size_positive CHECK (
        expected_size_bytes > 0
    ),
    CONSTRAINT chk_upload_sessions_part_size CHECK (
        (upload_mode = 'SIMPLE' AND part_size_bytes IS NULL)
        OR
        (upload_mode = 'MULTIPART' AND part_size_bytes IS NOT NULL AND part_size_bytes > 0)
    ),
    CONSTRAINT chk_upload_sessions_expected_sha256_format CHECK (
        expected_sha256_hex IS NULL OR expected_sha256_hex ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_upload_sessions_declared_filename_present CHECK (
        char_length(btrim(declared_filename)) > 0
        AND btrim(declared_filename) = declared_filename
        AND char_length(declared_filename) <= 255
    ),
    CONSTRAINT chk_upload_sessions_idempotency_key_present CHECK (
        char_length(btrim(idempotency_key)) BETWEEN 1 AND 255
        AND btrim(idempotency_key) = idempotency_key
    ),
    CONSTRAINT chk_upload_sessions_request_fingerprint_sha256 CHECK (
        request_fingerprint ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_upload_sessions_state CHECK (
        session_state IN (
            'INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION',
            'COMPLETED', 'CANCELLED', 'EXPIRED', 'FAILED'
        )
    ),
    CONSTRAINT chk_upload_sessions_fencing_positive CHECK (
        fencing_token > 0
    ),
    CONSTRAINT chk_upload_sessions_timestamps CHECK (
        expires_at > created_at
        AND updated_at >= created_at
        AND last_activity_at >= created_at
        AND (lease_expires_at IS NULL OR lease_expires_at >= created_at)
    )
);

-- Active upload sessions per owner (cap of 3 concurrent uploads and active listing).
CREATE INDEX idx_upload_sessions_active_owner_created_at
    ON upload_sessions (owner_user_id, created_at DESC)
    WHERE session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION');

-- Global sweep for inactive expired upload sessions.
CREATE INDEX idx_upload_sessions_active_expires_at
    ON upload_sessions (expires_at)
    WHERE session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION');

-- Global sweep for non-terminal sessions whose worker ownership lease has expired.
CREATE INDEX idx_upload_sessions_active_lease_expires_at
    ON upload_sessions (lease_expires_at)
    WHERE session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION')
      AND lease_expires_at IS NOT NULL;

-- Lookup by provider multipart upload ID during orphan reconciliation.
CREATE INDEX idx_upload_sessions_provider_upload_id
    ON upload_sessions (provider_upload_id)
    WHERE provider_upload_id IS NOT NULL;

CREATE TABLE upload_parts (
    upload_id          UUID        NOT NULL,
    part_number        INTEGER     NOT NULL,
    size_bytes         BIGINT      NOT NULL,
    etag               TEXT        NOT NULL,
    verification_state TEXT        NOT NULL DEFAULT 'TENTATIVE',
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_upload_parts PRIMARY KEY (upload_id, part_number),
    CONSTRAINT fk_upload_parts_upload FOREIGN KEY (upload_id)
        REFERENCES upload_sessions (upload_id) ON DELETE RESTRICT,
    CONSTRAINT chk_upload_parts_part_number_positive CHECK (part_number > 0),
    CONSTRAINT chk_upload_parts_size_positive CHECK (size_bytes > 0),
    -- Provider ETags are opaque strings (never constrained as SHA-256).
    CONSTRAINT chk_upload_parts_etag_present CHECK (
        char_length(btrim(etag)) > 0
        AND btrim(etag) = etag
        AND char_length(etag) <= 255
    ),
    CONSTRAINT chk_upload_parts_verification_state CHECK (
        verification_state IN ('TENTATIVE', 'VERIFIED', 'INVALID')
    )
);

CREATE TABLE quota_reservations (
    reservation_id         UUID        NOT NULL,
    user_id                UUID        NOT NULL,
    upload_id              UUID,
    source_version_id      UUID,
    destination_version_id UUID,
    reserved_bytes         BIGINT      NOT NULL,
    reservation_state      TEXT        NOT NULL DEFAULT 'HELD',
    resolved_at            TIMESTAMPTZ,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_quota_reservations PRIMARY KEY (reservation_id),
    -- At most one reservation per upload session (PostgreSQL UNIQUE permits multiple NULLs).
    CONSTRAINT uq_quota_reservations_upload_id UNIQUE (upload_id),
    -- A destination version created by restoration may only be linked to one reservation.
    CONSTRAINT uq_quota_reservations_destination_version_id UNIQUE (destination_version_id),
    CONSTRAINT fk_quota_reservations_quota FOREIGN KEY (user_id)
        REFERENCES storage_quotas (user_id) ON DELETE RESTRICT,
    -- Composite FKs guarantee all non-null references belong to user_id (MATCH SIMPLE skips NULLs safely).
    CONSTRAINT fk_quota_reservations_upload_owner FOREIGN KEY (upload_id, user_id)
        REFERENCES upload_sessions (upload_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_quota_reservations_source_version_owner FOREIGN KEY (source_version_id, user_id)
        REFERENCES file_versions (version_id, owner_user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_quota_reservations_dest_version_owner FOREIGN KEY (destination_version_id, user_id)
        REFERENCES file_versions (version_id, owner_user_id) ON DELETE RESTRICT,
    -- Exclusive origin: either upload_id OR source_version_id must be present, never both or neither.
    CONSTRAINT chk_quota_reservations_exclusive_origin CHECK (
        num_nonnulls(upload_id, source_version_id) = 1
    ),
    CONSTRAINT chk_quota_reservations_dest_restore_only CHECK (
        upload_id IS NULL OR destination_version_id IS NULL
    ),
    -- A CONVERTED restore reservation must record its created destination version.
    CONSTRAINT chk_quota_reservations_converted_restore_has_dest CHECK (
        reservation_state <> 'CONVERTED'
        OR source_version_id IS NULL
        OR destination_version_id IS NOT NULL
    ),
    CONSTRAINT chk_quota_reservations_dest_differs_from_source CHECK (
        destination_version_id IS NULL OR source_version_id IS NULL
        OR destination_version_id <> source_version_id
    ),
    CONSTRAINT chk_quota_reservations_reserved_bytes_positive CHECK (reserved_bytes > 0),
    CONSTRAINT chk_quota_reservations_state CHECK (
        reservation_state IN ('HELD', 'CONVERTED', 'RELEASED')
    ),
    CONSTRAINT chk_quota_reservations_lifecycle CHECK (
        (reservation_state = 'HELD' AND resolved_at IS NULL)
        OR
        (reservation_state IN ('CONVERTED', 'RELEASED')
            AND resolved_at IS NOT NULL
            AND resolved_at >= created_at)
    )
);

-- Owner-scoped lookup of active HELD quota reservations for accounting reconciliation.
CREATE INDEX idx_quota_reservations_held_user_id
    ON quota_reservations (user_id)
    WHERE reservation_state = 'HELD';

-- Global sweep for stale HELD reservations during reconciliation.
CREATE INDEX idx_quota_reservations_held_created_at
    ON quota_reservations (created_at)
    WHERE reservation_state = 'HELD';
