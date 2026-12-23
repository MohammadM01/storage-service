-- Prompt 72 & 73: Extend activity_events event_type check for versioning and sharing analytics.
-- Never stores raw sharing tokens, signed URLs, or file contents.
-- Existing V1-V8 migrations remain untouched.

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
            'SHARE_PUBLIC_DOWNLOAD_FAILED'
        )
    );
