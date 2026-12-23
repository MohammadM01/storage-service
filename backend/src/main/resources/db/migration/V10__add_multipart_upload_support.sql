-- Prompt 74: Incremental schema support for application-proxied multipart & resumable uploads.
-- Preserves V1-V9 untouched; all new upload_sessions / upload_parts columns are nullable or defaulted
-- so existing SIMPLE upload rows remain completely valid.

ALTER TABLE upload_sessions
    ADD COLUMN declared_content_type      TEXT,
    ADD COLUMN expected_active_version_id UUID,
    ADD COLUMN expected_lock_version      BIGINT,
    ADD COLUMN total_parts                INTEGER,
    ADD COLUMN network_bytes_transferred  BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN last_error_code            TEXT;

ALTER TABLE upload_sessions
    ADD CONSTRAINT chk_upload_sessions_total_parts CHECK (
        (upload_mode = 'SIMPLE' AND total_parts IS NULL)
        OR
        (upload_mode = 'MULTIPART' AND (total_parts IS NULL OR (total_parts > 0 AND total_parts <= 10000)))
    ),
    ADD CONSTRAINT chk_upload_sessions_network_bytes_non_negative CHECK (
        network_bytes_transferred >= 0
    ),
    ADD CONSTRAINT chk_upload_sessions_expected_lock_non_negative CHECK (
        expected_lock_version IS NULL OR expected_lock_version >= 0
    ),
    ADD CONSTRAINT chk_upload_sessions_last_error_length CHECK (
        last_error_code IS NULL OR char_length(last_error_code) <= 128
    );

ALTER TABLE upload_parts
    ADD COLUMN sha256_hex TEXT;

ALTER TABLE upload_parts
    ADD CONSTRAINT chk_upload_parts_sha256_format CHECK (
        sha256_hex IS NULL OR sha256_hex ~ '^[0-9a-f]{64}$'
    );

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
            'MULTIPART_UPLOAD_EXPIRED'
        )
    );
